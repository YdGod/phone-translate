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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DarkVerticalTextStripTest {
    @Test fun darkNormalizationIsOptInAndKeepsTheOldLightOnlyContract() {
        val image = Bitmap.createBitmap(40, 180, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLACK)
        val canvas = Canvas(image)
        val white = Paint().apply { color = Color.WHITE }
        for (top in listOf(10, 60, 110)) canvas.drawRect(10f, top.toFloat(), 30f, top + 20f, white)
        try {
            assertNull(VerticalTextStrip.create(image, Rect(0, 0, 40, 180)))
            val strip = requireNotNull(VerticalTextStrip.create(image, Rect(0, 0, 40, 180), allowDarkBackground = true))
            try {
                assertEquals(3, strip.glyphCount)
                assertEquals(20f, strip.glyphHeight, 1f)
                assertEquals(1, strip.columnBounds.size)
                assertEquals(Color.WHITE, strip.bitmap.getPixel(0, 0))
                assertTrue(blackPixels(strip.bitmap) > 100)
            } finally { strip.bitmap.recycle() }
            assertFalse(image.isRecycled)
        } finally { image.recycle() }
    }

    @Test fun outlinedCellsAreSeparatedBeforeClosingAndKeepWhiteIntercellGaps() {
        val image = Bitmap.createBitmap(32, 125, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLACK)
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f }
        for (top in listOf(7, 35, 63, 91)) canvas.drawRect(7f, top.toFloat(), 25f, top + 20f, paint)
        try {
            val strip = requireNotNull(VerticalTextStrip.create(image, Rect(0, 0, 32, 125), allowDarkBackground = true))
            try {
                assertEquals(4, strip.glyphCount)
                assertEquals(Color.WHITE, strip.bitmap.getPixel(0, 0))
                // Each letter remains a separate horizontal ink island after closing.
                assertEquals(4, occupiedColumnRuns(strip.bitmap))
                assertTrue(strip.sourceBounds.top < 12 && strip.sourceBounds.bottom > 105)
            } finally { strip.bitmap.recycle() }
        } finally { image.recycle() }
    }

    @Test fun realOutlinedColumnReflowsIntoVisibleUprightGlyphCells() = withFeedback { image ->
        val area = Rect(297, 65, 317, 143)
        assertNull(VerticalTextStrip.create(image, area))
        val strip = requireNotNull(VerticalTextStrip.create(image, area, allowDarkBackground = true))
        try {
            assertTrue("The four letters and punctuation must not become one blob", strip.glyphCount in 4..6)
            assertTrue(strip.glyphHeight in 10f..24f)
            assertTrue(strip.bitmap.width > strip.bitmap.height * 2)
            assertTrue(blackPixels(strip.bitmap) > 200)
            assertEquals(1, strip.columnBounds.size)
        } finally { strip.bitmap.recycle() }
    }

    @Test fun realNeighbourColumnsAreDiscoveredInReadingOrderWithoutTheFace() = withFeedback { image ->
        val strip = requireNotNull(VerticalTextStrip.createColumns(image,
            listOf(Rect(297, 65, 317, 143)), allowDarkBackground = true))
        try {
            assertTrue("At least the neighboring printed columns should be recovered", strip.columnBounds.size in 2..4)
            assertTrue(strip.columnBounds.zipWithNext().all { (right, left) -> right.centerX() > left.centerX() })
            assertTrue("Do not reflow the large white face on the left", strip.sourceBounds.left >= 290)
            assertTrue("The rightmost vertical phrase must be included", strip.sourceBounds.right >= 352)
            assertTrue(strip.glyphHeight in 10f..24f)
            assertTrue(strip.glyphHeight < strip.sourceBounds.width() / 2f)
            assertTrue(strip.bitmap.width <= 8192 && strip.bitmap.width.toLong() * strip.bitmap.height <= 1_000_000)
        } finally { strip.bitmap.recycle() }
        assertFalse(image.isRecycled)
    }

    @Test fun whiteIllustrationSlabAndHorizontalCaptionAreNotVerticalGlyphEvidence() {
        val image = Bitmap.createBitmap(100, 180, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLACK)
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.WHITE }
        canvas.drawRect(10f, 5f, 90f, 175f, paint)
        try {
            assertNull(VerticalTextStrip.create(image, Rect(0, 0, 100, 180), allowDarkBackground = true))
            assertNull(VerticalTextStrip.create(image, Rect(10, 10, 90, 40), allowDarkBackground = true))
        } finally { image.recycle() }
    }

    @Test fun invalidAndOversizedColumnListsDoNotAllocateAnUnboundedStrip() {
        val image = Bitmap.createBitmap(512, 2048, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLACK)
        try {
            assertNull(VerticalTextStrip.createColumns(image, emptyList(), true))
            assertNull(VerticalTextStrip.createColumns(image, List(5) { Rect(10, 10, 30, 150) }, true))
            assertNull(VerticalTextStrip.create(image, Rect(0, 0, 512, 2048), true))
            assertFalse(image.isRecycled)
        } finally { image.recycle() }
    }

    private fun withFeedback(action: (Bitmap) -> Unit) {
        val fixture = listOf(File("src/androidTest/assets/feedback-outline-1.png"),
            File("app/src/androidTest/assets/feedback-outline-1.png")).firstOrNull(File::isFile)
            ?: error("Outlined feedback fixture missing")
        val bitmap = requireNotNull(BitmapFactory.decodeFile(fixture.absolutePath))
        try { action(bitmap) } finally { bitmap.recycle() }
    }

    private fun blackPixels(image: Bitmap): Int {
        var count = 0
        for (y in 0 until image.height) for (x in 0 until image.width) if (Color.red(image.getPixel(x, y)) < 128) count++
        return count
    }

    private fun occupiedColumnRuns(image: Bitmap): Int {
        var previous = false
        var runs = 0
        for (x in 0 until image.width) {
            val ink = (0 until image.height).any { Color.red(image.getPixel(x, it)) < 128 }
            if (ink && !previous) runs++
            previous = ink
        }
        return runs
    }
}
