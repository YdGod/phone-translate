package com.screentranslator.app.voice

import com.screentranslator.app.data.AppSettings
import com.screentranslator.app.data.TranslationMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveVoiceTranslationTest {
    private val ai = AppSettings(translationMode = TranslationMode.AI, apiKey = "fake-key", model = "fake-model")

    private fun settingsFor(settings: AppSettings, language: SpeechLanguage = SpeechLanguage.EN) =
        VoiceTranslationSettings.resolve(language, settings, { if (it.apiKey.isBlank()) "missing key" else null }, { true })

    @Test fun irrelevantSettingsAndPassthroughDoNotRestartTheTranslator() = runTest {
        val original = settingsFor(ai)
        val updated = settingsFor(ai.copy(region = "bottom", ocrScript = "japanese", autoTranslate = false,
            stableDelayMs = 1200L, captureAppPackage = "example.test"))
        assertEquals(original, updated)
        val offline = ai.copy(translationMode = TranslationMode.FIREFOX)
        assertEquals(settingsFor(offline), settingsFor(offline.copy(apiKey = "", workBackground = "game")))
        assertEquals(settingsFor(ai.copy(targetLanguage = "English")),
            settingsFor(offline.copy(targetLanguage = "English", apiKey = "")))
        assertNotNull(settingsFor(offline, SpeechLanguage.KO).issue)
        assertNull(settingsFor(offline.copy(targetLanguage = "한국어"), SpeechLanguage.KO).issue)

        var starts = 0
        var clears = 0
        val controller = LiveVoiceTranslation(backgroundScope, { clears++ }) { starts++; awaitCancellation() }
        controller.replace(original)
        runCurrent()
        controller.replace(updated)
        runCurrent()
        assertEquals(1, starts)
        assertEquals(0, clears)
    }

    @Test fun keyDeletionCancelsPendingPagesAndRecoveryLeavesCaptureRunning() = runTest {
        val valid = settingsFor(ai)
        val missing = settingsFor(ai.copy(apiKey = ""))
        val recovered = settingsFor(ai.copy(apiKey = "new-fake-key", targetLanguage = "繁體中文"))
        val releaseOldTranslation = CompletableDeferred<Unit>()
        val releaseOldPage = CompletableDeferred<Unit>()
        val starts = mutableListOf<VoiceTranslationSettings>()
        val shown = mutableListOf<String>()
        var captureStarts = 0
        val capture = backgroundScope.launch { captureStarts++; awaitCancellation() }
        val controller = LiveVoiceTranslation(backgroundScope, { shown.clear() }) { config ->
            starts += config
            if (config == valid) {
                shown += "visible old page"
                launch {
                    releaseOldPage.await()
                    shown += "queued old page"
                }
                // Simulate native work taking time to return even after the job is cancelled.
                withContext(NonCancellable) { releaseOldTranslation.await() }
                ensureActive()
                shown += "late old translation"
            } else {
                shown += if (config.issue != null) "original speech" else "new translation"
            }
        }

        controller.replace(valid)
        runCurrent()
        assertEquals(listOf("visible old page"), shown)
        controller.replace(missing)
        assertTrue(shown.isEmpty())
        runCurrent()
        assertNull(missing.translation)
        assertEquals(listOf("original speech"), shown)
        controller.replace(recovered)
        releaseOldTranslation.complete(Unit)
        releaseOldPage.complete(Unit)
        runCurrent()
        assertEquals(listOf(valid, missing, recovered), starts)
        assertEquals(listOf("new translation"), shown)
        assertTrue(capture.isActive)
        assertEquals(1, captureStarts)
    }
}
