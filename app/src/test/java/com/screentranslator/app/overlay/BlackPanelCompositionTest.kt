package com.screentranslator.app.overlay

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.TextView
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.WritingDirection
import com.screentranslator.app.data.SettingsRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

/** Exercises frame composition with distinct, tightly spaced synthetic OCR anchors. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class BlackPanelCompositionTest {
    class TestAccessibilityService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    @Test fun independentVerticalCaptionsComposeWithoutStackingBackingsOrInk() {
        val app = RuntimeEnvironment.getApplication()
        val screen = display(app)
        val centerX = screen.width() / 2
        val centerY = screen.height() / 2
        val captions = listOf(
            block("First vertical column", "进入北边的长廊。\n请留意右边的门。", Rect(centerX - 58, centerY - 58, centerX - 38, centerY + 58)),
            block("Second vertical column", "从楼梯回到门厅。\n出口就在前面。", Rect(centerX + 38, centerY - 58, centerX + 58, centerY + 58)),
        ).map { it.copy(writingDirection = WritingDirection.VERTICAL) }
        assertFalse(Rect.intersects(captions[0].bounds, captions[1].bounds))
        val layer = TranslationLayer(app).apply { layout(0, 0, screen.width(), screen.height()) }

        val standalone = captions.map { caption ->
            layer.show(listOf(caption), screen.width(), screen.height(), blackPanel = true)
            assertTrue(layer.lastRenderingStatuses.single().isDisplayed)
            capture(layer)
        }
        try {
            val first = pixels(standalone[0])
            val second = pixels(standalone[1])
            assertTrue("Independently fitted captions must actually collide before composition",
                first.indices.count { isBackdrop(first[it]) && isBackdrop(second[it]) } > 100)

            layer.show(captions, screen.width(), screen.height(), blackPanel = true)
            assertEquals(captions.size, layer.lastRenderingSummary.displayed)
            val panels = panelBounds(layer)
            assertEquals(captions.size, panels.size)
            assertFalse("Each caption must have a separate clip for its target text", RectF.intersects(panels[0], panels[1]))
            val image = capture(layer)
            val individualDraws = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
            try {
                assertTrue("Both translated captions must draw actual ink", panels.all { containsWhiteInk(image, it) })
                val canvas = Canvas(individualDraws)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                preparedBlocks(layer).forEach { it.draw(canvas, paint) }
                assertTrue("Every final panel must draw independently of its neighbors", image.sameAs(individualDraws))
            } finally {
                individualDraws.recycle()
                image.recycle()
            }
        } finally {
            standalone.forEach(Bitmap::recycle)
        }
    }

    @Test fun excessPanelsLeaveAllOriginalAndTranslatedTextInTheTranscriptAndPreserveInPlaceRendering() {
        val service = Robolectric.buildService(TestAccessibilityService::class.java).create().get()
        val repository = SettingsRepository(service)
        val originalStyle = repository.blackPanelEmbedding
        val overlay = OverlayController(service, callbacks)
        try {
            overlay.attach()
            advanceFrames()
            val layer = windows(service).filterIsInstance<TranslationLayer>().single()
            assertTrue(layer.width > 0 && layer.height > 0)
            val screen = display(layer.context)
            val crop = NormalizedCaptureRegion(.36f, .455f, .64f, .575f)
            val area = crop.bounds(screen.width(), screen.height())
            val captions = List(20) { index ->
                val x = area.left + 2 + index % 5 * ((area.width() - 4) / 5)
                val y = area.top + 2 + index / 5 * ((area.height() - 4) / 4)
                block("OCR caption $index", "留意入口附近的标记\n从指定方向离开 $index", Rect(x, y, x + 12, y + 12))
            }

            repository.blackPanelEmbedding = false
            overlay.show(captions, screen.width(), screen.height(), crop)
            val inPlaceStatuses = layer.lastRenderingStatuses
            assertTrue("The fixture also exercises in-place text rendering", inPlaceStatuses.any { it.isDisplayed })
            val inPlace = capture(layer)
            try {
                repository.blackPanelEmbedding = true
                overlay.show(captions, screen.width(), screen.height(), crop)
                val blackStatuses = layer.lastRenderingStatuses
                assertEquals(captions.size, blackStatuses.size)
                assertTrue("Some captions still have room to show", blackStatuses.any { it.isDisplayed })
                assertTrue("Insufficient panel space is a layout decision", RenderingStatus.PANEL_NOT_PLACED in blackStatuses)
                assertTrue("The fixture should have valid OCR geometry", RenderingStatus.INVALID_GEOMETRY !in blackStatuses)
                assertEquals("Dropped captions must not enter the drawing passes", blackStatuses.count { it.isDisplayed },
                    panelBounds(layer).size)

                windows(service).single { it.contentDescription?.contains("随屏翻悬浮球") == true }.performClick()
                advanceFrames()
                windows(service).flatMap(::descendants).filterIsInstance<Button>()
                    .single { it.text.toString() == "查看完整译文" }.performClick()
                advanceFrames()
                val transcript = windows(service).flatMap(::descendants).filterIsInstance<TextView>()
                    .map { it.text.toString() }.toSet()
                assertTrue("The full transcript actually opened", "完整译文" in transcript)
                captions.forEach { caption ->
                    assertTrue("Original is available in the transcript: ${caption.text}", caption.text in transcript)
                    assertTrue("Full translation is available in the transcript: ${caption.text}", caption.translated in transcript)
                }

                repository.blackPanelEmbedding = false
                overlay.show(captions, screen.width(), screen.height(), crop)
                assertEquals(inPlaceStatuses, layer.lastRenderingStatuses)
                val restored = capture(layer)
                try {
                    assertTrue("Returning to in-place overlay restores its original pixels", inPlace.sameAs(restored))
                } finally {
                    restored.recycle()
                }
            } finally {
                inPlace.recycle()
            }
        } finally {
            repository.blackPanelEmbedding = originalStyle
            overlay.detach()
            service.onDestroy()
        }
    }

    @Test fun absoluteScreenOcclusionClipsOnlyTheCoveredPixelsOfAnExistingPanel() {
        val service = Robolectric.buildService(TestAccessibilityService::class.java).create().get()
        val overlay = OverlayController(service, callbacks)
        try {
            overlay.attach()
            advanceFrames()
            val layer = windows(service).filterIsInstance<TranslationLayer>().single()
            layer.translationX = 29f
            layer.translationY = 37f
            val location = IntArray(2).also(layer::getLocationOnScreen)
            assertTrue("The fixture must distinguish view-local and screen coordinates", location.any { it != 0 })
            val screen = display(layer.context)
            val x = screen.width() / 2
            val y = screen.height() / 2
            val caption = block("Notify me tomorrow", "请在明天提醒我查看通知。", Rect(x - 58, y - 18, x + 58, y + 18))
            layer.show(listOf(caption), screen.width(), screen.height(), blackPanel = true)
            val panel = panelBounds(layer).single()
            val localX = panel.centerX().toInt()
            val localY = panel.centerY().toInt()
            val covered = Rect(localX - 6, localY - 5, localX + 6, localY + 5)
            val baseline = capture(layer)
            try {
                val expected = pixels(baseline)
                assertTrue(Color.alpha(baseline.getPixel(localX, localY)) > 0)
                for (row in covered.top until covered.bottom) for (column in covered.left until covered.right) {
                    expected[row * baseline.width + column] = Color.TRANSPARENT
                }

                layer.setCaptureOcclusion(listOf(Rect(covered).apply { offset(location[0], location[1]) }))
                val clipped = capture(layer)
                try {
                    assertTrue("Occlusion must clear just its screen-space rectangle", expected.contentEquals(pixels(clipped)))
                } finally {
                    clipped.recycle()
                }

                layer.setCaptureOcclusion(emptyList())
                val restored = capture(layer)
                try {
                    assertTrue("Removing the occlusion must reveal the same existing panel", baseline.sameAs(restored))
                } finally {
                    restored.recycle()
                }
            } finally {
                baseline.recycle()
            }
        } finally {
            overlay.detach()
            service.onDestroy()
        }
    }

    @Test fun openTranscriptUpdatesAsMoreTextArrivesAndClearsStaleEntriesImmediately() {
        val service = Robolectric.buildService(TestAccessibilityService::class.java).create().get()
        val overlay = OverlayController(service, callbacks)
        try {
            overlay.attach()
            advanceFrames()
            val screen = display(windows(service).filterIsInstance<TranslationLayer>().single().context)
            val first = block("The first line", "第一条译文保留。", Rect(60, 135, 188, 160))
            val second = block("A later line", "稍后出现的第二句。", Rect(102, 235, 238, 260))
            overlay.show(listOf(first), screen.width(), screen.height())
            windows(service).single { it.contentDescription?.contains("随屏翻悬浮球") == true }.performClick()
            advanceFrames()
            windows(service).flatMap(::descendants).filterIsInstance<Button>()
                .single { it.text.toString() == "查看完整译文" }.performClick()
            advanceFrames()
            fun text() = windows(service).flatMap(::descendants).filterIsInstance<TextView>()
                .map { it.text.toString() }.toSet()
            assertTrue(text().containsAll(listOf("完整译文", "识别 1 处", first.text, first.translated)))

            overlay.show(listOf(first, second), screen.width(), screen.height())
            assertTrue(text().containsAll(listOf("完整译文", "识别 2 处", first.text, first.translated,
                second.text, second.translated)))
            assertFalse("识别 1 处" in text())

            overlay.clear()
            val cleared = text()
            assertTrue(cleared.containsAll(listOf("完整译文", "识别 0 处")))
            assertTrue(listOf(first.text, first.translated, second.text, second.translated).none { it in cleared })
        } finally {
            overlay.detach()
            service.onDestroy()
        }
    }

    private fun block(source: String, translation: String, bounds: Rect) = ScreenText(
        source, bounds, Color.BLACK, Color.TRANSPARENT, 12f, translation, targetLanguageTag = "zh-CN",
    )

    private fun display(context: Context): Rect = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

    private fun capture(layer: TranslationLayer): Bitmap = Bitmap.createBitmap(layer.width, layer.height, Bitmap.Config.ARGB_8888)
        .also { layer.draw(Canvas(it)) }

    private fun pixels(image: Bitmap) = IntArray(image.width * image.height).also {
        image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
    }

    private fun isBlack(pixel: Int) = Color.red(pixel) <= 4 && Color.green(pixel) <= 4 && Color.blue(pixel) <= 4

    private fun isBackdrop(pixel: Int) = isBlack(pixel) && Color.alpha(pixel) >= 224

    private fun containsWhiteInk(image: Bitmap, bounds: RectF): Boolean {
        for (y in bounds.top.toInt().coerceAtLeast(0) until bounds.bottom.toInt().coerceAtMost(image.height)) {
            for (x in bounds.left.toInt().coerceAtLeast(0) until bounds.right.toInt().coerceAtMost(image.width)) {
                if (image.getPixel(x, y) == Color.WHITE) return true
            }
        }
        return false
    }

    private fun panelBounds(layer: TranslationLayer): List<RectF> =
        preparedBlocks(layer).map {
            RectF(it.centerX - it.width / 2, it.centerY - it.height / 2, it.centerX + it.width / 2, it.centerY + it.height / 2)
        }

    @Suppress("UNCHECKED_CAST")
    private fun preparedBlocks(layer: TranslationLayer): List<TranslatedTextBlock> =
        TranslationLayer::class.java.getDeclaredField("prepared").apply { isAccessible = true }
            .get(layer) as List<TranslatedTextBlock>

    private fun windows(service: TestAccessibilityService): List<View> = Shadow.extract<ShadowWindowManagerImpl>(
        service.getSystemService(WindowManager::class.java)
    ).views

    private fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
        (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()

    private fun advanceFrames() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))

    private val callbacks = object : OverlayController.Callbacks {
        override fun translateOnce() = Unit
        override fun toggleAuto() = Unit
        override fun openSettings() = Unit
        override fun stop() = Unit
        override fun onPanelChanged(open: Boolean) = Unit
    }
}
