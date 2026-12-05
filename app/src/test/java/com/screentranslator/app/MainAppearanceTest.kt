package com.screentranslator.app

import android.content.Context
import android.view.View
import android.widget.EditText
import android.widget.Spinner
import android.widget.Switch
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.SettingsRepository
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
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class MainAppearanceTest {
    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().clear().putBoolean("onboarding_seen", true).commit()
        app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
        AppAppearance.save(app, AppAppearance.all.first().id)
    }

    @Test fun switchingEveryStyleKeepsUnsavedConnectionAndReadingSettingsWithoutStartingServices() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            field<EditText>(activity, "endpoint").setText("https://example.com/v1")
            field<EditText>(activity, "secret").setText("test-only-unsaved-key")
            field<EditText>(activity, "model").setText("unsaved-model")
            field<Spinner>(activity, "language").setSelection(3)
            field<Spinner>(activity, "sourceLanguage").setSelection(4)
            field<Switch>(activity, "automatic").isChecked = false
            val before = collect(activity)
            val stored = activity.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).all.toMap()
            for (theme in AppAppearance.all) {
                selectTheme(activity, theme.id)
                assertEquals(before, collect(activity))
                assertNotNull("theme rebuild must keep credentials masked", field<EditText>(activity, "secret").transformationMethod)
                assertEquals(theme.id, AppAppearance.load(activity).id)
                assertEquals(stored, activity.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).all)
            }
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
        }
    }

    @Test fun sourceLanguageDefaultsToDetectionAndPersistsIndependentlyOfTranslationLanguage() {
        val app = RuntimeEnvironment.getApplication()
        val preferences = app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
        preferences.edit().putString("ocr_script", "korean").commit()
        val repository = SettingsRepository(app)
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val source = field<Spinner>(activity, "sourceLanguage")
            assertEquals("自动检测", source.selectedItem)
            assertEquals("auto", collect(activity).ocrScript)
            source.setSelection(3)
            field<Spinner>(activity, "language").setSelection(2)
            assertEquals("日语", source.selectedItem)
            repository.save(collect(activity))
        }
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            assertEquals("日语", field<Spinner>(activity, "sourceLanguage").selectedItem)
            assertEquals("japanese", collect(activity).ocrScript)
            assertEquals("English", collect(activity).targetLanguage)
        }
    }

    @Test fun navigationExposesConnectionAndKeepsItsPageWhenStyleChanges() {
        RuntimeEnvironment.getApplication().getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
            .edit().putString("translation_mode", "AI").commit()
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            showPage(activity, 1)
            assertTrue(visibleThroughParents(field<View>(activity, "saveButton")))
            assertTrue(visibleThroughParents(field<View>(activity, "endpoint")))
            assertFalse(visibleThroughParents(field<View>(activity, "language")))
            selectTheme(activity, AppAppearance.all.last().id)
            assertTrue(visibleThroughParents(field<View>(activity, "endpoint")))
            showPage(activity, 0)
            assertTrue(visibleThroughParents(field<View>(activity, "saveButton")))
            assertTrue(visibleThroughParents(field<View>(activity, "language")))
            assertFalse(visibleThroughParents(field<View>(activity, "endpoint")))
        }
    }

    @Test fun savedAppearanceSurvivesNewActivityAndKeepsScreenCaptureProtection() {
        val app = RuntimeEnvironment.getApplication()
        AppAppearance.save(app, AppAppearance.all.last().id)
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            assertEquals(AppAppearance.all.last().id, AppAppearance.load(activity).id)
            assertTrue(activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(visibleThroughParents(field<View>(activity, "start")))
        }
    }

    private fun collect(activity: MainActivity) = MainActivity::class.java.getDeclaredMethod("collectSettings")
        .apply { isAccessible = true }.invoke(activity) as AppSettings
    private fun selectTheme(activity: MainActivity, id: String) = MainActivity::class.java
        .getDeclaredMethod("applyAppearance", String::class.java).apply { isAccessible = true }.invoke(activity, id)
    private fun showPage(activity: MainActivity, page: Int) = MainActivity::class.java
        .getDeclaredMethod("showPage", Int::class.javaPrimitiveType).apply { isAccessible = true }.invoke(activity, page)
    @Suppress("UNCHECKED_CAST") private fun <T> field(activity: MainActivity, name: String): T =
        MainActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(activity) as T
    private fun visibleThroughParents(view: View): Boolean {
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            current = current.parent as? View
        }
        return true
    }
}
