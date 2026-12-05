package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BubbleSurfaceExpansionTest {
    @Test fun clippedHorizontalLettersAndMissedRowAreRestoredOnlyInsideAClosedBubble() {
        val image = Bitmap.createBitmap(280, 200, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.BLACK }
        val body = Rect(88, 62, 165, 83)
        val block = ScreenText("recognized", body, Color.BLACK, Color.WHITE, 20f)
        val overhang = Rect(178, 66, 185, 80)
        val missedRow = listOf(Rect(110, 91, 119, 105), Rect(123, 93, 131, 105), Rect(135, 91, 145, 105))
        val artwork = Rect(150, 96, 158, 136)
        val bubble = Rect(34, 27, 239, 149)
        fun drawTextAndArtwork() {
            paint.color = Color.BLACK
            canvas.drawRect(94f, 66f, 153f, 78f, paint)
            (missedRow + overhang + artwork).forEach { canvas.drawRect(it, paint) }
            paint.color = Color.rgb(242, 242, 242)
            canvas.drawRect(185f, 66f, 186f, 80f, paint)
        }
        try {
            image.eraseColor(Color.WHITE)
            drawTextAndArtwork()
            val open = apply(image, requireNotNull(TextSurfaceAnalyzer.analyze(image, block)))
            assertEquals(Color.BLACK, open[overhang.centerY() * image.width + overhang.centerX()])

            image.eraseColor(Color.GRAY)
            paint.color = Color.WHITE
            canvas.drawRect(bubble, paint)
            drawTextAndArtwork()
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            val after = apply(image, surface)
            for (ink in missedRow + overhang) for (y in ink.top until ink.bottom) for (x in ink.left until ink.right) {
                assertEquals("Missed source ink at $x,$y", Color.WHITE, after[y * image.width + x])
            }
            assertEquals(Color.GRAY, after[(bubble.top - 1) * image.width + bubble.centerX()])
            assertEquals(Color.WHITE, after[overhang.centerY() * image.width + overhang.right])
            for (y in artwork.top until artwork.bottom) for (x in artwork.left until artwork.right) {
                assertEquals("Artwork at $x,$y", Color.BLACK, after[y * image.width + x])
            }

            val neighbour = Rect(108, 90, 146, 106)
            val reserved = apply(image, requireNotNull(TextSurfaceAnalyzer.analyze(image, block, listOf(neighbour))))
            for (ink in missedRow) assertEquals(Color.BLACK, reserved[ink.centerY() * image.width + ink.centerX()])
        } finally { image.recycle() }
    }

    @Test fun smallOcrEnvelopeCanUseTheLargerClosedLightBubbleWithoutPaintingItsBorder() {
        withBubble(Color.WHITE, Color.BLACK) { image, block, bubble ->
            val before = pixels(image)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            assertTrue("Closed, flat bubble should contribute its unused space", surface.layoutExpanded)
            assertEquals("closed-flat-bubble", surface.cleanupMode)
            assertTrue(area(surface.layoutBounds) > area(block.bounds) * 3)
            assertTrue(bubble.contains(surface.layoutBounds))
            val after = apply(image, surface)
            for (y in 0 until image.height) for (x in 0 until image.width) {
                val at = y * image.width + x
                if (!block.bounds.contains(x, y) && distance(before[at], Color.BLACK) < 20)
                    assertEquals("Expansion must not imply erasing the balloon contour", before[at], after[at])
            }
            assertArrayEquals(before, pixels(image))
        }
    }

    @Test fun darkBubbleWithLightInkHasTheSameSpaceExpansionContract() {
        withBubble(Color.rgb(18, 22, 28), Color.WHITE) { image, block, bubble ->
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            assertTrue(surface.layoutExpanded)
            assertTrue(bubble.contains(surface.layoutBounds))
            assertTrue(area(surface.layoutBounds) > area(block.bounds) * 3)
            val after = apply(image, surface)
            for (span in surface.eraseSpans) for (x in span.startX until span.endX)
                assertTrue(distance(after[span.y * image.width + x], block.background) <= 2)
        }
    }

    @Test fun tintedBubbleRetainsItsMeasuredBackgroundWhenErasingAndExpanding() {
        withBubble(Color.rgb(250, 240, 214), Color.rgb(18, 47, 72)) { image, block, bubble ->
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            assertTrue(surface.layoutExpanded)
            assertTrue(bubble.contains(surface.layoutBounds))
            assertTrue(surface.eraseSpans.all { distance(it.color, block.background) <= 2 })
        }
    }

    @Test fun anotherOcrBlockReservesItsWholeAreaForBothErasingAndLayout() {
        withBubble(Color.WHITE, Color.BLACK) { image, block, _ ->
            val other = Rect(192, 75, 240, 162)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 24f }
            Canvas(image).apply { drawText("他", 200f, 105f, paint); drawText("句", 200f, 137f, paint) }
            val before = pixels(image)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block, listOf(other)))
            assertFalse("The expanded paragraph must not occupy another OCR block", Rect.intersects(surface.layoutBounds, other))
            assertTrue(area(surface.layoutBounds) > area(block.bounds))
            val after = apply(image, surface)
            for (y in other.top until other.bottom) for (x in other.left until other.right)
                assertEquals(before[y * image.width + x], after[y * image.width + x])
        }
    }

    @Test fun aNeighbourAnnotationInsideTheLocalSearchIsNotSilentlyErased() {
        val image = Bitmap.createBitmap(140, 150, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.BLACK }
        canvas.drawRect(51f, 45f, 59f, 65f, paint)
        canvas.drawRect(51f, 75f, 59f, 95f, paint)
        val annotation = Rect(66, 47, 71, 55)
        canvas.drawRect(annotation, paint)
        val block = ScreenText("文字", Rect(48, 40, 63, 100), Color.BLACK, Color.WHITE, 24f)
        try {
            val before = pixels(image)
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block, listOf(annotation)))
            val after = apply(image, surface)
            for (y in annotation.top until annotation.bottom) for (x in annotation.left until annotation.right)
                assertEquals("An independently detected annotation belongs to its own text block", before[y * image.width + x], after[y * image.width + x])
        } finally { image.recycle() }
    }

    @Test fun openWhiteCanvasAndLetterHolesAreNotMistakenForClosedBalloons() {
        val image = Bitmap.createBitmap(260, 220, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; textSize = 24f }
        Canvas(image).drawText("本文", 105f, 115f, paint)
        val body = Rect(100, 88, 158, 122)
        try {
            val result = TextSurfaceAnalyzer.analyze(image, ScreenText("本文", body, Color.BLACK, Color.WHITE, 24f))
            assertFalse(result?.layoutExpanded == true)
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 3f
            Canvas(image).drawOval(RectF(98f, 86f, 162f, 126f), paint)
            assertNull("A glyph-sized enclosed region is not enough balloon evidence",
                BubbleInterior.find(image, body, Color.WHITE, 24f, emptyList(), emptyList()))
        } finally { image.recycle() }
    }

    @Test fun faintConnectedInkHaloBeyondTwoPixelsIsRestoredWithoutAWholeRectangle() {
        val image = Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.BLACK }
        canvas.drawRect(82f, 65f, 88f, 84f, paint)
        paint.color = Color.rgb(241, 241, 241)
        canvas.drawRect(88f, 65f, 92f, 84f, paint)
        val block = ScreenText("字", Rect(78, 60, 94, 90), Color.BLACK, Color.WHITE, 24f)
        try {
            val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
            val after = apply(image, surface)
            assertEquals("The old fixed dilation stopped before this visible gray shadow", Color.WHITE, after[73 * image.width + 91])
            assertEquals(Color.WHITE, after[73 * image.width + 105])
            assertTrue(surface.eraseSpans.none { it.startX <= 105 && it.endX > 105 })
        } finally { image.recycle() }
    }

    @Test fun textureDoesNotBecomeAFalselyCertifiedFlatBubble() {
        withBubble(Color.WHITE, Color.BLACK) { image, block, _ ->
            val paint = Paint().apply { color = Color.rgb(188, 198, 210) }
            val canvas = Canvas(image)
            for (y in 40..210 step 8) canvas.drawRect(52f, y.toFloat(), 268f, y + 3f, paint)
            val surface = TextSurfaceAnalyzer.analyze(image, block)
            assertFalse(surface?.layoutExpanded == true)
        }
    }

    private fun withBubble(background: Int, foreground: Int, test: (Bitmap, ScreenText, Rect) -> Unit) {
        val image = Bitmap.createBitmap(320, 270, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(130, 155, 170))
        val bubble = Rect(48, 30, 272, 236)
        val canvas = Canvas(image)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = background }
        canvas.drawRoundRect(RectF(bubble), 20f, 20f, paint)
        paint.color = foreground; paint.style = Paint.Style.STROKE; paint.strokeWidth = 3f
        canvas.drawRoundRect(RectF(bubble), 20f, 20f, paint)
        paint.style = Paint.Style.FILL; paint.textSize = 24f
        canvas.drawText("山", 132f, 110f, paint); canvas.drawText("川", 132f, 139f, paint)
        val block = ScreenText("山川", Rect(129, 84, 160, 143), foreground, background, 24f)
        try { test(image, block, bubble) } finally { image.recycle() }
    }

    private fun pixels(image: Bitmap) = IntArray(image.width * image.height).also {
        image.getPixels(it, 0, image.width, 0, 0, image.width, image.height)
    }
    private fun apply(image: Bitmap, surface: TextSurface): IntArray = pixels(image).also { after ->
        surface.eraseSpans.forEach { span -> for (x in span.startX until span.endX) after[span.y * image.width + x] = span.color }
    }
    private fun area(rect: Rect) = rect.width().toLong() * rect.height()
    private fun distance(a: Int, b: Int) = maxOf(kotlin.math.abs(Color.red(a) - Color.red(b)),
        kotlin.math.abs(Color.green(a) - Color.green(b)), kotlin.math.abs(Color.blue(a) - Color.blue(b)))
}
