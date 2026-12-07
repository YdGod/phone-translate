package com.screentranslator.app.voice

import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.LanguageCatalog
import com.screentranslator.app.data.TranslationMode
import com.screentranslator.app.data.translationConfigurationIssue
import com.screentranslator.app.data.translationRequestSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal data class VoiceTranslationSettings(
    val target: String,
    val translation: AppSettings? = null,
    val issue: String? = null,
) {
    companion object {
        fun resolve(language: SpeechLanguage, settings: AppSettings, aiIssue: (AppSettings) -> String?,
                    hunyuanReady: () -> Boolean): VoiceTranslationSettings {
            val target = LanguageCatalog.tagFor(settings.targetLanguage)
            if (target == language.code) return VoiceTranslationSettings(target)
            val issue = if (settings.translationMode == TranslationMode.FIREFOX &&
                language != SpeechLanguage.EN && language != SpeechLanguage.JA) {
                "轻量离线仅支持英语、日语译为中文，请选择 AI 翻译或混元。"
            } else translationConfigurationIssue(settings, aiIssue, hunyuanReady)
            return VoiceTranslationSettings(target, if (issue == null) settings.translationRequestSettings() else null, issue)
        }
    }
}

/** Main-thread replacement of just the translation/presentation branch, not audio capture. */
internal class LiveVoiceTranslation(
    private val scope: CoroutineScope,
    private val resetPresentation: () -> Unit,
    private val run: suspend CoroutineScope.(VoiceTranslationSettings) -> Unit,
) {
    private var worker: Job? = null
    var settings: VoiceTranslationSettings? = null
        private set

    fun replace(updated: VoiceTranslationSettings) {
        if (settings == updated) return
        worker?.cancel()
        if (settings != null) resetPresentation()
        settings = updated
        worker = scope.launch { run(updated) }
    }

    fun cancel() {
        worker?.cancel()
        worker = null
        settings = null
    }
}
