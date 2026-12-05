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
import kotlin.math.ceil
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TextSurfaceAnalyzerTest {
    @Test fun anInseparableContourCannotFallBackToPaintingARectangleOverTheArtwork() {
        val image = Bitmap.createBitmap(120, 180, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        val paint = Paint().apply { color = Color.BLACK }
        val canvas = Canvas(image)
        canvas.drawRect(39f, 10f, 42f, 165f, paint)
        canvas.drawRect(40f, 60f, 66f, 80f, paint)
        try {
            val block = ScreenText("文字", Rect(38, 55, 72, 88), Color.BLACK, Color.WHITE, 22f)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            if (surface.layoutBounds.isEmpty) assertTrue(surface.eraseSpans.isEmpty())
            else assertTrue("Any usable area must stay to the right of the protected contour", surface.layoutBounds.left > 42)
            val before = pixels(image)
            val after = before.copyOf()
            surface.eraseSpans.forEach { span -> for (x in span.startX until span.endX) after[span.y * image.width + x] = span.color }
            for (y in 10 until 165) for (x in 39 until 42) assertEquals(before[y * image.width + x], after[y * image.width + x])
        } finally { image.recycle() }
    }

    @Test fun generatedShapesPreserveTheirContoursWhileRemovingBodyAndRubyAtDifferentScales() {
        for (shape in TextSurfaceFixtures.Shape.entries) {
            for ((scale, offset) in listOf(1f to 0, .75f to 17, 1.5f to 29)) {
                val fixture = TextSurfaceFixtures.create(shape, scale, offset, offset + 7)
                try {
                    val label = "$shape scale=$scale offset=$offset"
                    val before = pixels(fixture.image)
                    val surface = requireNotNull(TextSurfaceAnalyzer.analyze(fixture.image, fixture.block)) { "$label rejected" }
                    val after = apply(before, fixture.image.width, fixture.image.height, surface)
                    assertCleared(label + " body", after, fixture.mainInk, fixture.background)
                    assertCleared(label + " ruby", after, fixture.annotationInk, fixture.background)
                    assertProtected(label, before, after, fixture.protectedInk)
                    forEachPixel(surface.layoutBounds, fixture.image.width) { index ->
                        assertTrue("$label layout crossed the bubble/illustration boundary at $index", fixture.bubbleInterior[index])
                    }
                    assertArrayEquals("Analysis must not mutate the input frame", before, pixels(fixture.image))
                } finally { fixture.close() }
            }
        }
    }

    @Test fun invertedCaptionUsesItsOwnDarkBackgroundAndKeepsWhiteOutline() {
        val fixture = TextSurfaceFixtures.create(TextSurfaceFixtures.Shape.SLANTED)
        val inverted = fixture.image.copy(Bitmap.Config.ARGB_8888, true)
        fun invert(color: Int) = Color.rgb(255 - Color.red(color), 255 - Color.green(color), 255 - Color.blue(color))
        try {
            val before = pixels(inverted).map(::invert).toIntArray()
            inverted.setPixels(before, 0, inverted.width, 0, 0, inverted.width, inverted.height)
            val background = invert(fixture.background)
            val block = fixture.block.copy(foreground = invert(fixture.block.foreground), background = background)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(inverted, block))
            val after = apply(before, inverted.width, inverted.height, surface)
            assertCleared("inverted body", after, fixture.mainInk, background)
            assertCleared("inverted ruby", after, fixture.annotationInk, background)
            assertProtected("inverted outline", before, after, fixture.protectedInk)
        } finally { inverted.recycle(); fixture.close() }
    }

    @Test fun realMangaRemovesTheRubyAndPreservesTheSlantedBorderAfterScaleAndTranslation() {
        val file = listOf(File("src/androidTest/assets/japanese-manga.png"), File("app/src/androidTest/assets/japanese-manga.png"))
            .firstOrNull(File::isFile) ?: error("Manga fixture missing")
        val source = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        try {
            val failures = mutableListOf<String>()
            for ((scale, offset) in listOf(1f to 0, 1.5f to 23, 2f to 37)) {
                val image = Bitmap.createBitmap(ceil(source.width * scale).toInt() + offset,
                    ceil(source.height * scale).toInt() + offset, Bitmap.Config.ARGB_8888)
                try {
                    image.eraseColor(Color.WHITE)
                    Canvas(image).drawBitmap(source, null, Rect(offset, offset, image.width, image.height), Paint(Paint.FILTER_BITMAP_FLAG))
                    fun box(left: Int, top: Int, right: Int, bottom: Int) = Rect(
                        offset + (left * scale).roundToInt(), offset + (top * scale).roundToInt(),
                        offset + (right * scale).roundToInt(), offset + (bottom * scale).roundToInt())
                    val body = box(329, 194, 379, 339)
                    val block = ScreenText("余はライオンを捨てた!", body, Color.BLACK, Color.WHITE, 25.5f * scale, lineCount = 6)
                    val before = pixels(image)
                    val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block)) { "Manga scale=$scale rejected" }
                    val after = apply(before, image.width, image.height, surface)
                    val border = contour(before, image.width, box(315, 179, 389, 355), box(323, 179, 337, 184), ceil(scale).toInt())
                    fun inkWithin(rect: Rect): BooleanArray = BooleanArray(before.size).also { mask ->
                        // A scaled rectangle can include antialiased contour pixels. These
                        // belong to the independently labeled border, never to source text.
                        forEachPixel(rect, image.width) { i -> mask[i] = Color.red(before[i]) < 180 && !border[i] }
                    }
                    // These are fixture ground-truth labels only. Production must discover
                    // the small annotation and long contour from its transformed pixels.
                    assertCleared("manga ruby scale=$scale", after, inkWithin(box(381, 200, 387, 209)), Color.WHITE)
                    assertCleared("manga right column scale=$scale", after, inkWithin(box(358, 195, 379, 339)), Color.WHITE)
                    assertCleared("manga left column scale=$scale", after, inkWithin(box(332, 195, 353, 275)), Color.WHITE)
                    assertProtected("manga slanted border scale=$scale", before, after, border)
                    forEachPixel(surface.layoutBounds, image.width) { i ->
                        assertTrue("Manga layout crosses an uncleared contour at scale=$scale index=$i", distance(after[i], Color.WHITE) <= 18)
                    }
                } catch (failure: AssertionError) { failures += failure.message.orEmpty() }
                finally { image.recycle() }
            }
            assertTrue(failures.joinToString("\n"), failures.isEmpty())
        } finally { source.recycle() }
    }

    @Test fun unsupportedOrOversizedFramesAreRejectedWithoutMutatingTheirPixels() {
        val bitmap = Bitmap.createBitmap(1000, 1000, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.WHITE)
        try {
            val block = ScreenText("Text", Rect(0, 0, 1000, 1000), Color.BLACK, Color.WHITE, 24f)
            assertNull(TextSurfaceAnalyzer.analyze(bitmap, block))
            assertNull(TextSurfaceAnalyzer.analyze(bitmap, block.copy(bounds = Rect(10, 10, 90, 50),
                geometry = TextGeometry(50f, 30f, 80f, 40f, 30f))))
            assertNull(TextSurfaceAnalyzer.analyze(bitmap, block.copy(bounds = Rect(10, 10, 90, 50),
                foreground = Color.rgb(240, 240, 240))))
            assertEquals(Color.WHITE, bitmap.getPixel(0, 0))
        } finally { bitmap.recycle() }
    }

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    private fun apply(before: IntArray, width: Int, height: Int, surface: TextSurface): IntArray {
        assertFalse(surface.layoutBounds.isEmpty)
        assertTrue(Rect(0, 0, width, height).contains(surface.layoutBounds))
        assertTrue(surface.eraseSpans.isNotEmpty())
        return before.copyOf().also { after -> surface.eraseSpans.forEach { span ->
            assertTrue(span.y in 0 until height && span.startX >= 0 && span.endX <= width && span.startX < span.endX)
            for (x in span.startX until span.endX) after[span.y * width + x] = span.color
        } }
    }

    private fun assertCleared(label: String, pixels: IntArray, expectedInk: BooleanArray, background: Int) {
        assertTrue("$label ground truth must contain ink", expectedInk.count { it } > 4)
        val missed = pixels.indices.count { expectedInk[it] && distance(pixels[it], background) > 18 }
        val samples = pixels.indices.filter { expectedInk[it] && distance(pixels[it], background) > 18 }
            .take(8).joinToString { "$it:${Color.red(pixels[it])}/${Color.green(pixels[it])}/${Color.blue(pixels[it])}" }
        assertEquals("$label left $missed source ink pixels [$samples]", 0, missed)
    }

    private fun assertProtected(label: String, before: IntArray, after: IntArray, mask: BooleanArray) {
        assertTrue(mask.count { it } > 10)
        val changed = before.indices.count { mask[it] && before[it] != after[it] }
        val samples = before.indices.filter { mask[it] && before[it] != after[it] }.take(8)
            .joinToString { "$it:${Color.red(before[it])}->${Color.red(after[it])}" }
        assertEquals("$label changed $changed protected pixels [$samples]", 0, changed)
    }

    private inline fun forEachPixel(rect: Rect, width: Int, action: (Int) -> Unit) {
        for (y in rect.top until rect.bottom) for (x in rect.left until rect.right) action(y * width + x)
    }

    private fun distance(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)),
        abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))

    /** Fixture-only connected contour labeling; no text coordinates are used by the analyzer. */
    private fun contour(pixels: IntArray, width: Int, roi: Rect, seedArea: Rect, fringe: Int): BooleanArray {
        var seed = -1
        forEachPixel(seedArea, width) { if (seed < 0 && Color.red(pixels[it]) < 150) seed = it }
        check(seed >= 0)
        val mask = BooleanArray(pixels.size)
        val queue = ArrayDeque<Int>()
        queue.add(seed); mask[seed] = true
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val x = current % width; val y = current / width
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx; val ny = y + dy
                if (!roi.contains(nx, ny)) continue
                val next = ny * width + nx
                if (!mask[next] && Color.red(pixels[next]) < 150) { mask[next] = true; queue.add(next) }
            }
        }
        val withFringe = mask.copyOf()
        for (index in mask.indices) if (mask[index]) {
            val x = index % width; val y = index / width
            for (dy in -fringe..fringe) for (dx in -fringe..fringe) {
                val nx = x + dx; val ny = y + dy
                if (roi.contains(nx, ny) && Color.red(pixels[ny * width + nx]) < 245) withFringe[ny * width + nx] = true
            }
        }
        return withFringe
    }
}
