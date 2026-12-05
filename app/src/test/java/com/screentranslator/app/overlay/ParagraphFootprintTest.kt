package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextAlignment
import com.screentranslator.app.core.TextGeometry
import com.screentranslator.app.core.TextSurface
import com.screentranslator.app.core.RenderingStatus
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/** Native pixels, rather than container dimensions, detect squashed or elongated glyphs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ParagraphFootprintTest {
    @Test fun widerEnglishContainerDoesNotStretchTheSameChineseLabel() {
        val narrow = source("Experiments", "实验", 140, 28, 24f)
        val wide = source("An even longer English label", "实验", 300, 28, 24f)
        val first = render(narrow)
        val second = render(wide)
        try {
            val a = inkBounds(first)
            val b = inkBounds(second)
            assertEquals("natural glyph width must not follow the source container width", a.width().toFloat(), b.width().toFloat(), 2f)
            assertEquals(a.height().toFloat(), b.height().toFloat(), 2f)
            assertTrue("short translation should leave ordinary whitespace: $b", b.width() < 100)
            assertTrue("do not solve stretching by making text tiny: $b", b.height() >= 20)
        } finally { first.recycle(); second.recycle() }
    }

    @Test fun twoLineEnglishHeadingDoesNotMakeOneLineChineseTwiceAsTall() {
        val single = source("Home search", "主屏幕搜索设置", 350, 40, 34f)
        val twoLines = source("Home screen search\nsettings", "主屏幕搜索设置", 350, 80, 34f, 2)
        val first = render(single)
        val second = render(twoLines)
        try {
            val a = inkBounds(first)
            val b = inkBounds(second)
            assertEquals(a.width().toFloat(), b.width().toFloat(), 3f)
            assertEquals(a.height().toFloat(), b.height().toFloat(), 2f)
            assertTrue("heading size follows its source line, not its 80px paragraph: $b", b.height() in 28..37)
            assertTrue("one-line translation starts at the original paragraph top: $b", b.top <= twoLines.bounds.top + 2)
        } finally { first.recycle(); second.recycle() }
    }

    @Test fun titleBodyAndCaptionKeepTheirRelativeSizeHierarchy() {
        val blocks = listOf(
            source("Heading", "搜索设置", 330, 42, 34f),
            source("Body", "搜索设置", 330, 28, 20f),
            source("Caption", "搜索设置", 330, 18, 13f)
        )
        val sizes = blocks.map { TranslatedTextBlock.prepare(it, placement)!!.layout.paint.textSize }
        val heights = blocks.map { block -> render(block).let { bitmap -> try { inkBounds(bitmap).height() } finally { bitmap.recycle() } } }
        assertTrue(sizes[0] > sizes[1] && sizes[1] > sizes[2])
        assertTrue("visual hierarchy must survive CJK fallback metrics: $heights", heights[0] > heights[1] * 1.3f)
        assertTrue(heights[1] > heights[2] * 1.2f)
    }

    @Test fun longTranslationStaysCompleteAndVisibleEvenWhenItNeedsSmallerText() {
        val short = TranslatedTextBlock.prepare(source("Settings", "设置", 130, 24, 22f), placement)!!
        val text = "管理搜索结果中显示的应用、人物等内容。"
        val original = source("Original", text, 130, 24, 22f)
        val decision = TranslatedTextBlock.prepareWithStatus(original, placement)
        assertTrue(decision.status.isDisplayed)
        val compact = requireNotNull(decision.prepared)
        assertTrue(compact.layout.paint.textSize <= short.layout.paint.textSize)
        assertComplete(compact, text)
        assertEquals(1f, compact.layout.paint.textScaleX, 0f)
        assertEquals(0f, compact.layout.paint.letterSpacing, 0f)
        val compactImage = Bitmap.createBitmap(400, 220, Bitmap.Config.ARGB_8888)
        compactImage.eraseColor(Color.WHITE)
        try {
            compact.draw(Canvas(compactImage), Paint(Paint.ANTI_ALIAS_FLAG))
            assertTrue("an adapted paragraph must produce actual visible ink", inkBounds(compactImage).height() >= 2)
        } finally { compactImage.recycle() }
        val safe = Rect(20, 20, 280, 100)
        val expanded = original.copy(surface = TextSurface(safe, emptyList()))
        val readable = TranslatedTextBlock.prepareWithStatus(expanded, placement)
        assertEquals("More confirmed bubble space must permit the full text", RenderingStatus.DISPLAYED, readable.status)
        val long = requireNotNull(readable.prepared)
        assertComplete(long, text)
        assertTrue(long.layout.paint.textSize >= readable.minimumGlyphHeightPx)
        assertEquals(1f, long.layout.paint.textScaleX, 0f)
        assertEquals(0f, long.layout.paint.letterSpacing, 0f)
        val bitmap = render(expanded)
        try { assertContained(inkBounds(bitmap), safe) } finally { bitmap.recycle() }
    }

    @Test fun explicitTargetLineBreaksRemainWithoutAddingSpacesInsideCjk() {
        val text = "温和清洁毛孔，\n帮助肌肤保持清爽。\n每天早晚均可使用。"
        val original = source("Original three lines", text, 160, 70, 18f, 3)
        val block = TranslatedTextBlock.prepare(original, placement)!!
        assertTrue(block.layout.text.contains('\n'))
        assertFalse(block.layout.text.contains(' '))
        assertComplete(block, text)
        assertTrue(block.layout.lineCount >= 2)
        val bitmap = render(original)
        try { assertContained(inkBounds(bitmap), original.bounds) } finally { bitmap.recycle() }
    }

    @Test fun accentedLatinKoreanJapaneseAndArabicRemainNaturalAndInsideTheirBoxes() {
        for (text in listOf("Crème brûlée", "한국어 번역", "日本語の翻訳", "مرحبا بالعالم")) {
            val small = source("Different original", text, 220, 34, 25f)
            val wide = source("Another original", text, 340, 34, 25f)
            val first = render(small)
            val second = render(wide)
            try {
                val a = inkBounds(first)
                val b = inkBounds(second)
                assertContained(a, small.bounds)
                assertContained(b, wide.bounds)
                assertEquals("$text should not change aspect when only width increases", a.width().toFloat(), b.width().toFloat(), 3f)
                assertEquals(a.height().toFloat(), b.height().toFloat(), 2f)
            } finally { first.recycle(); second.recycle() }
        }
    }

    @Test fun physicalAlignmentSurvivesArabicShapingAndUnusedHorizontalSpace() {
        val inks = TextAlignment.entries.associateWith { alignment ->
            val original = source("Search", "مرحبا", 220, 32, 24f).copy(alignment = alignment)
            val bitmap = render(original)
            try { inkBounds(bitmap) } finally { bitmap.recycle() }
        }
        assertEquals(20f, inks.getValue(TextAlignment.START).left.toFloat(), 2f)
        assertEquals(240f, inks.getValue(TextAlignment.END).right.toFloat(), 2f)
        assertEquals(130f, inks.getValue(TextAlignment.CENTER).exactCenterX(), 2f)
        assertEquals(inks.getValue(TextAlignment.START).width().toFloat(), inks.getValue(TextAlignment.END).width().toFloat(), 2f)
    }

    @Test fun backgroundStillErasesTheWholeOriginalParagraphWhenTranslationIsShort() {
        val original = source("Experiments", "实验", 260, 30, 23f)
        val bitmap = Bitmap.createBitmap(400, 180, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            val canvas = Canvas(bitmap)
            canvas.drawRect(20f, 24f, 280f, 46f, Paint().apply { color = Color.BLACK })
            TranslatedTextBlock.prepare(original, placement)!!.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
            assertEquals("source text beyond the shorter translation must still be erased", Color.WHITE, bitmap.getPixel(250, 35))
            val ink = inkBounds(bitmap)
            assertTrue(ink.width() < 100)
            assertContained(ink, original.bounds)
        } finally { bitmap.recycle() }
    }

    @Test fun rotationRotatesNaturalGlyphsWithoutChangingTheirAspect() {
        val original = source("Experiments", "实验", 180, 28, 24f).copy(
            geometry = TextGeometry(140f, 120f, 180f, 28f, 0f)
        )
        val first = render(original, 300, 300)
        val second = render(original.copy(geometry = original.geometry.copy(rotationDegrees = 90f)), 300, 300)
        try {
            val a = inkBounds(first)
            val b = inkBounds(second)
            assertEquals(a.width().toFloat(), b.height().toFloat(), 2f)
            assertEquals(a.height().toFloat(), b.width().toFloat(), 2f)
        } finally { first.recycle(); second.recycle() }
    }

    @Test fun unchangedBrandNameRetainsItsOriginalTypeface() {
        assertNull(TranslatedTextBlock.prepare(source("Google", "  Google  ", 100, 30, 25f), placement))
    }

    @Test fun writesActualNaturalTypePreview() {
        val bitmap = Bitmap.createBitmap(1200, 580, Bitmap.Config.ARGB_8888)
        try {
            val surface = Color.rgb(242, 241, 248)
            bitmap.eraseColor(surface)
            val canvas = Canvas(bitmap)
            val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(35, 55, 65); textSize = 23f }
            canvas.drawText("SOURCE", 26f, 40f, labelPaint)
            canvas.drawText("OLD: STRETCHED BOX", 423f, 40f, labelPaint)
            canvas.drawText("NEW: NATURAL TYPE", 820f, 40f, labelPaint)
            data class Sample(val original: String, val target: String, val width: Int, val height: Int,
                              val lineHeight: Float, val lineCount: Int, val y: Float)
            val samples = listOf(
                Sample("Home screen search\nsettings", "主屏幕搜索设置", 345, 78, 32f, 2, 85f),
                Sample("Web search preferences", "网络搜索偏好设置", 260, 24, 20f, 1, 215f),
                Sample("Manage your search history and more in the Google app", "在 Google 应用中管理您的搜索历史记录等", 340, 18, 13f, 1, 250f),
                Sample("Control search results", "控制搜索结果", 245, 24, 20f, 1, 325f),
                Sample("Manage what shows in search results from your apps,\npeople, and more", "管理搜索结果中显示的应用、人物等内容。", 340, 36, 13f, 2, 360f),
                Sample("Experiments", "实验", 145, 25, 21f, 1, 460f)
            )
            for (sample in samples) for (column in 0..2) {
                val checkpoint = canvas.save()
                canvas.translate(26f + column * 397f, sample.y)
                val outline = Paint().apply { color = Color.rgb(209, 214, 225); style = Paint.Style.STROKE; strokeWidth = .8f }
                canvas.drawRect(-1f, -1f, sample.width + 1f, sample.height + 1f, outline)
                if (column == 0) {
                    TranslationTextFitter.fit(sample.original, sample.width.toFloat(), sample.height.toFloat(), Color.BLACK).draw(canvas)
                } else {
                    val original = source(sample.original, sample.target, sample.width, sample.height, sample.lineHeight, sample.lineCount)
                        .copy(bounds = Rect(0, 0, sample.width, sample.height), background = surface,
                            geometry = TextGeometry(sample.width / 2f, sample.height / 2f, sample.width.toFloat(), sample.height.toFloat(), 0f))
                    if (column == 2) {
                        TranslatedTextBlock.prepare(original, placement)!!.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
                    } else {
                        // Reproduce the removed 0.3 policy only in this comparison artifact.
                        val old = TranslationTextFitter.fit(sample.target, sample.width.toFloat(), sample.height.toFloat(), Color.BLACK)
                        val image = Bitmap.createBitmap(sample.width + 80, sample.height + 80, Bitmap.Config.ARGB_8888)
                        try {
                            image.eraseColor(Color.WHITE)
                            val capture = Canvas(image)
                            capture.translate(20f, 20f)
                            old.draw(capture)
                            val ink = inkBounds(image)
                            canvas.scale(sample.width / ink.width().toFloat(), sample.height / ink.height().toFloat())
                            canvas.translate(20f - ink.left, 20f - ink.top)
                            old.draw(canvas)
                        } finally { image.recycle() }
                    }
                }
                canvas.restoreToCount(checkpoint)
            }
            val output = File("build/reports/natural-type-preview.png")
            output.parentFile?.mkdirs()
            output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { bitmap.recycle() }
    }

    private val placement = CapturePlacement(1f, 0f, 0f)

    private fun source(original: String, translated: String, width: Int, height: Int,
                       lineHeight: Float = height.toFloat(), lineCount: Int = 1) = ScreenText(
        original, Rect(20, 20, 20 + width, 20 + height), Color.BLACK, Color.WHITE,
        lineHeight, translated, lineCount = lineCount
    )

    private fun render(source: ScreenText, width: Int = 400, height: Int = 180): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        TranslatedTextBlock.prepare(source, placement)!!.draw(Canvas(bitmap), Paint(Paint.ANTI_ALIAS_FLAG))
        return bitmap
    }

    private fun assertComplete(block: TranslatedTextBlock, expected: String) {
        assertEquals(expected, block.layout.text.toString())
        assertEquals(expected.length, block.layout.getLineEnd(block.layout.lineCount - 1))
        for (line in 0 until block.layout.lineCount) assertEquals(0, block.layout.getEllipsisCount(line))
    }

    private fun assertContained(ink: Rect, box: Rect) {
        assertTrue("drawn text $ink must remain within $box", ink.left >= box.left && ink.right <= box.right &&
            ink.top >= box.top && ink.bottom <= box.bottom)
    }

    private fun inkBounds(bitmap: Bitmap): Rect {
        val result = Rect(bitmap.width, bitmap.height, -1, -1)
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val pixel = bitmap.getPixel(x, y)
            if (Color.red(pixel) < 180 && Color.green(pixel) < 180 && Color.blue(pixel) < 180) {
                result.left = minOf(result.left, x); result.top = minOf(result.top, y)
                result.right = maxOf(result.right, x + 1); result.bottom = maxOf(result.bottom, y + 1)
            }
        }
        assertFalse("native shaping must produce visible text", result.isEmpty)
        return result
    }
}
