package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextSurface
import com.screentranslator.app.core.WritingDirection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BlackPanelLayoutTest {
    private val viewport = RectF(8f, 24f, 352f, 600f)
    private val placement = CapturePlacement(1f, 0f, 0f, 360f, viewport)

    @Test fun blackPanelKeepsWhiteInkAndClearsOriginalAnnotationsOutsideItsBounds() {
        val source = block("这段译文保持横排。", Rect(120, 140, 152, 280)).copy(
            writingDirection = WritingDirection.VERTICAL,
            surface = TextSurface(Rect(120, 140, 152, 280), listOf(EraseSpan(145, 122, 126, Color.YELLOW))))
        val panel = prepare(source)
        assertNull(panel.verticalLayout)
        assertEquals(16f, panel.layout.paint.textSize, 0f)
        assertEquals(Color.WHITE, panel.layout.paint.color)
        assertEquals(0f, panel.rotationDegrees, 0f)
        val rect = bounds(panel)
        val bitmap = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            panel.drawBackground(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
            assertEquals(0xe0000000.toInt(), bitmap.getPixel(rect.centerX().toInt(), rect.centerY().toInt()))
            assertEquals(Color.YELLOW, bitmap.getPixel(123, 145))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(10, 30))
            panel.drawInk(canvas)
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue(pixels.any { it == Color.WHITE })
        } finally { bitmap.recycle() }
    }

    @Test fun tinyEdgeLabelWidensAndWrapsBeforeReducingFontSize() {
        val source = block("为什么冒险者联盟会派一个等级这么低的人来？我们应该先回去报告情况。",
            Rect(340, 586, 350, 598))
        val panel = prepare(source)
        assertTrue(AdaptiveDisplayBounds.inside(bounds(panel), viewport))
        assertTrue(panel.width > source.bounds.width())
        assertEquals(16f, panel.layout.paint.textSize, 0f)
        assertTrue(panel.layout.lineCount > 1)
        assertEquals(source.translated.length, panel.layout.getLineEnd(panel.layout.lineCount - 1))
        assertTrue((0 until panel.layout.lineCount).none { panel.layout.getEllipsisCount(it) > 0 })
    }

    @Test fun exceptionallyLongTextUsesAnEllipsisAtTheReadingFloor() {
        val source = block("This is a long paragraph much wider than the original label. ".repeat(120),
            Rect(40, 220, 120, 250))
        val panel = prepare(source)
        assertTrue(AdaptiveDisplayBounds.inside(bounds(panel), viewport))
        assertEquals(14f, panel.layout.paint.textSize, 0f)
        assertTrue(panel.layout.getEllipsisCount(panel.layout.lineCount - 1) > 0)
    }

    private fun block(translation: String, bounds: Rect) = ScreenText("Original", bounds, Color.BLACK, Color.WHITE, 6f,
        translation, targetLanguageTag = "zh-CN")

    private fun prepare(block: ScreenText): TranslatedTextBlock {
        val decision = TranslatedTextBlock.prepareWithStatus(block, placement, 16f)
        assertTrue(decision.status.isDisplayed)
        return requireNotNull(decision.prepared)
    }

    private fun bounds(block: TranslatedTextBlock) = RectF(block.centerX - block.width / 2,
        block.centerY - block.height / 2, block.centerX + block.width / 2, block.centerY + block.height / 2)
}
