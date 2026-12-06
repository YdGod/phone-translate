package com.screentranslator.app.data

import com.screentranslator.app.core.NormalizedCaptureRegion

internal val captureRegionPresets = mapOf(
    "full" to "整幅画面",
    "center" to "画面中部",
    "bottom" to "画面下部",
)

internal fun captureRegionLabel(region: String): String = captureRegionPresets[region]
    ?: if (NormalizedCaptureRegion.decode(region) != null) "自定义区域" else captureRegionPresets.getValue("full")

internal const val WORK_BACKGROUND_LIMIT = 500

private val backgroundGrapheme = Regex("\\X")

/** Count Unicode code points, but preserve the full grapheme at a truncation boundary. */
internal fun limitWorkBackground(text: String, maxCharacters: Int = WORK_BACKGROUND_LIMIT): String {
    if (maxCharacters <= 0) return ""
    if (text.codePointCount(0, text.length) <= maxCharacters) return text
    var end = 0
    var remaining = maxCharacters
    for (match in backgroundGrapheme.findAll(text)) {
        val next = match.range.last + 1
        val length = text.codePointCount(end, next)
        if (length > remaining) break
        end = next
        remaining -= length
    }
    return text.substring(0, end)
}

internal fun normalizeWorkBackground(text: String): String = limitWorkBackground(text.trim())

enum class TranslationMode(val label: String) {
    AI("AI 翻译"), FIREFOX("轻量离线 · Firefox"), HUNYUAN("直译离线 · 混元");

    fun supportsTarget(tag: String): Boolean = when (this) {
        AI -> true
        FIREFOX -> tag == "zh-Hans" || tag == "zh-Hant"
        HUNYUAN -> tag in hunyuanTargets
    }

    private companion object {
        val hunyuanTargets = setOf("zh-Hans", "zh-Hant", "en", "ja", "ko", "fr", "de", "es", "it", "pt", "nl",
            "pl", "tr", "vi", "id", "th", "ru", "uk", "ar", "fa", "he", "hi")
    }
}

data class AppSettings(
    val baseUrl: String = "https://api.deepseek.com",
    val apiKey: String = "",
    val model: String = "",
    val targetLanguage: String = "简体中文",
    val ocrScript: String = "auto",
    val autoTranslate: Boolean = true,
    val stableDelayMs: Long = 650L,
    val region: String = "full",
    val translationMode: TranslationMode = TranslationMode.FIREFOX,
    val captureAppPackage: String? = null,
    val workBackground: String = "",
) {
    val requiresApiCredentials: Boolean get() = translationMode == TranslationMode.AI

    // Keep the data class convenient without exposing a credential in accidental debug output.
    override fun toString(): String = "AppSettings(apiKey=<redacted>, modelConfigured=${model.isNotBlank()}, autoTranslate=$autoTranslate)"
}

data class ModelInfo(val id: String, val name: String = id)
