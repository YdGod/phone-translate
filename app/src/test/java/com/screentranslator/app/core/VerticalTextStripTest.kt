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
class VerticalTextStripTest {
    @Test fun adjacentMangaColumnsCanBeReadAsOneRowWithoutLosingSourceCoverage() {
        withManga { source ->
            val strip = requireNotNull(VerticalTextStrip.createColumns(source,
                listOf(Rect(709, 373, 760, 686), Rect(658, 388, 707, 543))))
            try {
                assertEquals(11, strip.glyphCount)
                assertTrue(strip.sourceBounds.left <= 660 && strip.sourceBounds.right >= 750)
                assertTrue(strip.sourceBounds.top <= 394 && strip.sourceBounds.bottom >= 675)
                assertTrue(strip.bitmap.width > strip.bitmap.height * 6)
            } finally { strip.bitmap.recycle() }
            assertNull(VerticalTextStrip.createColumns(source, emptyList()))
            assertNull(VerticalTextStrip.createColumns(source, List(5) { Rect(709, 373, 760, 686) }))
            assertFalse(source.isRecycled)
        }
    }

    @Test fun actualMangaRightColumnHasSevenUprightGlyphCellsAndKeepsSourceCoordinates() {
        withManga { source ->
            val requested = Rect(709, 373, 760, 686)
            val strip = requireNotNull(VerticalTextStrip.create(source, requested))
            try {
                // The visible sentence is 余・は・ラ・イ・オ・ン・を. The old OCR
                // incorrectly invented an eighth glyph from the bottom edge.
                assertEquals(7, strip.glyphCount)
                assertEquals(Rect(709, 373, 760, 686), requested)
                assertTrue(Rect(requested).apply { inset(0, -(requested.width() / 5)) }.contains(strip.sourceBounds))
                assertTrue("The whole dialogue column must survive", strip.sourceBounds.height() >= 260)
                assertTrue("Coordinates belong to the original screenshot, not the new row",
                    strip.sourceBounds.left > 700 && strip.sourceBounds.top > 370)
                assertTrue("Glyph cells must be arranged across a horizontal row",
                    strip.bitmap.width > strip.bitmap.height * 4)
                assertEquals(Color.WHITE, strip.bitmap.getPixel(0, 0))
            } finally { strip.bitmap.recycle() }
            assertFalse("Releasing the derived row must not release the source", source.isRecycled)
        }
    }

    @Test fun actualMangaLeftColumnKeepsThreeCharactersAndThePairedExclamationMarks() {
        withManga { source ->
            val requested = Rect(658, 388, 707, 543)
            val strip = requireNotNull(VerticalTextStrip.create(source, requested))
            try {
                // The punctuation pair occupies one image cell, rather than becoming
                // the false fourth Japanese character returned by the baseline OCR.
                assertEquals(4, strip.glyphCount)
                assertTrue(Rect(requested).apply { inset(0, -(requested.width() / 5)) }.contains(strip.sourceBounds))
                assertTrue(strip.sourceBounds.left >= 658 && strip.sourceBounds.right <= 707)
                assertTrue("Detached punctuation dots below the native OCR box must be recovered", strip.sourceBounds.bottom > requested.bottom)
                assertTrue("The top Kanji must not be cropped out", strip.sourceBounds.top <= 394)
                assertTrue(strip.bitmap.width > strip.bitmap.height * 2)
            } finally { strip.bitmap.recycle() }
            assertFalse(source.isRecycled)
        }
    }

    @Test fun horizontalTextRegionAndRegionOutsideTheImageAreRejected() {
        val source = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.WHITE)
        try {
            assertNull(VerticalTextStrip.create(source, Rect(10, 10, 150, 40)))
            assertNull(VerticalTextStrip.create(source, Rect(200, 200, 240, 360)))
            assertFalse(source.isRecycled)
        } finally { source.recycle() }
    }

    @Test fun reversedCaptionOnBlackBackgroundIsRejected() {
        val source = Bitmap.createBitmap(40, 180, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLACK)
        val paint = Paint().apply { color = Color.WHITE }
        val canvas = Canvas(source)
        for (top in listOf(10, 60, 110)) canvas.drawRect(10f, top.toFloat(), 30f, top + 20f, paint)
        try { assertNull(VerticalTextStrip.create(source, Rect(0, 0, 40, 180))) }
        finally { source.recycle() }
    }

    @Test fun lightBackgroundTextureWithoutSeparatedGlyphRowsIsRejected() {
        val source = Bitmap.createBitmap(40, 180, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(40 * 180) { index ->
            if ((index % 40 + index / 40) % 4 == 0) Color.BLACK else Color.WHITE
        }
        source.setPixels(pixels, 0, 40, 0, 0, 40, 180)
        try { assertNull(VerticalTextStrip.create(source, Rect(0, 0, 40, 180))) }
        finally { source.recycle() }
    }

    @Test fun oversizedCandidateIsRejectedBeforeAllocatingAReflowedRow() {
        val source = Bitmap.createBitmap(512, 2048, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.WHITE)
        val canvas = Canvas(source)
        val paint = Paint().apply { color = Color.BLACK }
        // Clear separated square cells otherwise satisfy the glyph segmentation rules.
        for (top in listOf(48, 560, 1072, 1584)) {
            canvas.drawRect(96f, top.toFloat(), 416f, top + 320f, paint)
        }
        try {
            val strip = VerticalTextStrip.create(source, Rect(0, 0, 512, 2048))
            try { assertNull("Recovery must cap absolute pixel dimensions, not only aspect ratio", strip) }
            finally { strip?.bitmap?.recycle() }
            assertFalse(source.isRecycled)
        } finally { source.recycle() }
    }

    private fun withManga(action: (Bitmap) -> Unit) {
        val fixture = listOf(
            File("src/androidTest/assets/japanese-manga.png"),
            File("app/src/androidTest/assets/japanese-manga.png"),
        ).firstOrNull(File::isFile) ?: error("Manga regression fixture is missing")
        val original = requireNotNull(BitmapFactory.decodeFile(fixture.absolutePath))
        val input = OcrInput.prepare(original)
        try {
            assertEquals(778, input.bitmap.width)
            assertEquals(1170, input.bitmap.height)
            action(input.bitmap)
        } finally {
            input.close()
            assertFalse("Input cleanup must leave its caller-owned bitmap alive", original.isRecycled)
            original.recycle()
        }
    }
}
