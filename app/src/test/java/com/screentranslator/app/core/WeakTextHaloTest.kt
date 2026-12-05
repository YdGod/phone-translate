package com.screentranslator.app.core

import android.graphics.Bitmap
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WeakTextHaloTest {
    @Test fun isolatedWeakRingingAcrossTwoFlatPixelsIsClearedOnlyNearAcceptedInk() {
        withImage { image, block ->
            val gray = Color.rgb(232, 232, 232)
            image.setPixel(78, 75, gray) // 76 and 77 are a two-pixel flat gap.
            image.setPixel(80, 75, gray)
            image.setPixel(84, 75, gray) // Beyond the six-pixel distance limit.
            val after = cleaned(image, block)
            assertEquals(Color.WHITE, after[75 * image.width + 78])
            assertEquals(Color.WHITE, after[75 * image.width + 80])
            assertEquals(gray, after[75 * image.width + 84])
            assertEquals(Color.WHITE, after[75 * image.width + 77])
        }
    }

    @Test fun anotherTextBlockOwnsItsWeakPixelsEvenInsideTheHaloDistance() {
        withImage { image, block ->
            val gray = Color.rgb(232, 232, 232)
            image.setPixel(78, 75, gray)
            val after = cleaned(image, block, listOf(Rect(78, 70, 82, 82)))
            assertEquals(gray, after[75 * image.width + 78])
        }
    }

    @Test fun protectedContourAndItsWeakEdgeStayExact() {
        withImage { image, block ->
            val paint = Paint().apply { color = Color.BLACK }
            Canvas(image).drawRect(81f, 20f, 82f, 140f, paint)
            val gray = Color.rgb(232, 232, 232)
            image.setPixel(79, 75, gray)
            val after = cleaned(image, block)
            assertEquals(gray, after[75 * image.width + 79])
            for (y in 20 until 140) assertEquals(Color.BLACK, after[y * image.width + 81])
        }
    }

    @Test fun aTexturedBodyDoesNotEnableGapBridging() {
        withImage { image, block ->
            val gray = Color.rgb(232, 232, 232)
            val paint = Paint().apply { color = gray }
            Canvas(image).apply {
                drawRect(60f, 50f, 100f, 60f, paint)
                drawRect(60f, 100f, 100f, 110f, paint)
            }
            image.setPixel(78, 75, gray)
            val after = cleaned(image, block)
            assertEquals("A substantial nonuniform background is not a flat balloon", gray, after[75 * image.width + 78])
            assertEquals(gray, after[55 * image.width + 65])
        }
    }

    private fun withImage(test: (Bitmap, ScreenText) -> Unit) {
        val image = Bitmap.createBitmap(180, 160, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.WHITE)
        val paint = Paint().apply { color = Color.BLACK }
        Canvas(image).drawRect(70f, 65f, 76f, 90f, paint)
        val block = ScreenText("字", Rect(60, 50, 100, 110), Color.BLACK, Color.WHITE, 24f)
        try { test(image, block) } finally { image.recycle() }
    }

    private fun cleaned(image: Bitmap, block: ScreenText, neighbours: List<Rect> = emptyList()): IntArray {
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block, neighbours))
        assertFalse(surface.layoutBounds.isEmpty)
        return IntArray(image.width * image.height).also { after ->
            image.getPixels(after, 0, image.width, 0, 0, image.width, image.height)
            surface.eraseSpans.forEach { span -> for (x in span.startX until span.endX) after[span.y * image.width + x] = span.color }
        }
    }
}
