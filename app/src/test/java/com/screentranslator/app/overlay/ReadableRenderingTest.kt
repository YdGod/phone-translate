package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.RenderingSummary
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextGeometry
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
class ReadableRenderingTest {
    @Test fun compactNumbersAndLatinCannotBypassTheReadableFontFloor() {
        val text = "第2026年API版本！！"
        val decision = TranslatedTextBlock.prepareWithStatus(source("Original", text, Rect(10, 10, 190, 250), 24f)
            .copy(writingDirection = WritingDirection.VERTICAL), CapturePlacement(1f, 0f, 0f, 400f))
        assertEquals(RenderingStatus.DISPLAYED, decision.status)
        val prepared = requireNotNull(decision.prepared)
        val vertical = requireNotNull(prepared.verticalLayout)
        assertEquals(text, vertical.glyphs.joinToString("") { it.source })
        assertFalse("Four digits cannot be forced into one unreadably tiny cell", vertical.glyphs.any { it.source == "2026" })
        val probe = android.text.TextPaint(prepared.layout.paint).apply { textSize = 64f }
        val calibration = TextLayoutPolicy.profile(text, "zh-CN").calibrationText
        val bounds = Rect().also { probe.getTextBounds(calibration, 0, calibration.length, it) }
        val minimumSize = 64f * decision.minimumGlyphHeightPx / bounds.height()
        vertical.glyphs.forEach { glyph ->
            assertTrue("${glyph.source} font ${glyph.layout.paint.textSize} is below $minimumSize",
                glyph.layout.paint.textSize + .01f >= minimumSize)
            assertEquals(1f, glyph.layout.paint.textScaleX, 0f)
        }
    }

    @Test fun aShortGroupCanRemainTogetherWhenItsOwnFontIsReadable() {
        val text = "第12页"
        val vertical = requireNotNull(VerticalTextLayout.fit(text, 160f, 220f, Color.BLACK,
            32f, "zh-CN", minimumGlyphHeightPx = 12f))
        val group = requireNotNull(vertical.glyphs.firstOrNull { it.source == "12" })
        assertTrue(group.layout.paint.textSize >= 12f)
        assertEquals(text, vertical.glyphs.joinToString("") { it.source })
        assertEquals(1f, group.layout.paint.textScaleX, 0f)
    }

    @Test fun theReadingFloorUsesOutputPixelsRatherThanCaptureResolution() {
        val full = RectF(0f, 0f, 1080f, 2400f)
        val original = CapturePlacement.fit(1080, 2400, full, full)
        val halfCapture = CapturePlacement.fit(540, 1200, full, full)
        assertEquals(1080f, original.displayShortEdge, 0f)
        assertEquals(ReadableTextPolicy.minimumGlyphHeight(28f, original),
            ReadableTextPolicy.minimumGlyphHeight(14f, halfCapture), .001f)
        assertTrue(ReadableTextPolicy.minimumGlyphHeight(14f, halfCapture) >= 28f)
    }

    @Test fun aSmallTestImageIsNotGivenAUniformPhoneDpThreshold() {
        val small = ReadableTextPolicy.minimumGlyphHeight(8f, CapturePlacement(1f, 0f, 0f, 360f))
        val phone = ReadableTextPolicy.minimumGlyphHeight(8f, CapturePlacement(1f, 0f, 0f, 1080f))
        assertEquals(9f, small, .001f)
        assertEquals("Page width alone must not force a small source to become giant", 9f, phone, .001f)
        assertEquals(30f, ReadableTextPolicy.minimumGlyphHeight(20f, CapturePlacement(2f, 0f, 0f)), .001f)
        assertEquals("Readable 21px source print on a large comic page must not be forced to 31px", 21f,
            ReadableTextPolicy.minimumGlyphHeight(21f, CapturePlacement(1f, 0f, 0f, 1200f)), .001f)
    }

