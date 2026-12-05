package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import com.screentranslator.app.overlay.CapturePlacement
import com.screentranslator.app.overlay.TranslatedTextBlock
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VerifiedOutlinedSurfaceTest {
    @Test fun verifiedConnectedGlyphColumnCanBeCleanedWithoutTouchingAnOutsideLine() = withColumn { image, block ->
        val before = pixels(image)
        val conservative = requireNotNull(TextSurfaceAnalyzer.analyze(image, block.copy(verifiedMangaText = false)))
        assertTrue(conservative.layoutBounds.isEmpty)
        assertTrue(conservative.eraseSpans.isEmpty())
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
        assertFalse(surface.layoutBounds.isEmpty)
        val after = apply(before, image.width, surface)
        var cleared = 0
        for (y in block.bounds.top until block.bounds.bottom) for (x in block.bounds.left until block.bounds.right) {
            val at = y * image.width + x
            if (Color.red(before[at]) > 100) {
                assertTrue("Connected source glyph remains at $x,$y", Color.red(after[at]) < 40)
                cleared++
            }
        }
        assertTrue(cleared > 200)
        for (y in 20 until 165) for (x in 47 until 49)
            assertEquals("The long outside contour remains exact", before[y * image.width + x], after[y * image.width + x])
        assertLocalLayout(block, surface, after, image.width)
        assertArrayEquals(before, pixels(image))
    }

    @Test fun aVerifiedFlagDoesNotAuthorizeAComponentOwnedByAnotherTextBlock() = withColumn { image, block ->
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block, listOf(Rect(60, 70, 77, 95))))
        assertTrue(surface.layoutBounds.isEmpty)
        assertTrue(surface.eraseSpans.isEmpty())
    }

    @Test fun theSmallLocalCaptionExpansionStillReservesOtherTextBounds() = withColumn { image, block ->
        val other = Rect(83, 40, 89, 165)
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block, listOf(other)))
        val after = apply(pixels(image), image.width, surface)
        assertLocalLayout(block, surface, after, image.width)
        assertFalse("Even blank pixels belong to another detected paragraph", Rect.intersects(surface.layoutBounds, other))
    }

    @Test fun aVerifiedFlagDoesNotAuthorizeSolidSlabsOrColumnsCrossingTheBody() {
        val image = Bitmap.createBitmap(140, 190, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(12, 12, 12))
        try {
            val white = Paint().apply { color = Color.WHITE }
            Canvas(image).drawRect(58f, 45f, 78f, 145f, white)
            val block = ScreenText("本文", Rect(54, 40, 82, 150), Color.WHITE, Color.rgb(12, 12, 12), 20f,
                writingDirection = WritingDirection.VERTICAL, verifiedMangaText = true)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            assertTrue(surface.layoutBounds.isEmpty)
            assertTrue(surface.eraseSpans.isEmpty())
        } finally { image.recycle() }
        withColumn { column, block ->
            val shorter = block.copy(bounds = Rect(55, 45, 82, 112),
                geometry = TextGeometry.fromBounds(Rect(55, 45, 82, 112)))
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(column, shorter))
            assertTrue(surface.layoutBounds.isEmpty)
            assertTrue(surface.eraseSpans.isEmpty())
        }
    }

    @Test fun realVerifiedUpperColumnsClearAllOutlinedInkWhileUnverifiedIsUnchanged() = withFeedback { image ->
        val body = Rect(297, 65, 366, 143)
        val colors = FrameAnalysis.colors(image, body)
        val block = ScreenText("気まずっ あー 帰りたい", body, colors.first, colors.second, 20f,
            lineCount = 3, writingDirection = WritingDirection.VERTICAL, verifiedMangaText = true)
        val before = pixels(image)
        val unverified = requireNotNull(TextSurfaceAnalyzer.analyze(image, block.copy(verifiedMangaText = false)))
        assertTrue(unverified.layoutBounds.isEmpty)
        assertTrue(unverified.eraseSpans.isEmpty())
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
        assertFalse(surface.layoutBounds.isEmpty)
        val after = apply(before, image.width, surface)
        var sourceInk = 0
        for (y in body.top until body.bottom) for (x in body.left until body.right) {
            val at = y * image.width + x
            if (Color.red(before[at]) > 100) {
                sourceInk++
                assertTrue("Real outlined source remains at $x,$y", Color.red(after[at]) < 40)
            }
        }
        assertTrue("Actual upper phrase contains substantial white outline evidence", sourceInk > 1500)
        val maximumCleanup = Rect(body).apply { inset(-3, -3) }
        for (y in 0 until image.height) for (x in 0 until image.width) {
            if (!maximumCleanup.contains(x, y))
                assertEquals("Hair, face and non-text artwork remain unchanged at $x,$y", before[y * image.width + x], after[y * image.width + x])
        }
        assertLocalLayout(block, surface, after, image.width)
        assertArrayEquals(before, pixels(image))
    }

    @Test fun realLowerPhraseConnectedToTheCollarRemainsEntirelyProtectedEvenWhenVerified() = withFeedback { image ->
        val body = Rect(275, 457, 337, 551)
        val colors = FrameAnalysis.colors(image, body)
        val block = ScreenText("告白したの私じゃないのに", body, colors.first, colors.second, 20f,
            lineCount = 3, writingDirection = WritingDirection.VERTICAL, verifiedMangaText = true)
        val before = pixels(image)
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
        assertEquals("unsafe-contour", surface.cleanupMode)
        assertTrue(surface.layoutBounds.isEmpty)
        assertTrue("Do not partially clear this sentence while its right column joins the collar", surface.eraseSpans.isEmpty())
        assertArrayEquals(before, apply(before, image.width, surface))
        assertArrayEquals(before, pixels(image))
    }

    @Test fun actualAutomaticGlyphBoxIncludesItsPrintedOutlineAndDisplaysAtReadableSize() = withFeedback { image ->
        // Actual Proposal from the automatic source-image gate, not the larger manual crop.
        val body = Rect(298, 66, 360, 143)
        val colors = FrameAnalysis.colors(image, body)
        val block = ScreenText("気まずっ!あ~!帰りたい!", body, colors.first, colors.second, 15f,
            translated = "好尴尬！啊～！好想回去！", lineCount = 3, targetLanguageTag = "zh-Hans",
            writingDirection = WritingDirection.VERTICAL, verifiedMangaText = true)
        val before = pixels(image)
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
        assertFalse("A clipped outer outline must not turn this verified caption into an unsafe contour", surface.layoutBounds.isEmpty)
        val after = apply(before, image.width, surface)
        assertLocalLayout(block, surface, after, image.width)
        val captionRange = Rect(body).apply { inset(-6, -6) }
        for (y in 0 until image.height) for (x in 0 until image.width) {
            if (!captionRange.contains(x, y))
                assertEquals("The small outline tolerance must not erase nearby hair/artwork at $x,$y", before[y * image.width + x], after[y * image.width + x])
        }
        val decision = TranslatedTextBlock.prepareWithStatus(block.copy(surface = surface), CapturePlacement(1f, 0f, 0f, 402f))
        assertEquals("The real automatic geometry must yield readable output, not merely a nonempty surface", RenderingStatus.DISPLAYED, decision.status)
        assertNotNull(decision.prepared)
    }

    private fun withColumn(action: (Bitmap, ScreenText) -> Unit) {
        val image = Bitmap.createBitmap(140, 190, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(12, 12, 12))
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f }
        for (index in 0..3) {
            val top = 50f + index * 26f
            val left = if (index % 2 == 0) 60f else 63f
            val right = left + 14f
            canvas.drawRect(left, top, right, top + 20f, paint)
            canvas.drawLine(left, top + 9f, right, top + 9f, paint)
            if (index < 3) canvas.drawLine(right - 1f, top + 20f, if (index % 2 == 0) 64f else 61f, top + 26f, paint)
        }
        paint.style = Paint.Style.FILL
        canvas.drawRect(47f, 20f, 49f, 165f, paint)
        val block = ScreenText("文字列", Rect(55, 45, 82, 153), Color.WHITE, Color.rgb(12, 12, 12), 20f,
            writingDirection = WritingDirection.VERTICAL, verifiedMangaText = true)
        try { action(image, block) } finally { image.recycle() }
    }

    private fun withFeedback(action: (Bitmap) -> Unit) {
        val file = listOf(File("src/androidTest/assets/feedback-outline-1.png"), File("app/src/androidTest/assets/feedback-outline-1.png"))
            .firstOrNull(File::isFile) ?: error("Missing outlined feedback fixture")
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        try { action(image) } finally { image.recycle() }
    }
    private fun pixels(image: Bitmap) = IntArray(image.width * image.height).also {
        image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
    }
    private fun apply(before: IntArray, width: Int, surface: TextSurface) = before.copyOf().also { after ->
        surface.eraseSpans.forEach { span -> for (x in span.startX until span.endX) after[span.y * width + x] = span.color }
    }
    private fun assertLocalLayout(block: ScreenText, surface: TextSurface, after: IntArray, width: Int) {
        assertTrue("The caption should gain a small amount of measured background space", surface.layoutExpanded)
        assertEquals("verified-local-caption", surface.cleanupMode)
        val margin = ceil(block.lineHeight * .35f).toInt()
        assertTrue(Rect(block.bounds).apply { inset(-margin, -margin) }.contains(surface.layoutBounds))
        for (y in surface.layoutBounds.top until surface.layoutBounds.bottom) for (x in surface.layoutBounds.left until surface.layoutBounds.right) {
            val color = after[y * width + x]
            val difference = maxOf(abs(Color.red(color) - Color.red(block.background)),
                abs(Color.green(color) - Color.green(block.background)), abs(Color.blue(color) - Color.blue(block.background)))
            assertTrue("Caption layout crosses non-flat/protected artwork at $x,$y", difference <= 18)
        }
    }
}
