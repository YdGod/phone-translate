package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextGeometry
import com.screentranslator.app.core.TextSurface
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pixel checks separate source erasure from the safe rectangle used for translated glyphs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PrecisionSurfaceRenderTest {
    @Test fun sparseErasureLeavesCurvedBordersAndEveryUnselectedPixelIntact() {
        val source = Bitmap.createBitmap(190, 170, Bitmap.Config.ARGB_8888)
        val background = Color.rgb(244, 237, 215)
        source.eraseColor(background)
        val canvas = Canvas(source)
        val border = Path().apply {
            moveTo(24f, 12f)
            cubicTo(76f, 56f, 12f, 102f, 75f, 154f)
        }
        canvas.drawPath(border, Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 3f
        })
        val spans = listOf(
            EraseSpan(31, 88, 108, background),
            EraseSpan(32, 88, 92, background),
            EraseSpan(33, 88, 108, background),
            EraseSpan(67, 103, 122, Color.rgb(247, 240, 219)),
            EraseSpan(68, 103, 108, Color.rgb(247, 240, 219)),
        )
        spans.forEach { span -> for (x in span.startX until span.endX) source.setPixel(x, span.y, Color.BLACK) }
        val before = source.copy(Bitmap.Config.ARGB_8888, false)
        val translated = block(Rect(20, 20, 150, 145), TextSurface(Rect(82, 25, 145, 135), spans), Color.TRANSPARENT)
        try {
            translated.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
            for (y in 0 until source.height) for (x in 0 until source.width) {
                val selected = spans.firstOrNull { it.y == y && x in it.startX until it.endX }
                assertEquals("Unexpected paint at $x,$y", selected?.color ?: before.getPixel(x, y), source.getPixel(x, y))
            }
        } finally { source.recycle(); before.recycle() }
    }

    @Test fun annotationsOutsideTheLayoutAreErasedBeforeTheGlyphClipIsApplied() {
        val safe = Rect(60, 40, 135, 120)
        val surface = TextSurface(safe, listOf(EraseSpan(28, 146, 151, Color.WHITE), EraseSpan(29, 146, 151, Color.WHITE)))
        val translated = block(Rect(50, 30, 145, 130), surface)
        val rendered = Bitmap.createBitmap(180, 155, Bitmap.Config.ARGB_8888)
        val inkOnly = Bitmap.createBitmap(180, 155, Bitmap.Config.ARGB_8888)
        try {
            translated.draw(Canvas(rendered), Paint(Paint.ANTI_ALIAS_FLAG))
            assertEquals("Small annotations outside both OCR and layout bounds still need erasing", Color.WHITE, rendered.getPixel(148, 28))
            translated.copy(background = Color.TRANSPARENT).draw(Canvas(inkOnly), Paint(Paint.ANTI_ALIAS_FLAG))
            assertEquals("Transparent-background diagnostics must suppress every erase span", Color.TRANSPARENT, inkOnly.getPixel(148, 28))
            val ink = inkBounds(inkOnly)
            assertTrue("The translation must draw visible letters", ink.width() > 15 && ink.height() > 15)
            assertTrue("Only translated glyphs are clipped to the safe box: $ink", safe.contains(ink))
        } finally { rendered.recycle(); inkOnly.recycle() }
    }

    @Test fun sourcePixelSpansFollowCaptureScaleAndOffsetWithTheirMeasuredColors() {
        val first = Color.rgb(245, 232, 215)
        val second = Color.rgb(229, 241, 246)
        val surface = TextSurface(Rect(30, 25, 55, 60), listOf(
            EraseSpan(5, 10, 14, first), EraseSpan(6, 11, 13, second), EraseSpan(7, 14, 13, Color.RED)))
        // This test isolates mask-coordinate mapping, not tiny-box paragraph fitting.
        val translated = TranslatedTextBlock.prepare(ScreenText("Original", Rect(10,5,55,60),
            Color.TRANSPARENT, Color.WHITE, 20f, translated="译", targetLanguageTag="zh-CN", surface=surface),
            CapturePlacement(2f,7f,11f))!!
        val rendered = Bitmap.createBitmap(130, 145, Bitmap.Config.ARGB_8888)
        try {
            translated.draw(Canvas(rendered), Paint(Paint.ANTI_ALIAS_FLAG))
            for (y in 0 until rendered.height) for (x in 0 until rendered.width) {
                val expected = when {
                    y in 21 until 23 && x in 27 until 35 -> first
                    y in 23 until 25 && x in 29 until 33 -> second
                    else -> Color.TRANSPARENT
                }
                assertEquals("Incorrect transformed coverage at $x,$y", expected, rendered.getPixel(x, y))
            }
            assertEquals(92f, translated.centerX, 0f)
            assertEquals(96f, translated.centerY, 0f)
            assertEquals(50f, translated.width, 0f)
            assertEquals(70f, translated.height, 0f)
        } finally { rendered.recycle() }
    }

    @Test fun safeRectangleControlsLayoutWithoutDroppingOrStretchingTheTranslation() {
        val safe = Rect(45, 32, 115, 125)
        val translated = block(Rect(10, 10, 155, 150), TextSurface(safe, emptyList()))
        assertEquals(80f, translated.centerX, 0f)
        assertEquals(78.5f, translated.centerY, 0f)
        assertEquals(70f, translated.width, 0f)
        assertEquals(93f, translated.height, 0f)
        assertEquals(0f, translated.maskMargin, 0f)
        assertEquals(1f, translated.layout.paint.textScaleX, 0f)
        assertEquals(0f, translated.layout.paint.letterSpacing, 0f)
        assertEquals(TRANSLATION, translated.layout.text.toString())
        assertEquals(TRANSLATION.length, translated.layout.getLineEnd(translated.layout.lineCount - 1))
        assertTrue((0 until translated.layout.lineCount).all { translated.layout.getEllipsisCount(it) == 0 })
        val rendered = Bitmap.createBitmap(170, 165, Bitmap.Config.ARGB_8888)
        try {
            translated.draw(Canvas(rendered), Paint(Paint.ANTI_ALIAS_FLAG))
            val ink = inkBounds(rendered)
            assertTrue(ink.width() > 15 && ink.height() > 15)
            assertTrue(safe.contains(ink))
            assertEquals("An empty precise mask must not fall back to a rectangle", Color.TRANSPARENT, rendered.getPixel(15, 15))
        } finally { rendered.recycle() }
    }

    @Test fun widerSafeRectangleDoesNotInflateTheSameGlyph() {
        fun render(width: Int): Bitmap {
            val source = ScreenText("余", Rect(10, 10, 150, 150), Color.BLACK, Color.WHITE, 20f,
                translated = "我", targetLanguageTag = "zh-CN",
                surface = TextSurface(Rect(30, 30, 30 + width, 130), emptyList()))
            val prepared = TranslatedTextBlock.prepare(source, CapturePlacement(1f, 0f, 0f))!!
            return Bitmap.createBitmap(160, 160, Bitmap.Config.ARGB_8888).also {
                prepared.draw(Canvas(it), Paint(Paint.ANTI_ALIAS_FLAG))
            }
        }
        val narrow = render(30)
        val wide = render(90)
        try {
            val first = inkBounds(narrow)
            val second = inkBounds(wide)
            assertTrue(first.width() > 10 && first.height() > 10)
            assertEquals(first.width().toFloat(), second.width().toFloat(), 1f)
            assertEquals(first.height().toFloat(), second.height().toFloat(), 1f)
        } finally { narrow.recycle(); wide.recycle() }
    }

    @Test fun unrelatedRotatedLabelsKeepTheExistingOrientedGeometry() {
        val source = ScreenText("Original", Rect(30, 30, 70, 150), Color.BLACK, Color.WHITE, 20f,
            translated = "Rotated", geometry = TextGeometry(50f, 90f, 120f, 20f, 90f),
            surface = TextSurface(Rect(10, 10, 150, 150), listOf(EraseSpan(1, 1, 5, Color.WHITE))))
        val prepared = TranslatedTextBlock.prepare(source, CapturePlacement(1f, 0f, 0f))!!
        assertNull(prepared.preciseMask)
        assertEquals(90f, prepared.rotationDegrees, 0f)
        assertEquals(120f, prepared.width, 0f)
        assertEquals(20f, prepared.height, 0f)
    }

    @Test fun emptySafeRegionFallsBackToALocalVisibleTranslation() {
        val source = ScreenText("Original", Rect(20, 20, 120, 120), Color.BLACK, Color.WHITE, 20f,
            translated = TRANSLATION, surface = TextSurface(Rect(), emptyList()))
        val prepared = requireNotNull(TranslatedTextBlock.prepare(source, CapturePlacement(1f, 0f, 0f)))
        assertEquals(TRANSLATION, prepared.layout.text.toString())
        assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
        val output = Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888)
        output.eraseColor(Color.CYAN)
        try {
            prepared.draw(Canvas(output), Paint(Paint.ANTI_ALIAS_FLAG))
            assertEquals("fallback must not replace the entire screenshot", Color.CYAN, output.getPixel(0, 0))
            assertEquals(Color.CYAN, output.getPixel(179, 179))
            val inkOnly = Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888)
            try {
                prepared.copy(background = Color.TRANSPARENT).draw(Canvas(inkOnly), Paint())
                assertFalse(inkBounds(inkOnly).isEmpty)
            } finally { inkOnly.recycle() }
        } finally { output.recycle() }
    }

    private fun block(bounds: Rect, surface: TextSurface, foreground: Int = Color.BLACK,
                      placement: CapturePlacement = CapturePlacement(1f, 0f, 0f)): TranslatedTextBlock =
        TranslatedTextBlock.prepare(ScreenText("Original dialogue", bounds, foreground, Color.WHITE, 20f,
            translated = TRANSLATION, targetLanguageTag = "zh-CN", surface = surface), placement)!!

    private fun inkBounds(bitmap: Bitmap): Rect {
        val bounds = Rect()
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            if (Color.alpha(bitmap.getPixel(x, y)) > 32) bounds.union(x, y, x + 1, y + 1)
        }
        return bounds
    }

    companion object { private const val TRANSLATION = "这是一句完整的译文。" }
}
