package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.StaticLayout
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextAlignment
import com.screentranslator.app.core.TextGeometry
import com.screentranslator.app.core.TranslationResultSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Native text shaping is necessary: legacy graphics shadows do not measure real glyphs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TranslationLayerTest {
    @Test fun preservedKanaDoesNotReportAVisibleTranslation() {
        val blocks = listOf(
            ScreenText("あ い う", Rect(10, 10, 190, 40), Color.BLACK, Color.WHITE, 25f, "あ い う"),
            ScreenText("Google", Rect(10, 60, 190, 90), Color.BLACK, Color.WHITE, 25f, "  Google\n"),
        )
        val result = TranslationResultSummary.from(blocks)
        assertEquals(2, result.recognized)
        assertEquals(0, result.changed)
        assertEquals(2, result.unchanged)
        assertTrue(result.status().contains("译文与原文相同，已保留原文"))
        assertTrue(!result.status().contains("已翻译"))
        assertTrue(blocks.mapNotNull { TranslatedTextBlock.prepare(it, CapturePlacement(1f, 0f, 0f)) }.isEmpty())
    }

    @Test fun mixedResultsCountOnlyChangedNonblankTextThatTheOverlayWillDraw() {
        val blocks = listOf(
            ScreenText("See more images", Rect(10, 10, 200, 40), Color.BLACK, Color.WHITE, 25f, "查看更多图片"),
            ScreenText("あ い う", Rect(10, 60, 200, 90), Color.BLACK, Color.WHITE, 25f, "あ い う"),
            ScreenText("Google", Rect(10, 110, 200, 140), Color.BLACK, Color.WHITE, 25f, "Google"),
            ScreenText("Untranslated", Rect(10, 160, 200, 190), Color.BLACK, Color.WHITE, 25f, ""),
        )
        val result = TranslationResultSummary.from(blocks)
        val rendered = blocks.mapNotNull { TranslatedTextBlock.prepare(it, CapturePlacement(1f, 0f, 0f)) }
        assertEquals(4, result.recognized)
        assertEquals(1, result.changed)
        assertEquals(rendered.size, result.changed)
        assertEquals("查看更多图片", rendered.single().layout.text.toString())
        assertEquals(2, result.unchanged)
        assertEquals(1, result.missing)
        assertTrue(result.status().contains("译文有变化 1 · 原样保留 2"))
    }

    @Test fun longerTranslationShrinksToOriginalRectangleWithoutLosingText() {
        val short = TranslationTextFitter.fit("Settings", 180f, 48f, Color.BLACK)
        val text = "Change the language used for all translated text on this screen."
        val long = TranslationTextFitter.fit(text, 180f, 48f, Color.BLACK)

        assertTrue(long.paint.textSize < short.paint.textSize)
        assertFitsCompletely(long, text, 180f, 48f)
        assertTrue(long.lineCount >= 2)
    }

    @Test fun largeTitlesCanGrowAndSmallLabelsCanShrinkBeyondOldFontLimits() {
        val title = TranslationTextFitter.fit("Welcome", 500f, 120f, Color.BLACK)
        val label = TranslationTextFitter.fit("A longer translated label", 64f, 12f, Color.BLACK)

        assertTrue("large source title should not be capped at 30 pixels", title.paint.textSize > 30f)
        assertTrue("small labels must fit instead of being ellipsized at 10 pixels", label.paint.textSize < 10f)
        assertFitsCompletely(title, "Welcome", 500f, 120f)
        assertFitsCompletely(label, "A longer translated label", 64f, 12f)
    }

    @Test fun mixedScriptsAndExplicitNewlinesKeepTheCompleteTranslationAndColor() {
        val text = "屏幕翻译\nHello, 世界！日本語と한국어。"
        val color = Color.rgb(23, 104, 172)
        val layout = TranslationTextFitter.fit(text, 160f, 65f, color)

        assertFitsCompletely(layout, text, 160f, 65f)
        assertTrue(layout.lineCount >= 2)
        assertEquals(color, layout.paint.color)
    }

    @Test fun unbrokenLongWordsAreMeasuredHorizontallyAsWellAsVertically() {
        val text = "Pneumonoultramicroscopicsilicovolcanoconiosis"
        val layout = TranslationTextFitter.fit(text, 92f, 35f, Color.BLACK)

        assertFitsCompletely(layout, text, 92f, 35f)
    }

    @Test fun alignmentPreservesPhysicalSourceSideWhenTargetIsRightToLeft() {
        val text = "مرحبا"
        val left = TranslationTextFitter.fit(text, 200f, 24f, Color.BLACK, TextAlignment.START)
        val right = TranslationTextFitter.fit(text, 200f, 24f, Color.BLACK, TextAlignment.END)
        val center = TranslationTextFitter.fit(text, 200f, 24f, Color.BLACK, TextAlignment.CENTER)

        assertEquals(0f, left.getLineLeft(0), 0.2f)
        assertEquals(200f, right.getLineRight(0), 0.2f)
        assertEquals(100f, (center.getLineLeft(0) + center.getLineRight(0)) / 2f, 0.2f)
    }

    @Test fun appCaptureUsesSystemBarOffsetEvenOnTallDisplays() {
        val full = RectF(0f, 0f, 1080f, 2400f)
        val app = RectF(0f, 24f, 1080f, 2352f)
        val placement = CapturePlacement.fit(1080, 2328, full, app)

        assertEquals(1f, placement.scale, 0.0001f)
        assertEquals(0f, placement.offsetX, 0.0001f)
        assertEquals(24f, placement.offsetY, 0.0001f)
    }

    @Test fun wholeDisplayCaptureRescalesAndAccountsForOverlayOrigin() {
        val placement = CapturePlacement.fit(540, 1200,
            RectF(0f, 0f, 1080f, 2400f), RectF(0f, 24f, 1080f, 2352f), 0f, 24f)

        assertEquals(2f, placement.scale, 0.0001f)
        assertEquals(0f, placement.offsetX, 0.0001f)
        assertEquals(-24f, placement.offsetY, 0.0001f)
    }

    @Test fun textAndBackgroundRotateTogetherInsideOriginalOrientedFootprint() {
        val source = ScreenText("Original", Rect(188, 150, 212, 250), Color.BLUE,
            Color.RED, 24f, "I", TextGeometry(200f, 200f, 100f, 24f, 90f))
        val block = TranslatedTextBlock.prepare(source, CapturePlacement(1f, 0f, 0f))!!
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        try {
            block.draw(Canvas(bitmap), Paint(Paint.ANTI_ALIAS_FLAG))
            assertEquals(90f, block.rotationDegrees, 0f)
            assertEquals(100f, block.width, 0f)
            assertEquals(24f, block.height, 0f)
            assertEquals("must not paint an unrotated horizontal rectangle", Color.TRANSPARENT, bitmap.getPixel(160, 200))
            assertEquals("background follows the vertical rotated rectangle", Color.RED, bitmap.getPixel(187, 160))
            val readableInk = com.screentranslator.app.core.TextContrast.readable(Color.BLUE, Color.RED)
            assertTrue(com.screentranslator.app.core.TextContrast.ratio(readableInk, Color.RED) >= 4.5)
            var inkPixels = 0
            for (y in 148..252) for (x in 186..214) {
                if (bitmap.getPixel(x, y) == readableInk) inkPixels++
            }
            assertTrue("real glyphs must retain their orientation while using readable ink", inkPixels > 0)
        } finally { bitmap.recycle() }
    }

    @Test fun geometryIsScaledAroundItsCenterRatherThanTheAxisAlignedBounds() {
        val source = ScreenText("Title", Rect(10, 10, 110, 110), Color.BLACK,
            Color.WHITE, 16f, "Translated title", TextGeometry(60f, 60f, 120f, 20f, 45f))
        val block = TranslatedTextBlock.prepare(source, CapturePlacement(2f, 7f, 11f))!!

        assertEquals(127f, block.centerX, 0f)
        assertEquals(131f, block.centerY, 0f)
        assertEquals(240f, block.width, 0f)
        assertEquals(40f, block.height, 0f)
        assertEquals(45f, block.rotationDegrees, 0f)
        assertEquals(source.translated, block.layout.text.toString())
        assertEquals(source.translated.length, block.layout.getLineEnd(block.layout.lineCount - 1))
        assertTrue("visible glyphs, not unused font metric padding, fit the source box", block.inkBounds.width() <= 240f && block.inkBounds.height() <= 40f)
    }

    private fun assertFitsCompletely(layout: StaticLayout, text: String, width: Float, height: Float) {
        assertEquals(text, layout.text.toString())
        assertEquals(text.length, layout.getLineEnd(layout.lineCount - 1))
        assertTrue("layout height ${layout.height} must fit $height", layout.height <= height)
        for (line in 0 until layout.lineCount) {
            assertEquals(0, layout.getEllipsisCount(line))
            assertTrue("line width ${layout.getLineMax(line)} must fit $width", layout.getLineMax(line) <= width + 0.02f)
        }
    }
}
