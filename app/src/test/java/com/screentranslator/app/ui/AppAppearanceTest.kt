package com.screentranslator.app.ui

import android.content.Context
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.math.pow

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppAppearanceTest {
    @Test fun textAndActionLabelsRemainReadableInEveryTheme() {
        AppAppearance.all.forEach { theme ->
            listOf(theme.page, theme.surface, theme.surfaceAlt).forEach { background ->
                assertContrast(theme.name, theme.foreground, background)
                assertContrast(theme.name, theme.secondary, background)
                assertContrast(theme.name, theme.accentText, background)
            }
            assertContrast(theme.name, theme.onAccent, theme.accent)
            assertContrast(theme.name, theme.onHero, theme.hero)
            assertContrast(theme.name, theme.heroSecondary, theme.hero)
            assertContrast(theme.name, theme.danger, theme.surface)
        }
    }

    @Test fun switchingAppearancePersistsWithoutChangingConnectionOrSessionPreferences() {
        val app = RuntimeEnvironment.getApplication()
        val settings = app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
        settings.edit().putString("base_url", "https://example.test/v1")
            .putString("model", "test-model").putString("target_language", "日本語").commit()
        val flow = app.getSharedPreferences("app_flow", Context.MODE_PRIVATE)
        flow.edit().putBoolean("bubble_enabled", true).commit()
        AppAppearance.all.forEach { theme ->
            AppAppearance.save(app, theme.id)
            assertEquals(theme, AppAppearance.load(app))
            assertEquals("https://example.test/v1", settings.getString("base_url", null))
            assertEquals("test-model", settings.getString("model", null))
            assertEquals("日本語", settings.getString("target_language", null))
            assertTrue(flow.getBoolean("bubble_enabled", false))
        }
    }

    @Test fun unknownSelectionUsesDefaultAndStylesHaveDistinctShapes() {
        val app = RuntimeEnvironment.getApplication()
        AppAppearance.save(app, "removed-theme")
        assertEquals(AppearanceStyle.CORPORATE_CLEAN, AppAppearance.load(app).style)
        assertEquals(AppAppearance.default, AppAppearance.resolve(null))
        assertEquals(7, AppAppearance.all.map { it.id }.distinct().size)
        assertEquals(7, AppAppearance.all.map { it.radius to it.buttonRadius }.distinct().size)
        assertEquals(listOf(false, false, true, false, false, false, true), AppAppearance.all.map { it.isDark })
    }

    @Test fun forestStyleRetainsItsReadableWarmPalette() {
        val forest = AppAppearance.resolve("ghibli")
        assertTrue(forest.isGhibli)
        assertEquals("森野手绘", forest.name)
        assertTrue(forest in AppAppearance.all)
        assertFalse(forest.isDark)
        assertNotEquals("monospace", forest.bodyFont)
        assertTrue(forest.radius >= 24 && forest.buttonRadius >= 20)
        assertEquals(0xff7cb9a8.toInt(), forest.accent)
        assertEquals(0xfff4e4bc.toInt(), forest.page)
        assertContrast(forest.name, forest.onAccent, forest.accent)
        // Hero/page backgrounds use these opaque gentle gradient endpoints.
        listOf(forest.page, forest.surface, 0xfff0efd9.toInt(), forest.hero).forEach {
            assertContrast(forest.name, forest.foreground, it)
            assertContrast(forest.name, forest.secondary, it)
            assertContrast(forest.name, forest.accentText, it)
        }
    }

    @Test fun newStylesDoNotOverridePreviouslyChosenThemesAndUseReadableAccentText() {
        val app = RuntimeEnvironment.getApplication()
        listOf("neo_brutalist", "vaporwave", "ghibli", "aurora", "paper", "midnight").forEach { id ->
            AppAppearance.save(app, id)
            assertEquals(id, AppAppearance.load(app).id)
        }
        assertEquals("corporate_clean", AppAppearance.all.first().id)
        val neo = AppAppearance.resolve("neo_brutalist")
        assertEquals(0, neo.radius)
        assertEquals(0, neo.buttonRadius)
        assertEquals(0xff000000.toInt(), neo.accentText)
        assertContrast(neo.name, neo.onAccent, neo.brandPink)
        assertContrast(neo.name, neo.onAccent, neo.brandCyan)
        assertContrast(neo.name, neo.onAccent, neo.brandMint)
        val vapor = AppAppearance.resolve("vaporwave")
        // The hero uses darkened chromatic stops behind readable light copy.
        listOf(0xff501b66.toInt(), 0xff352064.toInt(), 0xff075266.toInt()).forEach {
            assertContrast(vapor.name, vapor.onHero, it)
            assertContrast(vapor.name, vapor.heroSecondary, it)
        }
    }

    @Test fun corporateIsTheDefaultWithReadableFlatBusinessColoursAndCompactShapes() {
        val corporate = AppAppearance.resolve("corporate_clean")
        assertTrue(corporate.isCorporate)
        assertEquals("简洁商务", corporate.name)
        assertEquals(corporate, AppAppearance.default)
        assertFalse(corporate.isDark)
        assertEquals("sans-serif", corporate.bodyFont)
        assertEquals("sans-serif-medium", corporate.titleFont)
        assertEquals(0xfff8fafc.toInt(), corporate.page)
        assertEquals(0xffffffff.toInt(), corporate.surface)
        assertEquals(0xff1e40af.toInt(), corporate.accent)
        assertEquals(12, corporate.radius)
        assertEquals(8, corporate.buttonRadius)
        assertContrast(corporate.name, corporate.onAccent, corporate.accent)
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
