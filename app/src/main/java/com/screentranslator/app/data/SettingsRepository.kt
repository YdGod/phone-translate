package com.screentranslator.app.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Settings are private to the app; only the encrypted credential is persisted. */
class SettingsRepository(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)

    var blackPanelEmbedding: Boolean
        get() = preferences.getBoolean("black_panel_embedding", false)
        set(enabled) = synchronized(settingsLock) {
            if (enabled != blackPanelEmbedding) publish(preferences.edit().putBoolean("black_panel_embedding", enabled))
        }

    var captureRegion: String
        get() = preferences.getString("region", "full").orEmpty()
        set(region) = synchronized(settingsLock) {
            if (region != captureRegion) publish(preferences.edit().putString("region", region))
        }

    var captureAppPackage: String?
        get() = preferences.getString(CAPTURE_APP_PACKAGE, null)?.takeIf(String::isNotBlank)
        set(packageName) = synchronized(settingsLock) {
            val normalized = packageName?.takeIf(String::isNotBlank)
            if (normalized != captureAppPackage) publish(preferences.edit().putString(CAPTURE_APP_PACKAGE, normalized))
        }

    fun setAutoTranslate(enabled: Boolean) {
        synchronized(settingsLock) {
            if (enabled != preferences.getBoolean("auto_translate", true)) publish(preferences.edit().putBoolean("auto_translate", enabled))
        }
    }

    private fun publish(editor: SharedPreferences.Editor) {
        // apply() updates the in-process snapshot atomically before announcing the change.
        editor.apply()
        notifyChanged()
    }

    private fun notifyChanged() {
        // Never include a settings snapshot or credentials in the broadcast.
        app.sendBroadcast(Intent(ACTION_SETTINGS_CHANGED).setPackage(app.packageName))
    }

    /** A missing/invalidated device key requires the user to enter their API key again. */
    var credentialReadFailed: Boolean = false
        private set

    fun load(): AppSettings {
        credentialReadFailed = false
        val encrypted = preferences.getString("api_key_encrypted", "").orEmpty()
        val apiKey = if (encrypted.isBlank()) "" else try {
            decrypt(encrypted)
        } catch (_: Exception) {
            credentialReadFailed = true
            ""
        }
        val savedMode = preferences.getString("translation_mode", null)
        val mode = when (savedMode) {
            "OFFLINE" -> TranslationMode.FIREFOX
            null -> if (preferences.contains("model")) TranslationMode.AI else TranslationMode.FIREFOX
            else -> TranslationMode.entries.firstOrNull { it.name == savedMode } ?: TranslationMode.FIREFOX
        }
        return AppSettings(
            baseUrl = preferences.getString("base_url", "https://api.deepseek.com").orEmpty(),
            apiKey = apiKey,
            model = preferences.getString("model", "").orEmpty(),
            targetLanguage = preferences.getString("target_language", "简体中文").orEmpty(),
            // Ignore the retired ocr_script preference when upgrading to the new selector.
            ocrScript = preferences.getString("source_ocr_script", "auto")
                ?.takeIf { it in LanguageCatalog.sourceScripts } ?: "auto",
            autoTranslate = preferences.getBoolean("auto_translate", true),
            stableDelayMs = preferences.getLong("stable_delay_ms", 650L).coerceIn(350L, 3000L),
            region = captureRegion,
            translationMode = mode,
            captureAppPackage = captureAppPackage,
            workBackground = normalizeWorkBackground(preferences.getString(WORK_BACKGROUND, null).orEmpty()),
        )
    }

    /** Full replacement for callers supplying a complete configuration. Offline saves preserve AI credentials. */
    fun save(settings: AppSettings) = synchronized(settingsLock) {
        val previous = load()
        val update = if (settings.requiresApiCredentials) settings else settings.copy(
            baseUrl = previous.baseUrl, apiKey = previous.apiKey, model = previous.model,
        )
        saveFields(update, previous, includeCaptureApp = true,
            forceMode = !preferences.contains("translation_mode"))
    }

    /** Persist only fields edited in this UI visit; never replace newer floating-menu or session state. */
    fun saveChanges(settings: AppSettings, baseline: AppSettings) = synchronized(settingsLock) {
        saveFields(settings, baseline, includeCaptureApp = false)
    }

    private fun saveFields(settings: AppSettings, baseline: AppSettings, includeCaptureApp: Boolean, forceMode: Boolean = false) {
        val editor = preferences.edit()
        var changed = false
        fun string(key: String, next: String?, original: String?, default: String? = null) {
            if (next != original && next != preferences.getString(key, default)) {
                editor.putString(key, next)
                changed = true
            }
        }
        string("base_url", settings.baseUrl.trim(), baseline.baseUrl.trim(), "https://api.deepseek.com")
        string("model", settings.model.trim(), baseline.model.trim(), "")
        val keyChanged = settings.apiKey.trim() != baseline.apiKey.trim()
        if (keyChanged) {
            // Encrypt first, so no other field is committed when secure storage fails.
            val next = try {
                if (settings.apiKey.isBlank()) "" else encrypt(settings.apiKey.trim())
            } catch (_: Exception) {
                throw IllegalStateException("无法安全保存 API Key，请检查设备锁屏设置后重试。")
            }
            editor.putString("api_key_encrypted", next)
            changed = true
        }
        string("target_language", settings.targetLanguage.trim(), baseline.targetLanguage.trim(), "简体中文")
        if (settings.translationMode != baseline.translationMode || forceMode) {
            if (preferences.getString("translation_mode", null) != settings.translationMode.name) {
                editor.putString("translation_mode", settings.translationMode.name)
                changed = true
            }
        }
        // A model field can be authored while offline; make the legacy untagged-mode migration unambiguous.
        if (changed && !preferences.contains("translation_mode")) {
            val legacyMode = if (preferences.contains("model")) TranslationMode.AI else TranslationMode.FIREFOX
            editor.putString("translation_mode", (if (settings.translationMode != baseline.translationMode || forceMode)
                settings.translationMode else legacyMode).name)
        }
        string("source_ocr_script", settings.ocrScript, baseline.ocrScript, "auto")
        if (settings.autoTranslate != baseline.autoTranslate && settings.autoTranslate != preferences.getBoolean("auto_translate", true)) {
            editor.putBoolean("auto_translate", settings.autoTranslate)
            changed = true
        }
        val delay = settings.stableDelayMs.coerceIn(350L, 3000L)
        if (delay != baseline.stableDelayMs && delay != preferences.getLong("stable_delay_ms", 650L)) {
            editor.putLong("stable_delay_ms", delay)
            changed = true
        }
        string("region", settings.region, baseline.region, "full")
        if (includeCaptureApp) string(CAPTURE_APP_PACKAGE, settings.captureAppPackage?.takeIf(String::isNotBlank),
            baseline.captureAppPackage?.takeIf(String::isNotBlank))
        string(WORK_BACKGROUND, normalizeWorkBackground(settings.workBackground).takeIf(String::isNotEmpty),
            normalizeWorkBackground(baseline.workBackground).takeIf(String::isNotEmpty))
        if (!changed) return
        if (!editor.commit()) throw IllegalStateException("保存失败，请检查设备存储空间后重试。")
        if (keyChanged) credentialReadFailed = false
        notifyChanged()
    }

    private fun encrypt(value: String): String = synchronized(keyLock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val payload = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + "." +
            Base64.encodeToString(payload, Base64.NO_WRAP)
    }

    private fun decrypt(value: String): String = synchronized(keyLock) {
        val parts = value.split('.', limit = 2)
        require(parts.size == 2)
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val key = store.getKey(KEY_ALIAS, null) as? SecretKey
            ?: throw IllegalStateException("Device key is unavailable")
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, Base64.decode(parts[0], Base64.NO_WRAP)))
        String(cipher.doFinal(Base64.decode(parts[1], Base64.NO_WRAP)), Charsets.UTF_8)
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }.generateKey()
    }

    companion object {
        const val ACTION_SETTINGS_CHANGED = "com.screentranslator.app.SETTINGS_CHANGED"
        private const val CAPTURE_APP_PACKAGE = "capture_app_package"
        private const val WORK_BACKGROUND = "work_background"
        private const val KEY_ALIAS = "screen_translator_api_key_v1"
        private val keyLock = Any()
        private val settingsLock = Any()
    }
}
