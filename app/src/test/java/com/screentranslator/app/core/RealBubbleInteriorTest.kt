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
import java.io.File
import kotlin.math.abs

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RealBubbleInteriorTest {
    @Test fun lightningConnectedBalloonSharesItsUnusedSpaceWithoutOverlappingItsOtherParagraph() {
        withFixture("fullcolor-benchmark/ja-pepper-e03-p05.jpg") { image ->
            val bodies = listOf(Rect(852, 295, 986, 346), Rect(828, 355, 1011, 376))
            val allocated = mutableListOf<Rect>()
            bodies.forEachIndexed { index, body ->
                val colors = FrameAnalysis.colors(image, body)
                val block = ScreenText("本文", body, colors.first, colors.second, if (index == 0) 23f else 21f)
                val reserved = bodies.filter { it != body } + allocated
                val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block, reserved))
                assertTrue("Lightning must not disqualify paragraph $index: ${surface.layoutBounds}", surface.layoutExpanded)
                assertTrue("The unused balloon area should enlarge paragraph $index", area(surface.layoutBounds) > area(body) * 1.25)
                assertTrue("Layout remains in the balloon, not its tail/highlight", Rect(780, 270, 1055, 425).contains(surface.layoutBounds))
                reserved.forEach { assertFalse("Paragraphs cannot overlap: $it", Rect.intersects(surface.layoutBounds, it)) }
                assertFlatAfterCleanup(image, block, surface)
                allocated += Rect(surface.layoutBounds)
            }
        }
    }

    @Test fun balloonConnectedToTheWhitePanelGutterStillHasALargeUsableInterior() {
        withFixture("fullcolor-benchmark/ja-pepper-e03-p05.jpg") { image ->
            val body = Rect(561, 832, 740, 914)
            val colors = FrameAnalysis.colors(image, body)
            val block = ScreenText("次は呪われたジャングルからの赤い果実", body, colors.first, colors.second, 24f)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            assertTrue("The page gutter is narrower than the actual balloon interior", surface.layoutExpanded)
            assertTrue(area(surface.layoutBounds) > area(body) * 1.3)
            assertTrue(Rect(520, 795, 790, 950).contains(surface.layoutBounds))
            assertFlatAfterCleanup(image, block, surface)
        }
    }

    @Test fun isolatedCompressionHalosAreCleanedBeforeTheOriginalCloudExpands() {
        withFixture("colored-manga.jpg") { image ->
            val body = Rect(165, 129, 231, 336)
            val colors = FrameAnalysis.colors(image, body)
            val block = ScreenText("さぐりさん聞いてくれよ", body, colors.first, colors.second, 25f,
                writingDirection = WritingDirection.VERTICAL)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            // The real JPEG previously retained 34 weak pixels separated from the
            // accepted glyph cores by short background gaps. They are cleaned before
            // asking the unchanged flatness threshold to certify a larger layout.
            assertTrue(surface.layoutExpanded)
            assertEquals("closed-flat-bubble", surface.cleanupMode)
            assertFalse(surface.layoutBounds.isEmpty)
            assertTrue(area(surface.layoutBounds) > area(body) * 1.25)
            assertTrue(Rect(100, 95, 280, 365).contains(surface.layoutBounds))
            assertTrue(surface.eraseSpans.isNotEmpty())
            val after = IntArray(image.width * image.height).also {
                image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
            }
            surface.eraseSpans.forEach { span -> for (x in span.startX until span.endX) after[span.y * image.width + x] = span.color }
            var weakResidue = 0
            for (y in body.top until body.bottom) for (x in body.left until body.right) {
                if (distance(after[y * image.width + x], block.background) in 19..64) weakResidue++
            }
            assertEquals("Isolated source shadows must actually be restored, not hidden by a relaxed flatness threshold", 0, weakResidue)
            assertFlatAfterCleanup(image, block, surface)
        }
    }

    @Test fun aWideOpenWhiteRegionDoesNotBecomeABalloonAfterErosion() {
        val image = Bitmap.createBitmap(400, 300, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(Color.rgb(60, 90, 110))
            val paint = Paint().apply { color = Color.WHITE }
            Canvas(image).apply {
                drawRect(80f, 60f, 320f, 240f, paint)
                // Wider than a glyph: this is a genuinely open region, not a fine tail.
                drawRect(130f, 0f, 270f, 90f, paint)
            }
            assertNull(BubbleInterior.find(image, Rect(175, 125, 225, 175), Color.WHITE, 24f, emptyList(), emptyList()))
        } finally { image.recycle() }
    }

    private fun assertFlatAfterCleanup(image: Bitmap, block: ScreenText, surface: TextSurface) {
        val before = IntArray(image.width * image.height).also {
            image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
        }
        val after = before.copyOf()
        surface.eraseSpans.forEach { span -> for (x in span.startX until span.endX) after[span.y * image.width + x] = span.color }
        val bounds = surface.layoutBounds
        for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
            assertTrue("Expanded text must not cover source ink or artwork at $x,$y in $bounds",
                distance(after[y * image.width + x], block.background) <= 18)
        }
    }

    private fun withFixture(name: String, test: (Bitmap) -> Unit) {
        val file = listOf(File("src/androidTest/assets/$name"), File("app/src/androidTest/assets/$name"))
            .firstOrNull(File::isFile) ?: error("Missing real color comic fixture: $name")
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        try {
            val before = IntArray(image.width * image.height).also {
                image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
            }
            test(image)
            val after = IntArray(before.size).also { image.getPixels(it, 0, image.width, 0, 0, image.width, image.height) }
            assertArrayEquals("Analysis does not mutate the source", before, after)
        } finally { image.recycle() }
    }
    private fun area(rect: Rect) = rect.width().toLong() * rect.height()
    private fun distance(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)),
        abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
}
