package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class NormalizedCaptureRegionTest {
    @Test fun storedSelectionMapsToCaptureSizesAndKeepsPresets() {
        val region = NormalizedCaptureRegion(.25f, .5f, .75f, .875f)
        val mode = region.encode()
        assertEquals(region, NormalizedCaptureRegion.decode(mode))
        assertEquals(Rect(100, 400, 300, 700), FrameAnalysis.region(400, 800, mode))
        assertEquals(Rect(200, 200, 600, 350), FrameAnalysis.region(800, 400, mode))
        assertEquals(Rect(0, 160, 400, 640), FrameAnalysis.region(400, 800, "center"))
        assertEquals(Rect(0, 400, 400, 776), FrameAnalysis.region(400, 800, "bottom"))
        assertEquals(Rect(0, 0, 400, 800), FrameAnalysis.region(400, 800, "full"))
        assertEquals(Rect(0, 0, 1, 1), region.bounds(1, 1))
    }

    @Test fun malformedSelectionsFallBackToWholeFrame() {
        for (mode in listOf("custom:", "custom:0,0,1,1,1", "custom:NaN,0,1,1", "custom:0,0,Infinity,1",
            "custom:0,0,0,1", "custom:0,0,1,2", "custom:1,1,0,0")) {
            assertNull(NormalizedCaptureRegion.decode(mode))
            assertEquals(Rect(0, 0, 400, 800), FrameAnalysis.region(400, 800, mode))
        }
    }

    @Test fun automaticSamplingIgnoresChangesOutsideSelection() {
        val bitmap = Bitmap.createBitmap(80, 120, Bitmap.Config.ARGB_8888)
        val region = NormalizedCaptureRegion(.25f, .5f, .75f, .75f)
        val bounds = region.bounds(bitmap.width, bitmap.height)
        val mode = region.encode()
        try {
            bitmap.eraseColor(Color.BLACK)
            val initial = FrameAnalysis.sample(bitmap, mode)
            val initialFull = FrameAnalysis.sample(bitmap, "full")
            bitmap.eraseColor(Color.WHITE)
            for (y in bounds.top until bounds.bottom) for (x in bounds.left until bounds.right) {
                bitmap.setPixel(x, y, Color.BLACK)
            }
            assertArrayEquals(initial, FrameAnalysis.sample(bitmap, mode))
            assertFalse(initialFull.contentEquals(FrameAnalysis.sample(bitmap, "full")))
            bitmap.eraseColor(Color.WHITE)
            assertFalse(initial.contentEquals(FrameAnalysis.sample(bitmap, mode)))
        } finally { bitmap.recycle() }
    }

    @Test fun restoringScreenCoordinatesOffsetsEveryDrawingFootprint() {
        val bounds = Rect(3, 12, 73, 44)
        val geometry = TextGeometry(36f, 24f, 68f, 30f, 8f)
        val surface = TextSurface(Rect(2, 10, 75, 46), listOf(EraseSpan(11, 7, 49, Color.WHITE)), layoutExpanded = true)
        val local = ScreenText("text", bounds, Color.BLACK, Color.WHITE, 26f, geometry = geometry, surface = surface)
        val restored = local.offsetFromCrop(50, 230)

        assertEquals(Rect(53, 242, 123, 274), restored.bounds)
        assertEquals(TextGeometry(86f, 254f, 68f, 30f, 8f), restored.geometry)
        assertEquals(TextSurface(Rect(52, 240, 125, 276), listOf(EraseSpan(241, 57, 99, Color.WHITE)),
            layoutExpanded = true), restored.surface)
        assertEquals(Rect(3, 12, 73, 44), local.bounds)
        assertEquals(Rect(2, 10, 75, 46), local.surface?.layoutBounds)
    }
}