    @Test fun aTinyOriginalBoxCanUseItsExpandedBubbleAtAReadableSize() {
        val original = Rect(50, 30, 62, 70)
        val safe = Rect(20, 20, 180, 110)
        val source = source("原文", "这里能够使用气泡里的空白区域", original, 7f).copy(
            surface = TextSurface(safe, listOf(EraseSpan(35, 51, 58, Color.WHITE))))
        val decision = TranslatedTextBlock.prepareWithStatus(source, CapturePlacement(1f, 0f, 0f, 400f))
        assertEquals(RenderingStatus.DISPLAYED, decision.status)
        assertTrue(decision.minimumGlyphHeightPx >= 9f)
        val prepared = requireNotNull(decision.prepared)
        assertTrue(prepared.layout.paint.textSize >= 9f)
        assertEquals(source.translated, prepared.layout.text.toString())
        val output = Bitmap.createBitmap(220, 140, Bitmap.Config.ARGB_8888)
        try {
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(output), Paint())
            val ink = inkBounds(output)
            assertTrue(safe.contains(ink))
            assertTrue(ink.height() >= 9)
            assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
        } finally { output.recycle() }
    }

    @Test fun aLongTranslationUsesAnAdaptedVisibleLayoutInsteadOfDisappearing() {
        val safe = Rect(20, 20, 58, 40)
        val source = source("Original", "这是一段不能在如此狭小的范围内清晰显示的完整译文。", safe, 18f).copy(
            surface = TextSurface(safe, listOf(EraseSpan(24, 24, 54, Color.WHITE))))
        val decision = TranslatedTextBlock.prepareWithStatus(source, CapturePlacement(1f, 0f, 0f, 400f))
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decision.status)
        val prepared = requireNotNull(decision.prepared)
        assertEquals(source.translated, prepared.layout.text.toString())
        assertEquals(source.translated.length, prepared.layout.getLineEnd(prepared.layout.lineCount - 1))
        assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
        val image = Bitmap.createBitmap(420, 260, Bitmap.Config.ARGB_8888)
        try {
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(image), Paint())
            val ink = inkBounds(image)
            assertFalse("already translated text must produce visible pixels", ink.isEmpty)
            assertTrue(ink.width() >= 4 && ink.height() >= 2)
        } finally { image.recycle() }
    }

    @Test fun shallowSafeRegionStillUsesTopToBottomAndRightToLeftForVerticalSource() {
        val safe = Rect(10, 10, 170, 40)
        val source = source("原文", "字形保持自然完整", Rect(10, 10, 34, 160), 24f).copy(
            writingDirection = WritingDirection.VERTICAL, surface = TextSurface(safe, emptyList()))
        val decision = TranslatedTextBlock.prepareWithStatus(source, CapturePlacement(1f, 0f, 0f))
        assertTrue(decision.status.isDisplayed)
        assertFalse(decision.usedHorizontalFallback)
        val prepared = requireNotNull(decision.prepared)
        val vertical = requireNotNull(prepared.verticalLayout)
        assertTrue(vertical.columnCount > 1)
        val columns = vertical.glyphs.groupBy { it.column }.values.toList()
        assertTrue(columns[0].first().x > columns[1].first().x)
        assertTrue(columns.all { glyphs -> glyphs.zipWithNext().all { (a, b) -> a.y < b.y } })
        assertEquals(0f, prepared.rotationDegrees, 0f)
        assertEquals(source.translated, prepared.layout.text.toString())
        assertTrue(prepared.layout.paint.textSize >= decision.minimumGlyphHeightPx)
        val output = Bitmap.createBitmap(180, 70, Bitmap.Config.ARGB_8888)
        try {
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(output), Paint())
            assertTrue(safe.contains(inkBounds(output)))
        } finally { output.recycle() }
    }

    @Test fun readableVerticalWritingKeepsItsDirectionAndCompleteCharacters() {
        val source = source("Original", "竖排文字保持直立。", Rect(20, 20, 150, 210), 23f).copy(
            writingDirection = WritingDirection.VERTICAL)
        val decision = TranslatedTextBlock.prepareWithStatus(source, CapturePlacement(1f, 0f, 0f, 400f))
        assertEquals(RenderingStatus.DISPLAYED, decision.status)
        assertFalse(decision.usedHorizontalFallback)
        val prepared = requireNotNull(decision.prepared)
        val vertical = requireNotNull(prepared.verticalLayout)
        assertEquals(source.translated, vertical.glyphs.joinToString("") { it.source })
        assertEquals(0f, prepared.rotationDegrees, 0f)
        assertTrue(prepared.layout.paint.textSize >= decision.minimumGlyphHeightPx)
        assertTrue(vertical.glyphs.all { it.layout.paint.textScaleX == 1f })
    }

    @Test fun displayStatusSeparatesUnchangedMissingAdaptedAndInvalidRegions() {
        val base = source("Hello", "你好", Rect(10, 10, 130, 50), 20f)
        val placement = CapturePlacement(1f, 0f, 0f)
        assertEquals(RenderingStatus.NO_TRANSLATION, TranslatedTextBlock.prepareWithStatus(base.copy(translated = ""), placement).status)
        assertEquals(RenderingStatus.UNCHANGED, TranslatedTextBlock.prepareWithStatus(base.copy(translated = " Hello \n"), placement).status)
        val adapted = TranslatedTextBlock.prepareWithStatus(base.copy(surface = TextSurface(Rect(), emptyList())), placement)
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, adapted.status)
        assertNotNull(adapted.prepared)
        assertEquals(RenderingStatus.INVALID_GEOMETRY, TranslatedTextBlock.prepareWithStatus(base.copy(bounds = Rect(), geometry = TextGeometry(20f, 20f, 0f, 30f, 0f)), placement).status)
        assertEquals(RenderingStatus.INVALID_GEOMETRY, TranslatedTextBlock.prepareWithStatus(base, CapturePlacement(Float.NaN, 0f, 0f)).status)
    }

    @Test fun adaptedTranslationsCountAsDisplayedAndDoNotSendTheReaderAwayForSpace() {
        val summary = RenderingSummary.from(listOf(RenderingStatus.DISPLAYED, RenderingStatus.UNCHANGED,
            RenderingStatus.DISPLAYED_ADAPTED, RenderingStatus.DISPLAYED_ADAPTED, RenderingStatus.NO_TRANSLATION))
        assertEquals(5, summary.total)
        assertEquals(3, summary.displayed)
        assertEquals(2, summary.adapted)
        assertEquals(0, summary.unshown)
        assertEquals(1, summary.noTranslation)
        assertTrue(summary.statusSuffix.contains("已适配显示"))
        assertFalse(summary.statusSuffix.contains("空间不足"))
        assertFalse(summary.statusSuffix.contains("完整译文"))
        assertEquals(1, RenderingSummary.from(listOf(RenderingStatus.INVALID_GEOMETRY)).unshown)
        assertEquals("", RenderingSummary.from(listOf(RenderingStatus.DISPLAYED, RenderingStatus.UNCHANGED)).statusSuffix)
    }

    private fun source(text: String, translated: String, bounds: Rect, glyphHeight: Float) =
        ScreenText(text, bounds, Color.BLACK, Color.WHITE, glyphHeight, translated, targetLanguageTag = "zh-CN")

    private fun inkBounds(bitmap: Bitmap): Rect {
        var left = bitmap.width; var top = bitmap.height; var right = -1; var bottom = -1
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in row.indices) if (Color.alpha(row[x]) > 32) {
                left = minOf(left, x); top = minOf(top, y); right = maxOf(right, x); bottom = maxOf(bottom, y)
            }
        }
        return if (right < left) Rect() else Rect(left, top, right + 1, bottom + 1)
    }
}
