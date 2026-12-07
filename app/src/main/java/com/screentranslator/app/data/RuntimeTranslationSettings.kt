package com.screentranslator.app.data

/** Only the settings actually consumed by the selected translator belong to a request. */
internal fun AppSettings.translationRequestSettings(): AppSettings = AppSettings(
    targetLanguage = targetLanguage,
    translationMode = translationMode,
    baseUrl = if (requiresApiCredentials) baseUrl else "",
    apiKey = if (requiresApiCredentials) apiKey else "",
    model = if (requiresApiCredentials) model else "",
    workBackground = if (requiresApiCredentials) workBackground else "",
)

internal data class ScreenSettingsChange(
    val regionChanged: Boolean,
    val resetTranslation: Boolean,
    val resetCache: Boolean,
) {
    companion object {
        fun between(before: AppSettings, after: AppSettings, availabilityChanged: Boolean): ScreenSettingsChange {
            val regionChanged = before.region != after.region
            val resetCache = regionChanged || before.ocrScript != after.ocrScript ||
                before.translationRequestSettings() != after.translationRequestSettings() || availabilityChanged
            return ScreenSettingsChange(regionChanged, resetCache || before.autoTranslate != after.autoTranslate, resetCache)
        }
    }
}

internal fun translationConfigurationIssue(
    settings: AppSettings,
    aiIssue: (AppSettings) -> String?,
    hunyuanReady: () -> Boolean,
): String? = when (settings.translationMode) {
    TranslationMode.AI -> aiIssue(settings)
    TranslationMode.FIREFOX -> if (settings.translationMode.supportsTarget(LanguageCatalog.tagFor(settings.targetLanguage))) null
        else "轻量离线支持译为中文，请切换译文语言。"
    TranslationMode.HUNYUAN -> when {
        !settings.translationMode.supportsTarget(LanguageCatalog.tagFor(settings.targetLanguage)) -> "请选择混元支持的译文语言。"
        !hunyuanReady() -> "请在「服务」准备混元离线模型。"
        else -> null
    }
}
