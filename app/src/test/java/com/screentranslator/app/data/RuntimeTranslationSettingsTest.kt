package com.screentranslator.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeTranslationSettingsTest {
    private val ai = AppSettings(translationMode = TranslationMode.AI, apiKey = "fake-key", model = "fake-model")

    @Test fun screenResetsRequestsAndMemoryForTranslationOrOcrChanges() {
        listOf(
            ai.copy(translationMode = TranslationMode.FIREFOX), ai.copy(targetLanguage = "繁體中文"),
            ai.copy(workBackground = "Flight simulator"), ai.copy(apiKey = ""),
            ai.copy(baseUrl = "https://example.test/api"), ai.copy(model = "new-model"),
            ai.copy(ocrScript = "latin"),
        ).forEach { updated ->
            assertEquals(ScreenSettingsChange(false, true, true), ScreenSettingsChange.between(ai, updated, false))
        }
        assertEquals(ScreenSettingsChange(true, true, true), ScreenSettingsChange.between(ai, ai.copy(region = "bottom"), false))
    }

    @Test fun scopeBindingAndDelayDoNotInvalidateAnExistingPage() {
        assertEquals(ScreenSettingsChange(false, false, false), ScreenSettingsChange.between(ai,
            ai.copy(captureAppPackage = "example.test", stableDelayMs = 1000L), false))
        val autoChange = ScreenSettingsChange.between(ai, ai.copy(autoTranslate = false), false)
        assertTrue(autoChange.resetTranslation)
        assertFalse(autoChange.resetCache)
    }

    @Test fun unusedCloudFieldsDoNotInvalidateOfflineResults() {
        val offline = ai.copy(translationMode = TranslationMode.FIREFOX)
        val updated = offline.copy(apiKey = "", model = "new-model", workBackground = "game")
        assertEquals(ScreenSettingsChange(false, false, false), ScreenSettingsChange.between(offline, updated, false))
    }

    @Test fun completedModelInstallEnablesExistingHunyuanConfiguration() {
        val settings = AppSettings(translationMode = TranslationMode.HUNYUAN)
        val missing = translationConfigurationIssue(settings, { error("Not AI") }, { false })
        val installed = translationConfigurationIssue(settings, { error("Not AI") }, { true })
        assertNotNull(missing)
        assertNull(installed)
        val change = ScreenSettingsChange.between(settings, settings, missing != installed)
        assertTrue(change.resetTranslation)
        assertTrue(change.resetCache)
    }

    @Test fun localAiValidationRejectsMissingOrMalformedCredentialsWithoutSendingRequests() {
        val client = DeepSeekClient()
        assertNull(client.configurationIssue(ai))
        assertNotNull(client.configurationIssue(ai.copy(apiKey = "")))
        assertNotNull(client.configurationIssue(ai.copy(apiKey = "with spaces")))
        assertNotNull(client.configurationIssue(ai.copy(baseUrl = "http://example.test")))
        assertNotNull(client.configurationIssue(ai.copy(model = "bad\nmodel")))
        assertNotNull(client.configurationIssue(ai.copy(targetLanguage = "")))
    }
}
