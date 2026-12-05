package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextContrast
import com.screentranslator.app.core.TextGeometry
import com.screentranslator.app.core.TextSurface
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.WritingDirection
import com.screentranslator.app.core.RenderingStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VerticalTextLayoutTest {
    @Test fun realLionDialogueUsesAVisibleFontInsideItsFortyFivePixelSafeWidth() {
        val text = "我舍弃了狮子！"
        val safe = Rect(340, 196, 385, 337)
        val source = source(text, Rect(329, 194, 379, 339)).copy(lineHeight = 25.5f,
            surface = TextSurface(safe, emptyList()))
        val decision = TranslatedTextBlock.prepareWithStatus(source, CapturePlacement(1f, 0f, 0f))
        assertEquals("This real speech region must still display the complete readable dialogue", RenderingStatus.DISPLAYED, decision.status)
        val prepared = requireNotNull(assertDisplayedComplete(source))
        assertTrue("A normal 45x141 dialogue must not collapse to a nominal tiny size", prepared.layout.paint.textSize >= 12f)
        assertEquals(text, prepared.layout.text.toString())
        prepared.verticalLayout?.let { vertical ->
            assertEquals(text, vertical.glyphs.joinToString("") { it.source })
            assertTrue(vertical.glyphs.all { it.inkBounds.left >= 0f && it.inkBounds.top >= 0f &&
                it.inkBounds.right <= 45f && it.inkBounds.bottom <= 141f })
        } ?: assertTrue("Any alternative must be the explicit upright fallback", decision.usedHorizontalFallback)
        assertEquals(0f, prepared.rotationDegrees, 0f)
        val rendered = Bitmap.createBitmap(389, 585, Bitmap.Config.ARGB_8888)
        try {
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(rendered), Paint())
            val ink = inkBounds(rendered)
            assertTrue(safe.contains(ink))
            var count = 0
            for (y in safe.top until safe.bottom) for (x in safe.left until safe.right)
                if (Color.alpha(rendered.getPixel(x, y)) > 32) count++
            assertTrue("The complete dialogue must produce a substantial visible raster, not erase-only output", count > 200)
        } finally { rendered.recycle() }
    }

    @Test fun actualComicPhrasesStayReadableOrWaitForAConfirmedLargerSafeRegion() {
        data class Case(val text: String, val width: Int, val height: Int, val sourceHeight: Float)
        val cases = listOf(
            Case("那时候我们谁都是探险家啊——", 84, 205, 24f),
            Case("大概这么长……不，还要更长！", 60, 110, 20f),
            Case("然后咻地一下冒出来了个东西", 30, 110, 16f),
            Case("然后正想抓住那家伙的时候——", 65, 130, 22f),
            Case("你笑什么啊", 35, 110, 20f),
            Case("我觉得一定会很开心", 39, 145, 23f),
        )
        cases.forEach { case ->
            val original = source(case.text, Rect(10, 10, 10 + case.width, 10 + case.height))
                .copy(lineHeight = case.sourceHeight)
            assertDisplayedComplete(original)
            val expanded = original.copy(surface = TextSurface(Rect(10, 10, 190, 260), emptyList()))
            val prepared = requireNotNull(assertDisplayedComplete(expanded)) { "${case.text}: confirmed space must fit a readable result" }
            assertEquals(case.text, prepared.layout.text.toString())
            assertFits(prepared)
        }
    }

    @Test fun glyphRasterOverhangNeverExtendsPastARightAlignedCell() {
        for (width in listOf(25, 31, 45, 63)) for (text in listOf("我舍弃了狮子！", "「你好。」", "国语……啊——")) {
            val original = source(text, Rect(10, 10, 10 + width, 160))
            assertDisplayedComplete(original)
            // Do not force an ant-sized fit in the short original. Retain the exact
            // narrow width and give the same words enough safe height to test overhang.
            val expanded = original.copy(surface = TextSurface(Rect(10, 10, 10 + width, 300), emptyList()))
            val prepared = requireNotNull(assertDisplayedComplete(expanded)) { "$text should fit at a readable size in width $width with sufficient height" }
            val vertical = requireNotNull(prepared.verticalLayout) { "The expanded region must support the original vertical writing direction" }
            assertTrue(prepared.layout.paint.textSize >= 9f)
            assertEquals(text, vertical.glyphs.joinToString("") { it.source })
            vertical.glyphs.forEach { glyph ->
                assertTrue("Right-edge ink overflow for ${glyph.source}", glyph.inkBounds.right <= width)
                assertTrue("Top-edge ink overflow for ${glyph.source}", glyph.inkBounds.top >= 0f)
                assertTrue("Left-edge ink overflow for ${glyph.source}", glyph.inkBounds.left >= 0f)
                assertTrue("Bottom-edge ink overflow for ${glyph.source}", glyph.inkBounds.bottom <= 290f)
            }
            assertFits(prepared)
        }
    }

    @Test fun anImpossibleVerticalBoxFallsBackToAVisibleCompleteTranslation() {
        val translated = source("不能清空原文以后什么也看不见", Rect(10, 10, 100, 100)).copy(
            surface = TextSurface(Rect(20, 20, 23, 23), listOf(EraseSpan(12, 12, 80, Color.WHITE))))
        val decision = TranslatedTextBlock.prepareWithStatus(translated, CapturePlacement(1f, 0f, 0f))
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decision.status)
        val prepared = requireNotNull(decision.prepared)
        assertEquals(translated.translated, prepared.layout.text.toString())
        assertEquals(0f, prepared.rotationDegrees, 0f)
        assertFits(prepared)
        // The low-level vertical shaper may reject an impossible cell; the screen renderer may not.
        assertNull(VerticalTextLayout.fit("中文", 3f, 3f, Color.BLACK, 22f, "zh-CN"))
    }

    @Test fun verticalWritingDoesNotRotateTheGlyphEvenWhenOcrReportsNinetyDegrees() {
        val source = source("上", Rect(20, 20, 58, 160)).copy(
            geometry = TextGeometry(39f, 90f, 140f, 38f, 90f))
        val prepared = prepare(source)
        assertEquals(0f, prepared.rotationDegrees, 0f)
        assertEquals(38f, prepared.width, 0f)
        assertEquals(140f, prepared.height, 0f)
        val vertical = requireNotNull(prepared.verticalLayout)
        val glyph = vertical.glyphs.single()
        assertEquals("上", glyph.displayed)
        assertEquals(1f, glyph.layout.paint.textScaleX, 0f)
        val actual = Bitmap.createBitmap(100, 190, Bitmap.Config.ARGB_8888)
        val uprightReference = Bitmap.createBitmap(100, 190, Bitmap.Config.ARGB_8888)
        try {
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(actual), Paint(Paint.ANTI_ALIAS_FLAG))
            // Draw the same font with Android's ordinary upright text renderer. This
            // independent canvas has no rotated paragraph transform.
            val expectedCanvas = Canvas(uprightReference)
            expectedCanvas.translate(20f + glyph.x, 20f + glyph.y)
            glyph.layout.draw(expectedCanvas)
            assertTrue("A vertical ideograph must have exactly the upright font silhouette", actual.sameAs(uprightReference))
            val ink = inkBounds(actual)
            assertTrue(ink.width() > 10 && ink.height() > 10)
        } finally { actual.recycle(); uprightReference.recycle() }
    }

    @Test fun charactersAdvanceDownwardAndColumnsAdvanceRightToLeft() {
        val prepared = prepare(source("一二三四五六七八九十", Rect(20, 20, 108, 130)))
        val vertical = requireNotNull(prepared.verticalLayout)
        assertTrue(vertical.columnCount >= 2)
        assertEquals("一二三四五六七八九十", vertical.glyphs.joinToString("") { it.source })
        vertical.glyphs.zipWithNext().forEach { (first, next) ->
            if (first.column == next.column) assertTrue(next.inkBounds.centerY() > first.inkBounds.centerY())
            else assertTrue(next.inkBounds.centerX() < first.inkBounds.centerX())
        }
        assertFits(prepared)
    }

    @Test fun verticalTargetKeepsCombiningMarksEmojiLatinWordsAndPunctuationComplete() {
        val text = "「日本語」AIと2026年、e\u0301と👩‍💻…！！"
        val prepared = prepare(source(text, Rect(10, 10, 170, 210)).copy(targetLanguageTag = "ja"))
        val vertical = requireNotNull(prepared.verticalLayout)
        assertEquals(text, vertical.glyphs.joinToString("") { it.source })
        assertTrue(vertical.glyphs.any { it.source == "AI" })
        assertEquals("2026", vertical.glyphs.filter { it.source.all(Char::isDigit) }.joinToString("") { it.source })
        assertTrue(vertical.glyphs.any { it.source == "e\u0301" })
        assertTrue(vertical.glyphs.any { it.source == "👩‍💻" })
        assertTrue(vertical.glyphs.all { it.layout.paint.textScaleX == 1f && it.layout.paint.letterSpacing == 0f })
        assertEquals(text, prepared.layout.text.toString())
        assertFits(prepared)
    }

    @Test fun explicitNewlinesStartNewColumnsAndLongLatinRunsStayUpright() {
        val text = "你好\nOpenAI文字"
        val vertical = requireNotNull(prepare(source(text, Rect(10, 10, 190, 250))).verticalLayout)
        val first = vertical.glyphs.first()
        val latin = vertical.glyphs.first { it.source == "O" }
        assertTrue(latin.column > first.column)
        assertEquals(0, latin.row)
        assertEquals("你好OpenAI文字", vertical.glyphs.joinToString("") { it.source })
        assertTrue(vertical.glyphs.filter { it.source.length == 1 && it.source[0] in 'A'..'z' }
            .all { it.layout.paint.textScaleX == 1f })
    }

    @Test fun longVerticalTranslationUsesOnlyReadableShrinkingAndRetainsEveryCharacter() {
        val bounds = Rect(10, 10, 65, 160)
        val short = prepare(source("中文", bounds))
        val text = "这是一段比较长的中文漫画对白，需要完整排进有限的气泡区域。"
        val original = source(text, bounds)
        assertDisplayedComplete(original)?.let { compact ->
            assertTrue(compact.layout.paint.textSize < short.layout.paint.textSize)
            assertEquals(text, compact.layout.text.toString())
            assertFits(compact)
        }
        val expanded = original.copy(surface = TextSurface(Rect(10, 10, 190, 260), emptyList()))
        val long = requireNotNull(assertDisplayedComplete(expanded)) { "Expanded bubble must retain a complete readable paragraph" }
        assertEquals(text, long.layout.text.toString())
        assertEquals(text, requireNotNull(long.verticalLayout).glyphs.joinToString("") { it.source })
        assertFits(long)
    }

    @Test fun changingColumnWidthDoesNotStretchTheSameUprightGlyph() {
        val narrow = prepare(source("上", Rect(20, 20, 50, 160)))
        val wide = prepare(source("上", Rect(20, 20, 110, 160)))
        val a = narrow.verticalLayout!!.glyphs.single().inkBounds
        val b = wide.verticalLayout!!.glyphs.single().inkBounds
        assertEquals(a.width(), b.width(), .1f)
        assertEquals(a.height(), b.height(), .1f)
        assertEquals(narrow.layout.paint.textSize, wide.layout.paint.textSize, .01f)
    }

    @Test fun safeSurfaceControlsBothVerticalInkAndIndependentSourceErasure() {
        val safe = Rect(60, 30, 118, 168)
        val source = source("直立中文对白！！", Rect(20, 20, 150, 180)).copy(
            foreground = Color.rgb(220, 220, 220),
            surface = TextSurface(safe, listOf(EraseSpan(17, 152, 158, Color.WHITE))))
        val prepared = prepare(source)
        val output = Bitmap.createBitmap(180, 200, Bitmap.Config.ARGB_8888)
        val inkOnly = Bitmap.createBitmap(180, 200, Bitmap.Config.ARGB_8888)
        try {
            prepared.draw(Canvas(output), Paint())
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(inkOnly), Paint())
            assertEquals(Color.WHITE, output.getPixel(154, 17))
            assertEquals(Color.TRANSPARENT, inkOnly.getPixel(154, 17))
            assertTrue(safe.contains(inkBounds(inkOnly)))
            assertTrue(TextContrast.ratio(prepared.layout.paint.color, Color.WHITE) >= 4.5)
            assertTrue(prepared.verticalLayout!!.glyphs.all { TextContrast.ratio(it.layout.paint.color, Color.WHITE) >= 4.5 })
            assertEquals("Source palette remains available for image cleanup", Color.rgb(220, 220, 220), source.foreground)
        } finally { output.recycle(); inkOnly.recycle() }
    }

    @Test fun englishTargetUsesUprightHorizontalTextEvenForVerticalSource() {
        val prepared = prepare(source("Please listen to me!", Rect(10, 10, 95, 200)).copy(
            targetLanguageTag = "en", geometry = TextGeometry(52.5f, 105f, 190f, 85f, 90f)))
        assertNull(prepared.verticalLayout)
        assertEquals(0f, prepared.rotationDegrees, 0f)
        assertEquals("Please listen to me!", prepared.layout.text.toString())
        assertFits(prepared)
    }

    @Test fun unrelatedRotatedHorizontalLabelsKeepTheirExistingOrientation() {
        val prepared = prepare(source("Rotated label", Rect(20, 20, 45, 170)).copy(
            writingDirection = WritingDirection.HORIZONTAL, targetLanguageTag = "en",
            geometry = TextGeometry(32.5f, 95f, 150f, 25f, 90f)))
        assertNull(prepared.verticalLayout)
        assertEquals(90f, prepared.rotationDegrees, 0f)
    }

    private fun source(text: String, bounds: Rect) = ScreenText("元の文章", bounds, Color.BLACK, Color.WHITE, 22f,
        translated = text, targetLanguageTag = "zh-CN", writingDirection = WritingDirection.VERTICAL)

    private fun prepare(source: ScreenText) = requireNotNull(TranslatedTextBlock.prepare(source, CapturePlacement(1f, 0f, 0f)))

    private fun assertDisplayedComplete(source: ScreenText): TranslatedTextBlock? {
        val expected = source.translated
        val decision = TranslatedTextBlock.prepareWithStatus(source, CapturePlacement(1f, 0f, 0f))
        if (decision.status.isDisplayed) {
            val prepared = requireNotNull(decision.prepared)
            assertEquals(expected, prepared.layout.text.toString())
            assertEquals(expected.length, prepared.layout.getLineEnd(prepared.layout.lineCount - 1))
            assertTrue((0 until prepared.layout.lineCount).all { prepared.layout.getEllipsisCount(it) == 0 })
            assertEquals(0f, prepared.rotationDegrees, 0f)
            assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
            assertEquals(0f, prepared.layout.paint.letterSpacing, 0f)
            val probe = android.text.TextPaint(prepared.layout.paint).apply { textSize = 64f }
            val reference = TextLayoutPolicy.profile(expected, source.targetLanguageTag).calibrationText
            val bounds = Rect().also { probe.getTextBounds(reference, 0, reference.length, it) }
            val minimumSize = 64f * decision.minimumGlyphHeightPx / bounds.height().coerceAtLeast(1)
            assertTrue("Displayed text must remain above the reading floor", prepared.layout.paint.textSize + .01f >= minimumSize)
            prepared.verticalLayout?.let { vertical ->
                assertEquals(expected.replace("\r", "").replace("\n", ""), vertical.glyphs.joinToString("") { it.source })
                assertTrue(vertical.glyphs.all { it.layout.paint.textSize + .01f >= minimumSize && it.layout.paint.textScaleX == 1f })
            } ?: assertTrue("Vertical source may only change through the explicit readable fallback", decision.usedHorizontalFallback)
            assertFits(prepared)
            return prepared
        }
        fail("Every valid translated vertical region must be displayed; got ${decision.status}")
        return null
    }

    private fun assertFits(block: TranslatedTextBlock) {
        val local = RectF(block.inkBounds).apply { offset(block.textOffsetX, block.textOffsetY) }
        assertTrue(local.left >= -.01f && local.top >= -.01f && local.right <= block.width + .01f && local.bottom <= block.height + .01f)
        assertEquals(block.layout.text.length, block.layout.getLineEnd(block.layout.lineCount - 1))
        val output = Bitmap.createBitmap(maxOf(250, kotlin.math.ceil(block.centerX + block.width / 2).toInt() + 20),
            maxOf(300, kotlin.math.ceil(block.centerY + block.height / 2).toInt() + 20), Bitmap.Config.ARGB_8888)
        try {
            block.copy(background = Color.TRANSPARENT).draw(Canvas(output), Paint())
            val ink = inkBounds(output)
            val area = Rect((block.centerX - block.width / 2).toInt(), (block.centerY - block.height / 2).toInt(),
                kotlin.math.ceil(block.centerX + block.width / 2).toInt(), kotlin.math.ceil(block.centerY + block.height / 2).toInt())
            assertTrue("Actual glyph pixels must be visible", ink.width() > 3 && ink.height() > 3)
            assertTrue("Actual glyph pixels must stay inside the layout box", area.contains(ink))
        } finally { output.recycle() }
    }

    private fun inkBounds(bitmap: Bitmap): Rect {
        val bounds = Rect()
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width)
            if (Color.alpha(bitmap.getPixel(x, y)) > 32) bounds.union(x, y, x + 1, y + 1)
        return bounds
    }
}

