package com.screentranslator.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.text.method.PasswordTransformationMethod
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.TranslationMode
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
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class SettingsAutoSaveTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val repository get() = SettingsRepository(app)

    @Before fun reset() {
        app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("app_flow", Context.MODE_PRIVATE).edit().clear().putBoolean("onboarding_seen", true).commit()
    }

    @Test fun firstLayoutDoesNotWriteAnySettingsAndManualSaveOrRevealActionsAreAbsent() {
        val preferences = app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
        preferences.edit().putString("translation_mode", "AI").putString("model", "initial-model")
            .putString("source_ocr_script", "japanese").putLong("stable_delay_ms", 2000L).commit()
        val original = preferences.all.toMap()
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            settle()
            val texts = descendants(activity.window.decorView).filterIsInstance<TextView>().map { it.text.toString() }.toList()
            assertFalse(texts.any { it == "保存设置" || it == "保存并返回" || it == "显示密钥" || it == "隐藏密钥" })
            val key = field<EditText>(activity, "secret")
            assertTrue(key.transformationMethod is PasswordTransformationMethod)
            assertFalse(key.isSaveEnabled)
            assertEquals(original, preferences.all)
        }
        assertEquals(original, preferences.all)
    }

    @Test fun editedTextSurvivesSwitchingOfflineImmediatelyAndLeavingBeforeDebounce() {
        repository.save(AppSettings(translationMode = TranslationMode.AI))
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            field<EditText>(activity, "endpoint").setText("https://example.invalid/v1")
            field<EditText>(activity, "model").setText("test-model")
            field<Spinner>(activity, "translationMode").setSelection(TranslationMode.FIREFOX.ordinal)
            field<EditText>(activity, "workBackground").setText("测试背景")
            controller.pause().stop()
        }
        val saved = repository.load()
        assertEquals(TranslationMode.FIREFOX, saved.translationMode)
        assertEquals("test-model", saved.model)
        assertEquals("https://example.invalid/v1", saved.baseUrl)
        assertEquals("测试背景", saved.workBackground)
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            field<Spinner>(activity, "translationMode").setSelection(TranslationMode.AI.ordinal)
            settle()
            assertEquals("test-model", field<EditText>(activity, "model").text.toString())
        }
        assertEquals(TranslationMode.AI, repository.load().translationMode)
    }

    @Test fun changesPersistWithoutNavigationAndUnrelatedExternalRegionIsNotOverwritten() {
        Robolectric.buildActivity(MainActivity::class.java).use { controller ->
            val activity = controller.setup().get()
            field<EditText>(activity, "model").setText("debounced-model")
            settle()
            assertEquals("debounced-model", repository.load().model)
            repository.captureRegion = "bottom"
            field<Switch>(activity, "automatic").isChecked = false
            assertFalse(repository.load().autoTranslate)
            assertEquals("bottom", repository.captureRegion)
            controller.pause().stop().start().resume().visible()
            settle()
            assertEquals("画面下部", field<Spinner>(activity, "region").selectedItem)
            assertFalse(field<Switch>(activity, "automatic").isChecked)
        }
        assertEquals("bottom", repository.captureRegion)
    }

    @Test fun returningFromVoiceSettingsFlushesIncompleteDraftWithoutWritingHiddenScreenControls() {
        repository.save(AppSettings(ocrScript = "japanese", autoTranslate = false, region = "center"))
        val intent = Intent(app, MainActivity::class.java).putExtra(MainActivity.EXTRA_RETURN_TO_VOICE_SETUP, true)
        Robolectric.buildActivity(MainActivity::class.java, intent).use { controller ->
            val activity = controller.setup().get()
            field<EditText>(activity, "endpoint").setText("incomplete")
            field<Spinner>(activity, "translationMode").setSelection(TranslationMode.AI.ordinal)
            repository.captureRegion = "bottom"
            descendants(activity.window.decorView).filterIsInstance<Button>().single { it.text == "返回语音翻译" }.performClick()
            assertTrue(activity.isFinishing)
            assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
            assertEquals("incomplete", repository.load().baseUrl)
            assertEquals("japanese", repository.load().ocrScript)
            assertFalse(repository.load().autoTranslate)
            assertEquals("bottom", repository.captureRegion)
        }
    }

    @Test fun updatingUnrelatedFieldsDoesNotTouchAnUnreadableEncryptedCredential() {
        val preferences = app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
        val encryptedFixture = "invalid-encrypted-fixture"
        preferences.edit().putString("api_key_encrypted", encryptedFixture).putString("translation_mode", "AI").commit()
        val repo = repository
        val baseline = repo.load()
        assertTrue(repo.credentialReadFailed)
        repo.saveChanges(baseline.copy(model = "new-model", translationMode = TranslationMode.FIREFOX), baseline)
        assertEquals(encryptedFixture, preferences.getString("api_key_encrypted", null))
        assertEquals("new-model", repo.load().model)
    }

    private fun settle() {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(650))
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(activity: MainActivity, name: String): T = MainActivity::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(activity) as T

    private fun descendants(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
    }
}
