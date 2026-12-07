package com.screentranslator.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.media.projection.MediaProjectionManager
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Button
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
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
import org.robolectric.shadows.ShadowActivity.IntentForResult
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowSettings

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class MainAppearanceTest {
    @Before fun setup() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().clear().putBoolean("onboarding_seen", true).commit()
        app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun navigatingPagesKeepsAutomaticallySavedConnectionAndReadingSettingsWithoutStartingServices() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            field<EditText>(activity, "endpoint").setText("https://example.com/v1")
            field<EditText>(activity, "model").setText("auto-saved-model")
            field<Spinner>(activity, "language").setSelection(3)
            field<Spinner>(activity, "sourceLanguage").setSelection(4)
            field<Switch>(activity, "automatic").isChecked = false
            val before = collect(activity)
            for (page in listOf(1, 2, 0)) {
                showPage(activity, page)
                assertEquals(before, collect(activity))
                assertNotNull(field<EditText>(activity, "secret").transformationMethod)
                assertEquals(before, SettingsRepository(activity).load())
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

    @Test fun navigationExposesConnectionWithoutManualSave() {
        RuntimeEnvironment.getApplication().getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
            .edit().putString("translation_mode", "AI").commit()
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            showPage(activity, 1)
            assertFalse(buttons(activity).any { it.text.toString() == "保存设置" })
            assertTrue(visibleThroughParents(field<View>(activity, "endpoint")))
            assertFalse(visibleThroughParents(field<View>(activity, "language")))
            showPage(activity, 0)
            assertFalse(buttons(activity).any { it.text.toString() == "保存设置" })
            assertTrue(visibleThroughParents(field<View>(activity, "language")))
            assertFalse(visibleThroughParents(field<View>(activity, "endpoint")))
        }
    }

    @Test fun choosingFullScreenKeepsTheSavedCropWithoutOpeningASystemPicker() {
        val app = RuntimeEnvironment.getApplication()
        val packageName = "com.example.mangareader"
        val repository = SettingsRepository(app)
        val crop = NormalizedCaptureRegion(.16f, .18f, .82f, .79f).encode()
        repository.captureRegion = crop
        repository.captureAppPackage = packageName

        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            buttons(activity).single { it.contentDescription == "更多页面" }.performClick()
            val picker = buttons(activity).single { it.text.toString() == "全屏模式" }
            picker.performClick()
            shadowOf(ShadowAlertDialog.getLatestAlertDialog()).clickOnItem(0)
            assertEquals("全屏模式", picker.text.toString())
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            repository.save(collect(activity))
            assertNull(repository.load().captureAppPackage)
            assertEquals(crop, repository.captureRegion)
        }
    }

    @Test @Suppress("DEPRECATION") fun cancellingTheSystemAppPickerKeepsTheSavedTargetAndDoesNotStartCapture() = withCapturePermissions {
        val app = RuntimeEnvironment.getApplication()
        val repository = SettingsRepository(app)
        repository.captureAppPackage = "example.previous"
        val intent = Intent(app, MainActivity::class.java).setAction(MainActivity.ACTION_REQUEST_APP_CAPTURE)
        Robolectric.buildActivity(MainActivity::class.java, intent).use { controller ->
            val activity = controller.setup().get()
            val picker = awaitCapturePicker(activity)
            assertEquals("example.previous", repository.captureAppPackage)
            shadowOf(activity).receiveResult(picker.intent, Activity.RESULT_CANCELED, null)
            assertEquals("example.previous", repository.captureAppPackage)
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
        }
    }

    @Test fun enabledAccessibilityWaitsForTheServiceWithoutAskingAgain() {
        val app = RuntimeEnvironment.getApplication()
        val component = android.content.ComponentName(app, ScreenAccessService::class.java)
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            "com.example/.OtherService:${component.flattenToShortString()}")
        ShadowSettings.setCanDrawOverlays(true)
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().putBoolean("notification_requested", true).commit()
        try {
            Robolectric.buildActivity(MainActivity::class.java).use { controller ->
                val activity = controller.setup().get()
                buttons(activity).single { it.text.toString() == "全屏翻译" }.performClick()
                shadowOf(Looper.getMainLooper()).idle()
                assertTrue(field<TextView>(activity, "sessionStatus").text.contains("已授权"))
                assertNull(ShadowAlertDialog.getLatestAlertDialog())
                assertNull(shadowOf(activity).nextStartedActivity)
                assertTrue(shadowOf(activity).allStartedServices.isEmpty())
                val service = Robolectric.buildService(ScreenAccessService::class.java).create()
                try {
                    ScreenAccessService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service.get())
                    shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1250))
                    assertEquals(TranslationService.ACTION_START, shadowOf(activity).allStartedServices.single().action)
                } finally {
                    service.destroy()
                }
            }
        } finally {
            Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, null)
            ShadowSettings.setCanDrawOverlays(false)
        }
    }

    @Test fun firstFullScreenTapIgnoresThePreviousAppTarget() = withCapturePermissions {
        SettingsRepository(RuntimeEnvironment.getApplication()).captureAppPackage = "example.previous"
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            buttons(activity).single { it.text.toString() == "全屏翻译" }.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            assertEquals(TranslationService.ACTION_START, shadowOf(activity).allStartedServices.single().action)
        }
    }

    @Test @Suppress("DEPRECATION") fun restartingAppModeUsesTheSystemGrantEvenIfTheSetupActivityLostFocus() = withCapturePermissions {
        val app = RuntimeEnvironment.getApplication()
        val repository = SettingsRepository(app)
        repository.captureAppPackage = "example.previous"
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            buttons(activity).single { it.text.toString() == "应用翻译" }.performClick()
            val picker = awaitCapturePicker(activity)
            val pickerPackage = picker.intent.resolveActivity(activity.packageManager)?.packageName ?: picker.intent.component?.packageName
            controller.pause().stop()
            assertFalse(MainActivity.isSettingsVisible)

            val grant = Intent("example.media.projection.grant")
            shadowOf(activity).receiveResult(picker.intent, Activity.RESULT_OK, grant)

            val started = shadowOf(activity).allStartedServices.single()
            assertEquals(TranslationService::class.java.name, started.component?.className)
            assertEquals(TranslationService.ACTION_START_APP, started.action)
            assertEquals(grant.action,
                started.getParcelableExtra(TranslationService.EXTRA_APP_CAPTURE_RESULT, Intent::class.java)?.action)
            assertEquals(pickerPackage, started.getStringExtra(TranslationService.EXTRA_APP_PICKER_PACKAGE))
            assertEquals("example.previous", repository.captureAppPackage)
        }
    }

    @Test fun homepageAppTranslationOpensTheSystemPickerFromFullScreenMode() = withCapturePermissions {
        val repository = SettingsRepository(RuntimeEnvironment.getApplication())
        val crop = NormalizedCaptureRegion(.16f, .18f, .82f, .79f).encode()
        repository.captureRegion = crop
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            assertNull(repository.captureAppPackage)
            val button = buttons(activity).single { it.text.toString() == "应用翻译" }
            assertTrue(visibleThroughParents(button))
            assertTrue(button.isEnabled)
            button.performClick()
            val picker = awaitCapturePicker(activity)
            assertFalse(button.isEnabled)
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())

            val grant = Intent("example.media.projection.grant")
            shadowOf(activity).receiveResult(picker.intent, Activity.RESULT_OK, grant)

            val started = shadowOf(activity).allStartedServices.single()
            assertEquals(TranslationService.ACTION_START_APP, started.action)
            assertEquals(grant.action,
                started.getParcelableExtra(TranslationService.EXTRA_APP_CAPTURE_RESULT, Intent::class.java)?.action)
            assertEquals(crop, repository.captureRegion)
            assertNull(repository.captureAppPackage)
        }
    }

    @Test fun voiceSettingsShowTranslationAndServiceWithoutExposingScreenControls() {
        val app = RuntimeEnvironment.getApplication()
        val repository = SettingsRepository(app)
        val screenSettings = AppSettings(ocrScript = "japanese", autoTranslate = false,
            region = NormalizedCaptureRegion(.16f, .18f, .82f, .79f).encode(),
            captureAppPackage = "example.previous")
        repository.save(screenSettings)
        Robolectric.buildActivity(MainActivity::class.java, voiceSettingsIntent(app, servicePage = true)).use { controller ->
            val activity = controller.setup().windowFocusChanged(true).get()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(visibleThroughParents(field(activity, "offlineCard")))
            assertFalse(visibleThroughParents(buttons(activity).single { it.contentDescription == "更多页面" }))

            buttons(activity).single { it.contentDescription == "翻译页面" }.performClick()
            assertTrue(visibleThroughParents(field(activity, "translationMode")))
            val language = field<Spinner>(activity, "language")
            assertTrue(visibleThroughParents(language))
            for (control in listOf("start", "appTranslation", "voice", "stop", "sourceLanguage", "automatic", "captureAppButton")) {
                assertFalse(control, visibleThroughParents(field(activity, control)))
            }
            language.setSelection(1)
            val back = buttons(activity).single { it.text.toString() == "返回语音翻译" }
            assertTrue(back.performClick())
            awaitCondition("Voice settings should finish with a result") { activity.takeIf { it.isFinishing } }
            assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
            assertEquals(screenSettings.copy(targetLanguage = "繁體中文"), repository.load())
        }
    }

    @Test fun reusingSetupForVoiceIgnoresQueuedScreenRequestsAndAnOldPickerGrant() = withCapturePermissions {
        val app = RuntimeEnvironment.getApplication()
        val repository = SettingsRepository(app)
        repository.captureAppPackage = "example.previous"
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            val appButton = buttons(activity).single { it.text.toString() == "应用翻译" }
            assertTrue(visibleThroughParents(appButton))
            appButton.performClick()
            val picker = awaitCapturePicker(activity)

            controller.newIntent(Intent(MainActivity.ACTION_REQUEST_CAPTURE))
            controller.newIntent(voiceSettingsIntent(app))
            controller.newIntent(Intent(MainActivity.ACTION_REQUEST_APP_CAPTURE))
            shadowOf(activity).receiveResult(picker.intent, Activity.RESULT_OK, Intent("example.stale.grant"))
            shadowOf(Looper.getMainLooper()).idle()

            assertTrue(activity.intent.getBooleanExtra(MainActivity.EXTRA_RETURN_TO_VOICE_SETUP, false))
            assertFalse(visibleThroughParents(appButton))
            assertTrue(visibleThroughParents(field(activity, "language")))
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            assertTrue(shadowOf(activity).allStartedServices.isEmpty())
            assertEquals("example.previous", repository.captureAppPackage)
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

    private fun voiceSettingsIntent(context: Context, servicePage: Boolean = false) = Intent(context, MainActivity::class.java)
        .setAction(MainActivity.ACTION_OPEN_VOICE_SETTINGS)
        .putExtra(MainActivity.EXTRA_RETURN_TO_VOICE_SETUP, true)
        .putExtra(MainActivity.EXTRA_VOICE_SERVICES_PAGE, servicePage)
        .putExtra(MainActivity.EXTRA_VOICE_SOURCE_LANGUAGE, "en")

    private fun buttons(activity: Activity) = descendants(activity.window.decorView).filterIsInstance<Button>()

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }

    private fun awaitCapturePicker(activity: MainActivity): IntentForResult {
        val actual = awaitCondition("Expected the system app-capture picker") {
            shadowOf(activity).nextStartedActivityForResult
        }
        val expected = activity.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()
        assertEquals(expected.component, actual.intent.component)
        return actual
    }

    private fun <T : Any> awaitCondition(message: String, result: () -> T?): T {
        val deadline = System.nanoTime() + 3_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            result()?.let { return it }
            // SettingsRepository commits on Dispatchers.IO.
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        throw AssertionError(message)
    }

    private fun withCapturePermissions(block: () -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val previous = Settings.canDrawOverlays(app)
        ShadowSettings.setCanDrawOverlays(true)
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().putBoolean("notification_requested", true).commit()
        val service = Robolectric.buildService(ScreenAccessService::class.java).create()
        try {
            ScreenAccessService::class.java.getDeclaredMethod("onServiceConnected").apply { isAccessible = true }.invoke(service.get())
            block()
        } finally {
            service.destroy()
            ShadowSettings.setCanDrawOverlays(previous)
        }
    }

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
