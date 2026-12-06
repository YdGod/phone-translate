package com.screentranslator.app

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.ResolveInfo
import android.graphics.drawable.ColorDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Button
import android.widget.Spinner
import android.widget.Switch
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.TranslationMode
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
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class MainAppearanceTest {
    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().clear().putBoolean("onboarding_seen", true).commit()
        app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun navigatingPagesKeepsUnsavedConnectionAndReadingSettingsWithoutStartingServices() {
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
            for (page in listOf(1, 2, 0)) {
                showPage(activity, page)
                assertEquals(before, collect(activity))
                assertNotNull(field<EditText>(activity, "secret").transformationMethod)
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

    @Test fun navigationExposesConnectionAndKeepsSaveAvailable() {
        RuntimeEnvironment.getApplication().getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
            .edit().putString("translation_mode", "AI").commit()
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            showPage(activity, 1)
            assertTrue(visibleThroughParents(field<View>(activity, "saveButton")))
            assertTrue(visibleThroughParents(field<View>(activity, "endpoint")))
            assertFalse(visibleThroughParents(field<View>(activity, "language")))
            showPage(activity, 0)
            assertTrue(visibleThroughParents(field<View>(activity, "saveButton")))
            assertTrue(visibleThroughParents(field<View>(activity, "language")))
            assertFalse(visibleThroughParents(field<View>(activity, "endpoint")))
        }
    }

    @Test fun selectingAnAppAndReturningToFullScreenKeepsTheSavedCrop() {
        val app = RuntimeEnvironment.getApplication()
        val packageName = "com.example.mangareader"
        val appLabel = "漫画测试应用"
        val manager = shadowOf(app.packageManager)
        val appInfo = ApplicationInfo().apply { this.packageName = packageName; nonLocalizedLabel = appLabel }
        manager.installPackage(PackageInfo().apply { this.packageName = packageName; applicationInfo = appInfo })
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        manager.addResolveInfoForIntent(launcher, ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                this.packageName = packageName
                name = "$packageName.ReaderActivity"
                applicationInfo = appInfo
            }
        })
        val repository = SettingsRepository(app)
        val crop = NormalizedCaptureRegion(.16f, .18f, .82f, .79f).encode()
        repository.captureRegion = crop

        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            showPage(activity, 2)
            val picker = field<Button>(activity, "captureAppButton")
            assertEquals("全屏模式", picker.text.toString())
            picker.performClick()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val adapter = dialog.listView.adapter
            val index = (0 until adapter.count).single { adapter.getItem(it).toString() == "应用模式 · $appLabel" }
            shadowOf(dialog).clickOnItem(index)
            assertEquals("应用模式 · $appLabel", picker.text.toString())
            assertEquals(packageName, collect(activity).captureAppPackage)
            repository.save(collect(activity))
            assertEquals(packageName, repository.load().captureAppPackage)
            assertEquals(crop, repository.captureRegion)
        }

        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            showPage(activity, 2)
            val picker = field<Button>(activity, "captureAppButton")
            assertEquals("应用模式 · $appLabel", picker.text.toString())
            picker.performClick()
            shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(0)
            assertEquals("全屏模式", picker.text.toString())
            repository.save(collect(activity))
            assertNull(repository.load().captureAppPackage)
            assertEquals(crop, repository.captureRegion)
        }
    }

    @Test fun oldSkinPreferenceOpensBlueWhiteInterfaceAndKeepsSavedSettings() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("screen_translation_appearance", Context.MODE_PRIVATE)
            .edit().putString("selected_theme", "midnight").commit()
        val repository = SettingsRepository(app)
        repository.save(AppSettings(targetLanguage = "English", translationMode = TranslationMode.AI))
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val shell = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
            assertEquals(AppAppearance.page, (shell.background as ColorDrawable).color)
            assertEquals("English", collect(activity).targetLanguage)
            assertTrue(activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            assertTrue(visibleThroughParents(field<View>(activity, "start")))
        }
    }

    private fun collect(activity: MainActivity) = MainActivity::class.java.getDeclaredMethod("collectSettings")
        .apply { isAccessible = true }.invoke(activity) as AppSettings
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
