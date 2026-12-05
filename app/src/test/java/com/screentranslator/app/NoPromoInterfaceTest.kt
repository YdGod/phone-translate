package com.screentranslator.app

import android.content.Context
import android.content.res.Configuration
import android.graphics.Insets
import android.graphics.Rect
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.screentranslator.app.ui.AppAppearance
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import kotlin.math.roundToInt

/** The settings UI must remain an operational tool in every palette, without a marketing hero. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@LooperMode(LooperMode.Mode.PAUSED)
class NoPromoInterfaceTest {
    @Before fun cleanSettings() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().clear()
            .putBoolean("onboarding_seen", true).commit()
        app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
        AppAppearance.save(app, AppAppearance.default.id)
        // The viewport regression intentionally measures normal text scale, independently
        // of another test's accessibility configuration.
        val configuration = Configuration(app.resources.configuration).apply { fontScale = 1f }
        @Suppress("DEPRECATION")
        app.resources.updateConfiguration(configuration, app.resources.displayMetrics)
    }

    @Test fun everyThemeRemovesPromotionalCopyAndArtworkFromAllSettingsPages() {
        assertTrue("the new corporate style must join the existing themes",
            AppAppearance.all.any { it.id == "corporate_clean" })
        assertTrue(AppAppearance.all.size >= 7)
        for (theme in AppAppearance.all) {
            AppAppearance.save(RuntimeEnvironment.getApplication(), theme.id)
            Robolectric.buildActivity(MainActivity::class.java).use { controller ->
                val activity = controller.setup().get()
                val views = descendants(activity.findViewById(android.R.id.content)).toList()
                val labels = views.filterIsInstance<TextView>().map { compact(it.text.toString()) }
                val bannedPhrases = listOf(
                    "看不懂？", "直接翻。", "每一屏，", "都看得懂", "世界就在眼前", "穿越屏幕",
                    "把世界，读成故事", "慢慢读", "阅读，不必切换思路", "停下来，读懂屏幕",
                    "让每一页，都有新的风景", "跨越语言边界", "找到你的翻译伙伴", "准备好，就向更远的世界出发",
                    "照顾你的阅读节奏", "让每次停留，都刚刚好", "NEON READER", "SCREEN / TRANSLATE",
                    "TRANSLATION.EXE", "CONNECTION.EXE", "READING.INI"
                )
                for (phrase in bannedPhrases) {
                    assertFalse("${theme.id}: leftover promotional copy '$phrase'", labels.any { compact(phrase) in it })
                }
                assertTrue("${theme.id}: no promotional image should remain in the settings tree",
                    views.none { it is ImageView })
                val oldArtworkTypes = setOf("StyleHeroArt", "GhibliLandscape", "TranslationEmblem", "ChromeHeadline", "LeafSprig")
                assertTrue("${theme.id}: no old custom-drawn hero/decorative view should remain",
                    views.none { it.javaClass.simpleName in oldArtworkTypes })
                assertTrue("${theme.id}: keep a clear functional screen-translation heading",
                    labels.any { it == "屏幕翻译" })
            }
        }
    }

    @Test fun startAndLanguageSelectorsFitTheInitial320By640ViewportInEveryTheme() {
        for (theme in AppAppearance.all) {
            AppAppearance.save(RuntimeEnvironment.getApplication(), theme.id)
            Robolectric.buildActivity(MainActivity::class.java).use { controller ->
                val activity = controller.setup().get()
                layoutPhone(activity)
                val start = field<Button>(activity, "start")
                val sourceLanguage = field<Spinner>(activity, "sourceLanguage")
                val language = field<Spinner>(activity, "language")
                val save = field<Button>(activity, "saveButton")
                assertFullyVisibleInFirstViewport(theme.id, start)
                assertFullyVisibleInFirstViewport(theme.id, sourceLanguage)
                assertFullyVisibleInFirstViewport(theme.id, language)
                assertFullyVisibleInFirstViewport(theme.id, save)
                assertTrue("${theme.id}: start is actionable before configuration validation", start.isEnabled && start.hasOnClickListeners())
                assertTrue("${theme.id}: target choices remain available", language.adapter.count >= 5)
            }
        }
    }

    @Test fun functionalControlsAndCommonSaveRemainAvailableAfterNavigatingPages() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            assertNotNull(field<Button>(activity, "stop")) // May be GONE while a session is inactive.
            val automatic = field<Switch>(activity, "automatic")
            assertTrue(automatic.text.toString().contains("自动翻译"))
            assertTrue(automatic.isEnabled)
            assertNotNull(field<TextView>(activity, "sessionStatus"))
            for (page in 0..2) {
                MainActivity::class.java.getDeclaredMethod("showPage", Int::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(activity, page)
                layoutPhone(activity)
                assertFullyVisibleInFirstViewport("page=$page", field<Button>(activity, "saveButton"))
            }
        }
    }

    private fun layoutPhone(activity: MainActivity) {
        shadowOf(Looper.getMainLooper()).idle()
        val density = activity.resources.displayMetrics.density
        val width = (320 * density).roundToInt()
        val height = (640 * density).roundToInt()
        val inset = (24 * density).roundToInt()
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        content.getChildAt(0).dispatchApplyWindowInsets(WindowInsets.Builder()
            .setInsets(WindowInsets.Type.systemBars(), Insets.of(0, inset, 0, inset)).build())
        val decor = activity.window.decorView
        decor.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        decor.layout(0, 0, width, height)
    }

    private fun assertFullyVisibleInFirstViewport(context: String, view: View) {
        assertTrue("$context: control must have a real measured size", view.width > 0 && view.height > 0)
        val visible = Rect()
        assertTrue("$context: control must be visible", view.getGlobalVisibleRect(visible))
        assertEquals("$context: no horizontal clipping", view.width, visible.width())
        assertEquals("$context: no vertical clipping", view.height, visible.height())
        val viewport = generateSequence(view.parent as? View) { it.parent as? View }.filterIsInstance<ScrollView>().firstOrNull()
        if (viewport != null) {
            assertEquals("$context: visibility must not rely on automatically scrolling past a hero", 0, viewport.scrollY)
            val relative = Rect(0, 0, view.width, view.height)
            viewport.offsetDescendantRectToMyCoords(view, relative)
            assertTrue("$context: control $relative must start inside its viewport", relative.top >= viewport.paddingTop)
            assertTrue("$context: control $relative must end inside ${viewport.height}px viewport",
                relative.bottom <= viewport.height - viewport.paddingBottom)
        }
    }

    private fun compact(value: String) = value.replace(Regex("\\s+"), "").lowercase(java.util.Locale.ROOT)
    @Suppress("UNCHECKED_CAST") private fun <T> field(activity: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
