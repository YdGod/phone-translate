package com.screentranslator.app.data

data class AppSettings(
    val baseUrl: String = "https://api.deepseek.com",
    val apiKey: String = "",
    val model: String = "",
    val targetLanguage: String = "简体中文",
    val ocrScript: String = "auto",
    val autoTranslate: Boolean = true,
    val stableDelayMs: Long = 650L,
    val region: String = "full",
) {
    // Keep the data class convenient without exposing a credential in accidental debug output.
    override fun toString(): String = "AppSettings(apiKey=<redacted>, modelConfigured=${model.isNotBlank()}, autoTranslate=$autoTranslate)"
}

data class ModelInfo(val id: String, val name: String = id)
