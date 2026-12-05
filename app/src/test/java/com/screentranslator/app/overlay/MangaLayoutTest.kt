package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextGeometry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Rendering contract after the OCR pipeline has resolved reading order and upright geometry. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MangaLayoutTest {
    @Test fun groupedUprightMangaDialogueDrawsCompleteChineseInsideTheSpeechArea() {
        val bounds = Rect(332, 194, 380, 340)
        val translation = "我不做狮子了！！"
        val source = ScreenText("余はライオンを捨てた!!", bounds, Color.BLACK, Color.WHITE, 20f,
            translated = translation, geometry = TextGeometry.fromBounds(bounds), targetLanguageTag = "zh-CN")
        val block = TranslatedTextBlock.prepare(source, CapturePlacement(1f, 0f, 0f))!!
        assertEquals(0f, block.rotationDegrees, 0f)
        assertEquals(translation, block.layout.text.toString())
        assertEquals(translation.length, block.layout.getLineEnd(block.layout.lineCount - 1))
        assertTrue((0 until block.layout.lineCount).all { block.layout.getEllipsisCount(it) == 0 })
        assertEquals(1f, block.layout.paint.textScaleX, 0f)
        assertEquals(0f, block.layout.paint.letterSpacing, 0f)

        val ink = Bitmap.createBitmap(390, 585, Bitmap.Config.ARGB_8888)
        try {
            block.copy(background = Color.TRANSPARENT).draw(Canvas(ink), Paint(Paint.ANTI_ALIAS_FLAG))
            val visible = inkBounds(ink)
            assertTrue("Chinese glyphs must actually be visible: $visible", visible.width() > 10 && visible.height() > 20)
            assertTrue("Chinese must stay in the speech area: $visible", bounds.contains(visible))
        } finally { ink.recycle() }
    }

    @Test fun uprightMangaBoxDoesNotStretchAGlyphWhenItsColumnWidthChanges() {
        fun render(width: Int): Bitmap {
            val bounds = Rect(20, 20, 20 + width, 160)
            val source = ScreenText("余", bounds, Color.BLACK, Color.WHITE, 20f,
                translated = "我", geometry = TextGeometry.fromBounds(bounds), targetLanguageTag = "zh-CN")
            val prepared = TranslatedTextBlock.prepare(source, CapturePlacement(1f, 0f, 0f))!!
            assertEquals(0f, prepared.rotationDegrees, 0f)
            return Bitmap.createBitmap(150, 190, Bitmap.Config.ARGB_8888).also {
                prepared.copy(background = Color.TRANSPARENT).draw(Canvas(it), Paint(Paint.ANTI_ALIAS_FLAG))
            }
        }
        val narrow = render(30)
        val wide = render(90)
        try {
            val a = inkBounds(narrow)
            val b = inkBounds(wide)
            assertTrue(a.width() > 10 && a.height() > 10)
            assertEquals("Source width must not stretch the same Chinese glyph", a.width().toFloat(), b.width().toFloat(), 1f)
            assertEquals(a.height().toFloat(), b.height().toFloat(), 1f)
        } finally { narrow.recycle(); wide.recycle() }
    }

    private fun inkBounds(bitmap: Bitmap): Rect {
        var left = bitmap.width
        var top = bitmap.height
        var right = -1
        var bottom = -1
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in row.indices) if (Color.alpha(row[x]) > 32) {
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
            }
        }
        return if (right < left) Rect() else Rect(left, top, right + 1, bottom + 1)
    }
}
