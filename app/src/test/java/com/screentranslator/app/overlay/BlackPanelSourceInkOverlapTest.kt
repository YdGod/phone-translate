package com.screentranslator.app.overlay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextSurface
import kotlin.math.ceil
import kotlin.math.floor
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BlackPanelSourceInkOverlapTest {
    private val viewport = RectF(0f, 0f, 360f, 240f)
    private val placement = CapturePlacement(1f, 0f, 0f, 360f, viewport)

    @Test fun unclassifiedOriginalStrokeCannotShowThroughATranslatedLine() {
        val source = Rect(85, 82, 255, 139)
        val panel = prepare(source, "A translated caption")
        assertEquals(1, panel.layout.lineCount)

        val stripeX = (panel.centerX - 2f).toInt()
        assertTrue(stripeX in source.left until source.right - 4)
        assertReadableOverBothSources(panel, translatedLine = 0, stripeX = stripeX)
    }

    @Test fun neighboringOriginalStrokeCannotShowThroughTheSecondTranslatedLine() {
        val source = Rect(145, 125, 159, 138)
        val panel = prepare(source, "First line.\nSecond line.")
        assertEquals(2, panel.layout.lineCount)

        // An original label outside this source survives when its own translated panel is not placed.
        assertReadableOverBothSources(panel, translatedLine = 1, stripeX = source.right + 4)
    }

    private fun assertReadableOverBothSources(panel: TranslatedTextBlock, translatedLine: Int, stripeX: Int) {
        val panelTop = panel.centerY - panel.height / 2f
        val textLeft = panel.centerX - panel.width / 2f + panel.textOffsetX
        val textTop = panelTop + panel.textOffsetY
        val lineTop = ceil(textTop + panel.layout.getLineTop(translatedLine) + 2f).toInt()
        val sample = Rect(stripeX, lineTop, stripeX + 4, lineTop + 4)
        val paddingY = floor(panelTop + panel.textOffsetY / 2f).toInt()
        assertTrue(sample.left >= ceil(textLeft + 1f).toInt())
        assertTrue(sample.right < floor(textLeft + panel.layout.width).toInt())
        assertTrue(sample.bottom < floor(textTop + panel.layout.getLineBottom(translatedLine)).toInt())
        assertTrue(paddingY < textTop)

        val light = render(panel, sample, paddingY, Color.WHITE)
        val dark = render(panel, sample, paddingY, Color.BLACK)
        assertTrue("The opaque text backing must hide both originals", light.backing.all { it == Color.BLACK })
        assertArrayEquals(light.backing, dark.backing)
        assertArrayEquals("The same translated ink must render identically over both originals", light.caption, dark.caption)
        assertTrue("The panel padding should retain its translucency", light.padding != dark.padding)
    }

    private fun render(panel: TranslatedTextBlock, sample: Rect, paddingY: Int, originalInk: Int): Rendered {
        val bitmap = Bitmap.createBitmap(viewport.width().toInt(), viewport.height().toInt(), Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.rgb(36, 44, 55))
            val canvas = Canvas(bitmap)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = originalInk }
            canvas.drawRect(Rect(sample.left, paddingY, sample.right, sample.bottom), paint)
            panel.drawSourceCleanup(canvas, paint)
            assertEquals("The fixture must leave an untreated original stroke under the translation", originalInk,
                bitmap.getPixel(sample.left, sample.top))

            panel.drawPanel(canvas, paint)
            val backing = bitmap.pixels(sample)
            val padding = bitmap.getPixel(sample.left, paddingY)
            panel.drawInk(canvas)
            return Rendered(backing, bitmap.pixels(sample), padding)
        } finally {
            bitmap.recycle()
        }
    }

    private fun Bitmap.pixels(area: Rect): IntArray = IntArray(area.width() * area.height()).also { pixels ->
        getPixels(pixels, 0, area.width(), area.left, area.top, area.width(), area.height())
    }

    private fun prepare(bounds: Rect, translation: String): TranslatedTextBlock {
        val darkBackground = Color.rgb(36, 44, 55)
        val source = ScreenText("Original source label", bounds, Color.WHITE, darkBackground, 16f,
            translation, targetLanguageTag = "en", surface = TextSurface(bounds, listOf(
                EraseSpan(bounds.top, bounds.left, bounds.left + 4, darkBackground),
            )))
        return requireNotNull(TranslatedTextBlock.prepareWithStatus(source, placement, 16f).prepared)
    }

    private data class Rendered(val backing: IntArray, val caption: IntArray, val padding: Int)
}
