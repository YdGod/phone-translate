package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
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
class ReadableColorsTest {
    @Test fun sparseDarkInkOutranksTheMoreFrequentAntialiasedGray() {
        val paper = Color.rgb(254, 251, 235)
        val ink = Color.rgb(16, 13, 10)
        val bitmap = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(paper)
        try {
            for (y in 24 until 56) for (x in 22 until 138) bitmap.setPixel(x, y, Color.rgb(216, 213, 201))
            for (y in 29 until 51) for (x in 32 until 128 step 8) bitmap.setPixel(x, y, ink)
            val colors = FrameAnalysis.colors(bitmap, Rect(20, 20, 140, 60))
            assertEquals(paper, colors.second)
            assertEquals(ink, colors.first)
            assertTrue(TextContrast.ratio(colors.first, colors.second) >= 7.0)
        } finally { bitmap.recycle() }
    }

    @Test fun brightInkOnADarkCaptionIsNotForcedToBlack() {
        val background = Color.rgb(12, 19, 28)
        val ink = Color.rgb(247, 242, 228)
        val bitmap = Bitmap.createBitmap(160, 80, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(background)
        try {
            for (y in 24 until 56) for (x in 22 until 138) bitmap.setPixel(x, y, Color.rgb(95, 103, 111))
            for (y in 29 until 51) for (x in 32 until 128 step 8) bitmap.setPixel(x, y, ink)
            val colors = FrameAnalysis.colors(bitmap, Rect(20, 20, 140, 60))
            assertEquals(background, colors.second)
            assertEquals(ink, colors.first)
            assertEquals(ink, TextContrast.readable(ink, background))
        } finally { bitmap.recycle() }
    }

    @Test fun isolatedBlackNoiseDoesNotReplaceSupportedColoredInk() {
        val background = Color.rgb(249, 244, 229)
        val ink = Color.rgb(176, 31, 51)
        val bitmap = Bitmap.createBitmap(100, 70, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(background)
        try {
            for (y in 25 until 45) for (x in 30 until 70) bitmap.setPixel(x, y, ink)
            bitmap.setPixel(20, 20, Color.BLACK)
            val colors = FrameAnalysis.colors(bitmap, Rect(15, 15, 85, 55))
            assertEquals(ink, colors.first)
            assertEquals(ink, TextContrast.readable(ink, background))
        } finally { bitmap.recycle() }
    }

    @Test fun actualFineComicLettersUseDarkInkInsteadOfTheOldPaleGray() {
        val file = listOf(File("src/androidTest/assets/colored-manga.jpg"), File("app/src/androidTest/assets/colored-manga.jpg"))
            .firstOrNull(File::isFile) ?: error("Color comic fixture is missing")
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        try {
            // Ground-truth text regions from the supplied regression fixture, not production rules.
            for (bounds in listOf(Rect(317, 504, 366, 621), Rect(449, 509, 462, 572),
                Rect(244, 572, 267, 701), Rect(612, 805, 634, 933), Rect(129, 857, 153, 988), Rect(158, 857, 208, 987))) {
                val colors = FrameAnalysis.colors(image, bounds)
                assertTrue("Fine lettering remains too pale in $bounds: ${colors.first}",
                    TextContrast.ratio(colors.first, colors.second) >= TextContrast.MINIMUM_RATIO)
                assertTrue("Expected a light speech-bubble background", TextContrast.luminance(colors.second) > .7)
            }
        } finally { image.recycle() }
    }

    @Test fun sRgbContrastMatchesKnownEndpointsAndAlphaIsComposited() {
        assertEquals(21.0, TextContrast.ratio(Color.BLACK, Color.WHITE), 1e-9)
        assertEquals(1.0, TextContrast.ratio(Color.WHITE, Color.WHITE), 1e-9)
        assertEquals(1.0, TextContrast.ratio(Color.TRANSPARENT, Color.BLACK), 1e-9)
        assertTrue(TextContrast.ratio(Color.argb(128, 0, 0, 0), Color.WHITE) < TextContrast.ratio(Color.BLACK, Color.WHITE))
    }

    @Test fun renderingGuardCorrectsPaleInkWithoutReplacingAlreadyReadableColors() {
        val cream = Color.rgb(254, 252, 234)
        val original = Color.rgb(218, 216, 213)
        val fixed = TextContrast.readable(original, cream)
        assertTrue(TextContrast.ratio(fixed, cream) >= TextContrast.MINIMUM_RATIO)
        assertTrue(Color.red(fixed) < Color.red(original))
        val dark = Color.rgb(8, 12, 19)
        val bright = TextContrast.readable(Color.rgb(60, 68, 75), dark)
        assertTrue(TextContrast.ratio(bright, dark) >= TextContrast.MINIMUM_RATIO)
        assertTrue(Color.red(bright) > 60)
        val red = Color.rgb(176, 31, 51)
        assertEquals(red, TextContrast.readable(red, cream))
        assertEquals(Color.TRANSPARENT, TextContrast.readable(Color.TRANSPARENT, cream))
    }

    @Test fun lowContrastBlueKeepsItsTintWhenLighteningAgainstDarkRed() {
        val background = Color.rgb(95, 0, 0)
        val blue = Color.rgb(0, 0, 255)
        val fixed = TextContrast.readable(blue, background)
        assertTrue(TextContrast.ratio(fixed, background) >= TextContrast.MINIMUM_RATIO)
        assertTrue(Color.blue(fixed) > Color.red(fixed))
        assertEquals(Color.red(fixed), Color.green(fixed))
    }

    @Test fun defaultGuardMaintainsMinimumContrastAcrossLightDarkAndColoredBackgrounds() {
        val backgrounds = (0..255 step 17).map { Color.rgb(it, it, it) } +
            listOf(Color.rgb(255, 231, 179), Color.rgb(40, 74, 68), Color.rgb(113, 82, 148))
        val foregrounds = listOf(Color.BLACK, Color.WHITE, Color.GRAY, Color.RED, Color.BLUE, Color.argb(120, 230, 210, 200))
        for (background in backgrounds) for (foreground in foregrounds) {
            val fixed = TextContrast.readable(foreground, background)
            assertTrue("Insufficient contrast for $foreground on $background", TextContrast.ratio(fixed, background) >= TextContrast.MINIMUM_RATIO)
        }
    }
}
