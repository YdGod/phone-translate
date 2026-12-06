package com.screentranslator.app.data

import android.content.Context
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
    private val preferences = context.applicationContext
        .getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)

    var blackPanelEmbedding: Boolean
        get() = preferences.getBoolean("black_panel_embedding", false)
        set(enabled) { preferences.edit().putBoolean("black_panel_embedding", enabled).apply() }

    var captureRegion: String
        get() = preferences.getString("region", "full").orEmpty()
        set(region) { preferences.edit().putString("region", region).apply() }

    var captureAppPackage: String?
        get() = preferences.getString(CAPTURE_APP_PACKAGE, null)?.takeIf(String::isNotBlank)
        set(packageName) { preferences.edit().putString(CAPTURE_APP_PACKAGE, packageName?.takeIf(String::isNotBlank)).apply() }

    fun setAutoTranslate(enabled: Boolean) {
        preferences.edit().putBoolean("auto_translate", enabled).apply()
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

    fun save(settings: AppSettings) {
        // Encrypt first, so a Keystore error cannot leave a half-written settings record.
        val encrypted = if (settings.requiresApiCredentials) try {
            if (settings.apiKey.isBlank()) "" else encrypt(settings.apiKey.trim())
        } catch (_: Exception) {
            throw IllegalStateException("无法安全保存 API Key，请检查设备锁屏设置后重试。")
        } else null
        val saved = preferences.edit()
            .apply {
                if (encrypted != null) {
                    putString("base_url", settings.baseUrl.trim())
                    putString("api_key_encrypted", encrypted)
                    putString("model", settings.model.trim())
                }
            }
            .putString("target_language", settings.targetLanguage.trim())
            .putString("translation_mode", settings.translationMode.name)
            .putString("source_ocr_script", settings.ocrScript)
            .putBoolean("auto_translate", settings.autoTranslate)
            .putLong("stable_delay_ms", settings.stableDelayMs.coerceIn(350L, 3000L))
            .putString("region", settings.region)
            .putString(CAPTURE_APP_PACKAGE, settings.captureAppPackage?.takeIf(String::isNotBlank))
            .putString(WORK_BACKGROUND, normalizeWorkBackground(settings.workBackground).takeIf { it.isNotEmpty() })
            .commit()
        if (!saved) throw IllegalStateException("保存失败，请检查设备存储空间后重试。")
        credentialReadFailed = false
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

    private companion object {
        const val CAPTURE_APP_PACKAGE = "capture_app_package"
        const val WORK_BACKGROUND = "work_background"
        const val KEY_ALIAS = "screen_translator_api_key_v1"
        val keyLock = Any()
    }
}
