package com.screentranslator.app.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class AppAppearanceTest {
    @Test fun textAndActionsMeetContrastInTheBlueWhitePalette() {
        val palette = AppAppearance
        listOf(palette.page, palette.surface, palette.surfaceAlt, palette.accentSurface).forEach { background ->
            assertContrast("foreground", palette.foreground, background)
            assertContrast("secondary", palette.secondary, background)
            assertContrast("accent", palette.accent, background)
            assertContrast("disabled", palette.disabled, background)
        }
        assertContrast("primary action", palette.onAccent, palette.accent)
        assertContrast("destructive action", palette.danger, palette.surface)
    }

    private fun assertContrast(name: String, text: Int, background: Int) {
        val textLuminance = luminance(text)
        val backgroundLuminance = luminance(background)
        val contrast = (maxOf(textLuminance, backgroundLuminance) + .05) /
            (minOf(textLuminance, backgroundLuminance) + .05)
        assertTrue("$name foreground/background contrast $contrast must be at least 4.5:1", contrast >= 4.5)
    }

    private fun luminance(color: Int): Double {
        fun channel(shift: Int): Double {
            val value = ((color ushr shift) and 255) / 255.0
            return if (value <= .04045) value / 12.92 else ((value + .055) / 1.055).pow(2.4)
        }
        return .2126 * channel(16) + .7152 * channel(8) + .0722 * channel(0)
    }
}
