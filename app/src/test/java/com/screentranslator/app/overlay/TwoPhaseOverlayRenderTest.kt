package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.view.WindowManager
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextSurface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w400dp-h600dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TwoPhaseOverlayRenderTest {
    @Test fun aLaterBlocksAnnotationCleanupCannotEraseAnEarlierTranslation() {
        val firstBounds = Rect(40, 40, 220, 100)
        val first = source("First original", "甲乙", firstBounds, emptyList())
        val laterAnnotation = (firstBounds.top until firstBounds.bottom).map { y ->
            EraseSpan(y, firstBounds.left, firstBounds.right, Color.WHITE)
        }
        val secondBounds = Rect(40, 150, 220, 210)
        val second = source("Second original", "丙丁", secondBounds, laterAnnotation)
        val baseline = render(listOf(first))
        val forward = render(listOf(first, second))
        val reversed = render(listOf(second, first))
        try {
            assertTrue("The first translated text must actually exist", darkPixels(baseline, firstBounds) > 100)
            for (y in firstBounds.top until firstBounds.bottom) for (x in firstBounds.left until firstBounds.right) {
                assertEquals("A later erase span covered target ink at $x,$y", baseline.getPixel(x, y), forward.getPixel(x, y))
            }
            assertTrue("The second text must also be rendered", darkPixels(forward, secondBounds) > 100)
            assertTrue("Source cleanup order must not determine which translation survives", forward.sameAs(reversed))
        } finally { baseline.recycle(); forward.recycle(); reversed.recycle() }
    }

    @Test fun theSingleBlockConvenienceDrawStillMatchesTheExplicitTwoPhases() {
        val bounds = Rect(25, 30, 180, 95)
        val block = requireNotNull(TranslatedTextBlock.prepare(source("Source", "完整译文", bounds,
            listOf(EraseSpan(15, 190, 210, Color.WHITE))), CapturePlacement(1f, 0f, 0f)))
        val combined = Bitmap.createBitmap(240, 150, Bitmap.Config.ARGB_8888)
        val separate = Bitmap.createBitmap(240, 150, Bitmap.Config.ARGB_8888)
        try {
            combined.eraseColor(Color.rgb(180, 200, 210))
            separate.eraseColor(Color.rgb(180, 200, 210))
            block.draw(Canvas(combined), Paint())
            val canvas = Canvas(separate)
            block.drawBackground(canvas, Paint())
            block.drawInk(canvas)
            assertTrue(combined.sameAs(separate))
            assertEquals(Color.WHITE, separate.getPixel(200, 15))
            assertTrue(darkPixels(separate, bounds) > 100)
        } finally { combined.recycle(); separate.recycle() }
    }

    @Test fun customRegionClipsSourceCleanupAtItsBoundary() {
        val region = NormalizedCaptureRegion(.25f, .25f, .75f, .75f)
        val display = RuntimeEnvironment.getApplication().getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        val clip = region.bounds(display.width(), display.height())
        val bounds = Rect(clip.left + 16, clip.top + 10, clip.right - 16, clip.top + 66)
        val maskY = bounds.bottom + 10
        val block = source("Source", "甲乙", bounds, listOf(EraseSpan(maskY, clip.left - 5, clip.left + 5, Color.RED)))
        val full = render(listOf(block))
        val limited = render(listOf(block), region)
        try {
            assertEquals(Color.RED, full.getPixel(clip.left - 2, maskY))
            assertEquals(Color.WHITE, limited.getPixel(clip.left - 2, maskY))
            assertEquals(Color.RED, limited.getPixel(clip.left + 2, maskY))
            assertTrue(darkPixels(limited, bounds) > 100)
        } finally { full.recycle(); limited.recycle() }
    }

    @Test fun transparentBackgroundDiagnosticsSkipEveryCleanupPhaseButKeepGlyphs() {
        val bounds = Rect(25, 30, 180, 95)
        val block = requireNotNull(TranslatedTextBlock.prepare(source("Source", "甲乙", bounds,
            listOf(EraseSpan(15, 190, 210, Color.WHITE))), CapturePlacement(1f, 0f, 0f)))
            .copy(background = Color.TRANSPARENT)
        val image = Bitmap.createBitmap(240, 150, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(image)
            block.drawBackground(canvas, Paint())
            assertEquals(Color.TRANSPARENT, image.getPixel(200, 15))
            assertEquals(Color.TRANSPARENT, image.getPixel(30, 40))
            block.drawInk(canvas)
            var opaque = 0
            for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right)
                if (Color.alpha(image.getPixel(x, y)) > 32) opaque++
            assertTrue("Ink-only diagnostics must retain the visible target glyphs", opaque > 100)
            assertEquals(Color.TRANSPARENT, image.getPixel(200, 15))
        } finally { image.recycle() }
    }

    private fun source(text: String, translated: String, bounds: Rect, spans: List<EraseSpan>) =
        ScreenText(text, bounds, Color.BLACK, Color.WHITE, 24f, translated,
            targetLanguageTag = "zh-CN", surface = TextSurface(bounds, spans))

    private fun render(blocks: List<ScreenText>, region: NormalizedCaptureRegion? = null): Bitmap {
        val context = RuntimeEnvironment.getApplication()
        val display = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds
        assertTrue(display.width() >= 240 && display.height() >= 240)
        val layer = TranslationLayer(context)
        layer.layout(0, 0, display.width(), display.height())
        layer.show(blocks, display.width(), display.height(), region = region)
        assertEquals(blocks.size, layer.lastRenderingSummary.displayed)
        return Bitmap.createBitmap(display.width(), display.height(), Bitmap.Config.ARGB_8888).also {
            it.eraseColor(Color.WHITE)
            layer.draw(Canvas(it))
        }
    }

    private fun darkPixels(image: Bitmap, bounds: Rect): Int {
        var count = 0
        for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
            val color = image.getPixel(x, y)
            if (Color.red(color) < 100 && Color.green(color) < 100 && Color.blue(color) < 100) count++
        }
        return count
    }
}
