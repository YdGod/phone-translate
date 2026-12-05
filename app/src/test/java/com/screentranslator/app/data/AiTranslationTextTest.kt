package com.screentranslator.app.data

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AiTranslationTextTest {
    @Test fun androidDecodesNamedEntitiesBeyondTheCommonPlainTextCases() {
        assertEquals("Café — déjà vu", AiTranslationText.plainText("<p>Caf&eacute; &mdash; d&eacute;j&agrave; vu</p>"))
    }
}
