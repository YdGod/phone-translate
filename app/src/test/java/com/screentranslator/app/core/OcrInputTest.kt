package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OcrInputTest {
    @Test fun smallImageRecognitionMapsBackToOriginalPixelsAndOnlyRecyclesOwnedBitmap() {
        val source = Bitmap.createBitmap(407, 707, Bitmap.Config.ARGB_8888)
        val input = OcrInput.prepare(source)
        assertEquals(814, input.bitmap.width)
        assertEquals(1414, input.bitmap.height)
        assertEquals(Rect(20, 30, 61, 71), input.bounds(Rect(41, 61, 121, 141)))
        val geometry = input.geometry(arrayOf(Point(160, 40), Point(160, 240), Point(120, 240), Point(120, 40)),
            Rect(120, 40, 160, 240))
        assertEquals(90f, geometry.rotationDegrees, .01f)
        assertEquals(100f, geometry.width, .01f)
        assertEquals(20f, geometry.height, .01f)
        input.close()
        assertTrue(input.bitmap.isRecycled)
        assertFalse(source.isRecycled)
        source.recycle()
    }

    @Test fun fullResolutionPhoneImageDoesNotAllocateOrRecycleAnotherScreenshot() {
        val source = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        val input = OcrInput.prepare(source)
        assertSame(source, input.bitmap)
        assertEquals(Rect(40, 80, 900, 200), input.bounds(Rect(40, 80, 900, 200)))
        input.close()
        assertFalse(source.isRecycled)
        source.recycle()
    }

    @Test fun tallNarrowImageHasABoundedSizeAndCorrectBottomRightCoordinates() {
        val source = Bitmap.createBitmap(500, 1801, Bitmap.Config.ARGB_8888)
        val input = OcrInput.prepare(source)
        assertEquals(2048, input.bitmap.height)
        assertEquals(Rect(0, 0, 500, 1801), input.bounds(Rect(0, 0, input.bitmap.width, input.bitmap.height)))
        input.close()
        source.recycle()
    }

    @Test fun aNarrowCropOfAHighResolutionFrameKeepsItsPixels() {
        val crop = Bitmap.createBitmap(500, 600, Bitmap.Config.ARGB_8888)
        try {
            OcrInput.prepare(crop, 1080, 2048).use { input -> assertSame(crop, input.bitmap) }
            assertFalse(crop.isRecycled)
        } finally { crop.recycle() }
    }
}
