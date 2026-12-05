package com.screentranslator.app.overlay

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.ScrollView
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.ui.AppAppearance
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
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

/** Window policy plus actual native pixels: neither alpha blending nor a hide timer is needed. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OverlayCaptureTest {
    class TestAccessibilityService : AccessibilityService() {
        override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
        override fun onInterrupt() = Unit
    }

    private lateinit var service: TestAccessibilityService
    private lateinit var overlay: OverlayController
    private lateinit var bubble: View
    private lateinit var layer: TranslationLayer
    private var outsideTouches = 0
    private var manualTranslations = 0
    private val callbacks = object : OverlayController.Callbacks {
        override fun translateOnce() { manualTranslations++ }
        override fun toggleAuto() = Unit
        override fun openSettings() = Unit
        override fun stop() = Unit
        override fun onPanelChanged(open: Boolean) = Unit
        override fun onOutsideTouch() { outsideTouches++ }
    }

    @Before fun attach() {
        service = Robolectric.buildService(TestAccessibilityService::class.java).create().get()
        overlay = OverlayController(service, callbacks)
        overlay.attach()
        advanceFrames(100)
        val views = windows()
        bubble = views.single { it.contentDescription?.toString()?.contains("随屏翻悬浮球") == true }
        layer = views.single { it is TranslationLayer } as TranslationLayer
        assertTrue(layer.width > 0 && layer.height > 0)
    }

    @After fun detach() {
        overlay.detach()
        service.onDestroy()
    }

    @Test fun trustedTranslationWindowIsFullyOpaqueAndDoesNotConsumeTouches() {
        val lp = layer.layoutParams as WindowManager.LayoutParams
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, lp.type)
        assertEquals(1f, lp.alpha, 0f)
        assertTrue(lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0)
        assertTrue(lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0)
        val control = bubble.layoutParams as WindowManager.LayoutParams
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, control.type)
        assertEquals(1f, control.alpha, 0f)
        assertEquals(0, control.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
    }

    @Test fun menuUsesTheSameTrustedWindowTypeWithoutReducingOpacity() {
        bubble.performClick()
        advanceFrames(100)
        assertEquals(3, windows().size)
        windows().forEach { view ->
            val lp = view.layoutParams as WindowManager.LayoutParams
            assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, lp.type)
            assertEquals(1f, lp.alpha, 0f)
        }
    }

    @Test fun steadyTranslationDoesNotHideOrChangePixelsDuringRepeatedStatusUpdates() {
        val screen = layer.context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        overlay.show(listOf(ScreenText("You aren't signed in", Rect(120, 240, 780, 300),
            Color.BLACK, Color.WHITE, 60f, translated = "你尚未登录")), screen.width(), screen.height())
        advanceFrames(100)
        val before = renderLayer()
        try {
            repeat(8) {
                overlay.setStatus("已翻译 1 个区域", true)
                advanceFrames(900)
                assertEquals(View.VISIBLE, layer.visibility)
                assertEquals(1f, (layer.layoutParams as WindowManager.LayoutParams).alpha, 0f)
            }
            val after = renderLayer()
            try { assertTrue("Stable text must not flash back to the source page", before.sameAs(after)) }
            finally { after.recycle() }
            val pixels = IntArray(before.width * before.height)
            before.getPixels(pixels, 0, before.width, 0, 0, before.width, before.height)
            assertTrue("The translation must actually draw an opaque backing", pixels.count { Color.alpha(it) == 255 } > 2000)
        } finally { before.recycle() }
    }

    @Test fun outsideTouchNotifiesPageInteractionWithoutConsumingTheGesture() {
        val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_OUTSIDE, -10f, -10f, 0)
        try { bubble.dispatchTouchEvent(event) } finally { event.recycle() }
        assertEquals(1, outsideTouches)
        val lp = bubble.layoutParams as WindowManager.LayoutParams
        assertTrue(lp.flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH != 0)
        assertTrue(lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL != 0)
    }

    @Test fun menuSwitchesTheDisplayedTranslationAndPersistsWithoutRequestingTranslation() {
        val screen = layer.context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        overlay.show(listOf(ScreenText("Original label", Rect(110, 255, 310, 308),
            Color.BLACK, Color.WHITE, 42f, translated = "原处显示译文")), screen.width(), screen.height())
        val originalMode = renderLayer()
        try {
            bubble.performClick()
            advanceFrames(100)
            menuButton("切换为黑框嵌入").performClick()
            advanceFrames(100)
            assertTrue(SettingsRepository(service).blackPanelEmbedding)
            val blackMode = renderLayer()
            try { assertFalse(originalMode.sameAs(blackMode)) }
            finally { blackMode.recycle() }

            bubble.performClick()
            advanceFrames(100)
            menuButton("切换为原位嵌入").performClick()
            advanceFrames(100)
            assertFalse(SettingsRepository(service).blackPanelEmbedding)
            val restored = renderLayer()
            try { assertTrue(originalMode.sameAs(restored)) }
            finally { restored.recycle() }
            assertEquals(0, manualTranslations)
        } finally { originalMode.recycle() }
    }

    @Test fun manualTranslationRestoresTheOverlayAfterViewingOriginalText() {
        val screen = layer.context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        overlay.show(listOf(ScreenText("See more images", Rect(120, 240, 780, 300),
            Color.BLACK, Color.WHITE, 60f, translated = "查看更多图片")), screen.width(), screen.height())
        advanceFrames(100)
        val translated = renderLayer()
        try {
            bubble.performClick()
            advanceFrames(100)
            menuButton("查看原文").performClick()
            advanceFrames(100)
            val original = renderLayer()
            try { assertFalse("Viewing original must hide the translated backing", translated.sameAs(original)) }
            finally { original.recycle() }

            bubble.performClick()
            advanceFrames(100)
            menuButton("翻译一次").performClick()
            advanceFrames(100)
            assertEquals(1, manualTranslations)
            val restored = renderLayer()
            try { assertTrue("A manual request must leave original-only mode", translated.sameAs(restored)) }
            finally { restored.recycle() }

            bubble.performClick()
            advanceFrames(100)
            assertNotNull(menuButton("查看原文"))
        } finally { translated.recycle() }
    }

    @Test fun applicationContextCannotSilentlyCreateAnUntrustedOpaqueOverlay() {
        assertThrows(IllegalStateException::class.java) {
            OverlayController(RuntimeEnvironment.getApplication(), callbacks)
        }
    }

    @Test fun changingAppearanceRecolorsControlsWithoutChangingTranslatedPagePixels() {
        val screen = layer.context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        overlay.show(listOf(ScreenText("Source label", Rect(120, 240, 780, 300),
            Color.BLUE, Color.YELLOW, 60f, translated = "翻译后的文字")), screen.width(), screen.height())
        advanceFrames(100)
        val originalPage = renderLayer()
        try {
            for (theme in AppAppearance.all) {
                AppAppearance.save(service, theme.id)
                overlay.setStatus("已翻译 1 个区域", true)
                advanceFrames(100)
                val control = Bitmap.createBitmap(bubble.width, bubble.height, Bitmap.Config.ARGB_8888)
                try {
                    bubble.draw(Canvas(control))
                    // Sample a solid part of the circular control, away from the glyph and edge.
                    assertEquals(theme.accent, control.getPixel(control.width / 2, control.height / 4))
                } finally { control.recycle() }
                val page = renderLayer()
                try { assertTrue("App theme must not recolor the OCR-matched translation layer", originalPage.sameAs(page)) }
                finally { page.recycle() }
            }
        } finally { originalPage.recycle() }
    }

    @Test @Config(qualifiers = "w360dp-h480dp-xxhdpi")
    fun menuOnSmallDisplayUsesAScrollViewportAndRetainsEveryAction() {
        for (id in listOf("midnight", "neo_brutalist", "vaporwave")) {
            AppAppearance.save(service, id)
            bubble.performClick()
            advanceFrames(100)
            val panel = windows().single { it !== bubble && it !== layer }
            assertTrue(panel is ScrollView)
            val screen = panel.context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
            val params = panel.layoutParams as WindowManager.LayoutParams
            assertTrue(params.height > 0 && params.y + params.height <= screen.height())
            assertNotNull(menuButton("翻译一次"))
            assertNotNull(menuButton("结束屏幕翻译"))
            menuButton("收起").performClick()
            advanceFrames(100)
            assertEquals(2, windows().size)
        }
    }

    @Test fun styleKitBubbleRingsRemainStaticAndDraggingStillMovesTheWindow() {
        for (id in listOf("neo_brutalist", "vaporwave")) {
            AppAppearance.save(service, id)
            overlay.setStatus("已翻译 1 个区域", true)
            advanceFrames(100)
            val theme = AppAppearance.load(service)
            val before = Bitmap.createBitmap(bubble.width, bubble.height, Bitmap.Config.ARGB_8888)
            try {
                bubble.draw(Canvas(before))
                if (id == "neo_brutalist") {
                    assertEquals("Neo circle has a real black outline", Color.BLACK,
                        before.getPixel(before.width / 2, (before.height * .1f).toInt()))
                } else {
                    val pixels = IntArray(before.width * before.height)
                    before.getPixels(pixels, 0, before.width, 0, 0, before.width, before.height)
                    assertTrue("Vapor ring includes cyan", pixels.any { it == theme.brandCyan })
                    assertTrue("Vapor ring includes pink", pixels.any { it == theme.brandPink })
                }
                advanceFrames(5000)
                val after = Bitmap.createBitmap(before.width, before.height, Bitmap.Config.ARGB_8888)
                try { bubble.draw(Canvas(after)); assertTrue("Neon decorations must not pulse", before.sameAs(after)) }
                finally { after.recycle() }
            } finally { before.recycle() }

            val params = bubble.layoutParams as WindowManager.LayoutParams
            val oldX = params.x
            val oldY = params.y
            val delta = 24f * bubble.resources.displayMetrics.density
            val x = bubble.width / 2f
            val y = bubble.height / 2f
            for ((action, point) in listOf(
                MotionEvent.ACTION_DOWN to (x to y),
                MotionEvent.ACTION_MOVE to (x - delta to y + delta),
                MotionEvent.ACTION_CANCEL to (x - delta to y + delta)
            )) {
                val event = MotionEvent.obtain(0, 10, action, point.first, point.second, 0)
                try { bubble.dispatchTouchEvent(event) } finally { event.recycle() }
            }
            assertTrue("Theme press styling must not replace the drag listener", params.x < oldX)
            assertTrue(params.y > oldY)
        }
    }

    private fun windows(): List<View> = Shadow.extract<ShadowWindowManagerImpl>(
        service.getSystemService(WindowManager::class.java)
    ).views

    private fun menuButton(text: String): Button {
        fun children(view: View): List<View> = listOf(view) + if (view is ViewGroup)
            (0 until view.childCount).flatMap { children(view.getChildAt(it)) } else emptyList()
        return windows().flatMap(::children).filterIsInstance<Button>().single { it.text.toString() == text }
    }

    private fun advanceFrames(milliseconds: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(milliseconds))
    }

    private fun renderLayer(): Bitmap = Bitmap.createBitmap(layer.width, layer.height,
        Bitmap.Config.ARGB_8888).also { layer.draw(Canvas(it)) }
}
