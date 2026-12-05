package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextSurface
import com.screentranslator.app.core.TextSurfaceAnalyzer
import com.screentranslator.app.core.WritingDirection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Regression for the explicit preference: smaller/locally expanded text is better than no overlay. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AlwaysDisplayFallbackTest {
    @Test fun longChineseAndEnglishRemainCompleteAndProduceVisiblePixels() {
        for ((tag, text) in listOf(
            "zh-CN" to "即使原来的文本框很小，也要把这一段完整译文显示在屏幕上。",
            "en" to "Even when the original label is very small, show this complete translated sentence on the screen."
        )) {
            val source = block(text, Rect(110, 80, 148, 100), tag)
            val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
            assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decision.status)
            assertCompleteVisible(source, decision)
        }
    }

    @Test fun emptySafeAreaOnComplexBackgroundStillShowsALocalTranslatedCaption() {
        val source = block("复杂底色上的这段译文也必须显示。", Rect(120, 70, 154, 150)).copy(
            surface = TextSurface(Rect(), emptyList(), cleanupMode = "complex-background"))
        val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decision.status)
        assertTrue(decision.usedOpaqueBacking)
        val prepared = assertCompleteVisible(source, decision)
        val screenshot = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(screenshot)
            val paint = Paint()
            for (y in 0 until 240 step 12) for (x in 0 until 320 step 12) {
                paint.color = if ((x / 12 + y / 12) % 2 == 0) Color.rgb(30, 95, 142) else Color.rgb(147, 71, 82)
                canvas.drawRect(x.toFloat(), y.toFloat(), x + 12f, y + 12f, paint)
            }
            val before = screenshot.copy(Bitmap.Config.ARGB_8888, false)
            try {
                prepared.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
                val area = displayArea(prepared).apply { inset(-2f, -2f) }
                var changed = 0
                for (y in 0 until 240) for (x in 0 until 320) {
                    if (screenshot.getPixel(x, y) != before.getPixel(x, y)) {
                        changed++
                        assertTrue("a local fallback must not repaint distant illustration", area.contains(x.toFloat(), y.toFloat()))
                    }
                }
                assertTrue(changed > 0)
                assertTrue(prepared.width * prepared.height < screenshot.width * screenshot.height * .65f)
            } finally { before.recycle() }
        } finally { screenshot.recycle() }
    }

    @Test fun tinyBoxesAtEveryScreenCornerExpandWithinTheViewport() {
        val viewport = RectF(10f, 10f, 330f, 250f)
        val placement = CapturePlacement(1f, 0f, 0f, 320f, viewport)
        for (sourceBox in listOf(Rect(10, 10, 12, 12), Rect(328, 10, 330, 12),
            Rect(10, 248, 12, 250), Rect(328, 248, 330, 250))) {
            val source = block("Even a very small source region must display every translated word.", sourceBox, "en")
            val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
            val prepared = assertCompleteVisible(source, decision, 340, 260, viewport)
            assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decision.status)
            assertTrue("a 2px box must gain usable local space", decision.usedExpandedBounds)
            val area = displayArea(prepared)
            assertTrue("expanded area $area must remain within $viewport", viewport.contains(area))
        }
    }

    @Test fun shortTranslationCoversTheWholeTallSourceEvenWhenItsPanelIsCapped() {
        val bounds = Rect(120, 25, 154, 215)
        val source = block("好。", bounds).copy(writingDirection = WritingDirection.VERTICAL,
            surface = TextSurface(Rect(), emptyList(), cleanupMode = "complex-background"))
        val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
        val prepared = assertCompleteVisible(source, decision)
        assertTrue(prepared.height < bounds.height())
        val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.CYAN)
        try {
            prepared.drawBackground(Canvas(image), Paint())
            assertEquals(Color.WHITE, image.getPixel(121, 25))
            assertEquals(Color.WHITE, image.getPixel(153, 214))
            assertEquals(Color.CYAN, image.getPixel(119, 25))
            assertEquals(Color.CYAN, image.getPixel(154, 214))
        } finally { image.recycle() }
    }

    @Test fun adaptedPanelStillErasesSourceAnnotationsOutsideItsLayout() {
        val bounds = Rect(120, 75, 154, 145)
        val source = block("好。", bounds).copy(surface = TextSurface(Rect(),
            listOf(EraseSpan(71, 155, 160, Color.YELLOW))))
        val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
        val prepared = assertCompleteVisible(source, decision)
        assertTrue(decision.usedOpaqueBacking)
        val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.CYAN)
        try {
            prepared.drawBackground(Canvas(image), Paint())
            assertEquals(Color.YELLOW, image.getPixel(157, 71))
            assertEquals(Color.CYAN, image.getPixel(161, 71))
        } finally { image.recycle() }
    }

    @Test fun incompletePixelMaskCoversRecognizedInkAcrossAContour() {
        val source = block("改。", Rect(20, 30, 130, 150))
        val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        try {
            val canvas = Canvas(image)
            val ink = Paint().apply { color = Color.BLACK }
            canvas.drawRect(78f, 0f, 81f, 200f, ink)
            canvas.drawRect(40f, 60f, 50f, 77f, ink)
            canvas.drawRect(101f, 90f, 111f, 107f, ink)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, source))
            assertFalse(surface.layoutBounds.isEmpty)
            assertTrue(surface.requiresSourceBacking)
            val prepared = requireNotNull(TranslatedTextBlock.prepare(source.copy(surface = surface), placement))
            prepared.drawBackground(canvas, Paint())
            assertEquals(Color.WHITE, image.getPixel(43, 65))
            assertEquals(Color.WHITE, image.getPixel(105, 95))
            assertEquals(Color.BLACK, image.getPixel(79, 25))
            assertEquals(Color.BLACK, image.getPixel(79, 155))
        } finally { image.recycle() }
    }

    @Test fun narrowVerticalSourceCanAdaptWithoutTurningCjkGlyphsSideways() {
        val source = block("竖排区域虽然狭窄，也要完整显示这段翻译。", Rect(140, 45, 148, 80)).copy(
            writingDirection = WritingDirection.VERTICAL)
        val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
        val prepared = assertCompleteVisible(source, decision)
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decision.status)
        assertEquals(0f, prepared.rotationDegrees, 0f)
        val vertical = requireNotNull(prepared.verticalLayout)
        assertEquals(source.translated, vertical.glyphs.joinToString("") { it.source })
        assertTrue(vertical.glyphs.all { it.layout.paint.textScaleX == 1f })
    }

    @Test fun fittingPreciseSurfaceStillUsesOnlyItsClassifiedSourceMask() {
        val source = block("正常译文", Rect(80, 80, 210, 125)).copy(
            surface = TextSurface(Rect(70, 65, 230, 150), listOf(EraseSpan(90, 100, 150, Color.WHITE))))
        val decision = TranslatedTextBlock.prepareWithStatus(source, placement)
        assertEquals(RenderingStatus.DISPLAYED, decision.status)
        assertFalse(decision.usedExpandedBounds)
        assertFalse(decision.usedOpaqueBacking)
        val prepared = assertCompleteVisible(source, decision)
        assertNotNull(prepared.preciseMask)
        val image = Bitmap.createBitmap(320, 240, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.CYAN)
        try {
            prepared.drawBackground(Canvas(image), Paint())
            assertEquals(Color.WHITE, image.getPixel(110, 90))
            assertEquals("safe normal layout must not regress to a broad opaque plate", Color.CYAN, image.getPixel(80, 100))
            assertEquals(Color.CYAN, image.getPixel(20, 20))
        } finally { image.recycle() }
    }

    @Test fun writesActualFallbackRenderingPreview() {
        val cases = listOf(
            "CJK: LONG TEXT" to block("即使空间不足，也把完整译文显示出来。", Rect(115, 98, 151, 118)),
            "LATIN: LONG TEXT" to block("Display the complete translation, even when the original text box is very small.", Rect(125, 100, 148, 114), "en"),
            "VERTICAL SOURCE" to block("原来狭窄的竖排区域也要显示译文。", Rect(145, 65, 153, 96)).copy(writingDirection = WritingDirection.VERTICAL)
        )
        val preview = Bitmap.createBitmap(1000, 640, Bitmap.Config.ARGB_8888)
        try {
            preview.eraseColor(Color.rgb(242, 246, 249))
            val canvas = Canvas(preview)
            val heading = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(27, 45, 61); textSize = 23f }
            canvas.drawText("ALREADY TRANSLATED TEXT ALWAYS GETS A SCREEN LAYOUT", 18f, 32f, heading)
            heading.textSize = 15f
            canvas.drawText("Top: cramped source area. Bottom: actual renderer. Blue = source; green = display area.", 18f, 57f, heading)
            cases.forEachIndexed { index, (title, source) ->
                val x = 12f + index * 330f
                heading.textSize = 16f
                canvas.drawText(title, x + 5, 86f, heading)
                repeat(2) { row ->
                    val checkpoint = canvas.save()
                    canvas.translate(x, 104f + row * 254f)
                    canvas.drawRect(0f, 0f, 320f, 240f, Paint().apply { color = Color.WHITE })
                    if (row == 1) {
                        val prepared = assertCompleteVisible(source, TranslatedTextBlock.prepareWithStatus(source, placement))
                        prepared.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
                        canvas.drawRect(displayArea(prepared), Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.STROKE; strokeWidth = 1.5f; color = Color.rgb(0, 128, 86)
                        })
                    }
                    canvas.drawRect(RectF(source.bounds), Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE; strokeWidth = 1.5f; color = Color.rgb(31, 92, 202)
                        pathEffect = DashPathEffect(floatArrayOf(4f, 3f), 0f)
                    })
                    canvas.restoreToCount(checkpoint)
                }
            }
            val output = File("build/reports/always-display-preview.png")
            output.parentFile?.mkdirs()
            output.outputStream().use { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { preview.recycle() }
    }

    private val placement = CapturePlacement(1f, 0f, 0f, 320f, RectF(0f, 0f, 320f, 240f))
    private fun block(text: String, bounds: Rect, tag: String = "zh-CN") = ScreenText(
        "Original source", bounds, Color.BLACK, Color.WHITE, 22f, text,
        targetLanguageTag = tag, surface = TextSurface(Rect(bounds), emptyList()))

    private fun assertCompleteVisible(source: ScreenText, decision: RenderDecision, width: Int = 320, height: Int = 240,
                                      viewport: RectF = RectF(0f, 0f, width.toFloat(), height.toFloat())): TranslatedTextBlock {
        assertTrue("valid translated source must be displayed: ${decision.status}", decision.status.isDisplayed)
        val prepared = requireNotNull(decision.prepared)
        assertEquals(source.translated.filterNot(Char::isWhitespace), prepared.layout.text.toString().filterNot(Char::isWhitespace))
        assertEquals(prepared.layout.text.length, prepared.layout.getLineEnd(prepared.layout.lineCount - 1))
        assertTrue((0 until prepared.layout.lineCount).all { prepared.layout.getEllipsisCount(it) == 0 })
        assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
        assertEquals(0f, prepared.layout.paint.letterSpacing, 0f)
        assertTrue("a success record must not hide text in a fraction-of-a-pixel font", prepared.layout.paint.textSize >= 1f)
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        try {
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(bitmap), Paint(Paint.ANTI_ALIAS_FLAG))
            val ink = Rect()
            for (y in 0 until height) for (x in 0 until width) if (Color.alpha(bitmap.getPixel(x, y)) > 32) ink.union(x, y, x + 1, y + 1)
            assertTrue("visible target glyph pixels are required", ink.width() >= 3 && ink.height() >= 2)
            assertTrue("visible ink $ink outside viewport $viewport", viewport.contains(RectF(ink)))
        } finally { bitmap.recycle() }
        return prepared
    }

    private fun displayArea(block: TranslatedTextBlock) = RectF(
        block.centerX - block.width / 2, block.centerY - block.height / 2,
        block.centerX + block.width / 2, block.centerY + block.height / 2)
}
