package com.screentranslator.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSoundWindowTest {
    @Test fun quietFramesDoNotExtendTheLastAudibleWindow() {
        val sound = VoiceSoundWindow()
        sound.observe(ShortArray(1_600), 1_600, 0L)
        assertNull(sound.activeAt(0L))

        sound.observe(ShortArray(1_600) { -1_000 }, 1_600, 200L)
        val window = sound.activeAt(200L)
        val isolatedClick = ShortArray(1_600).apply { this[0] = Short.MAX_VALUE }
        sound.observe(isolatedClick, isolatedClick.size, 1_200L)

        assertEquals(window, sound.activeAt(200L + VoiceSubtitleSilenceMillis - 1L))
        assertNull(sound.activeAt(200L + VoiceSubtitleSilenceMillis))
    }

    @Test fun speechAfterSilenceCannotReviveEarlierTranslations() {
        val sound = VoiceSoundWindow()
        val speech = ShortArray(1_600) { 900 }
        sound.observe(speech, speech.size, 0L)
        val first = sound.activeAt(0L)
        sound.observe(speech, speech.size, 1_000L)
        assertEquals(first, sound.activeAt(2_000L))

        sound.observe(speech, speech.size, 1_000L + VoiceSubtitleSilenceMillis)
        assertNotEquals(first, sound.activeAt(1_000L + VoiceSubtitleSilenceMillis))
    }

    @Test fun sessionWithoutFramesTimesOutTenMinutesAfterRecordingStarts() {
        val sound = VoiceSoundWindow()
        val startedAt = 10_000L

        assertFalse(sound.shouldStopSession(startedAt + 599_999L, startedAt))
        assertTrue(sound.shouldStopSession(startedAt + 600_000L, startedAt))
    }

    @Test fun audibleFrameRestartsTimeoutAndQuietFramesAndAnIsolatedClickDoNot() {
        val sound = VoiceSoundWindow()
        val startedAt = 25_000L
        val audibleAt = startedAt + 150_000L
        val speech = ShortArray(1_600) { 900 }
        sound.observe(speech, speech.size, audibleAt)

        assertFalse(sound.shouldStopSession(startedAt + 600_000L, startedAt))

        val quiet = ShortArray(1_600)
        sound.observe(quiet, quiet.size, audibleAt + 599_998L)
        val isolatedClick = ShortArray(1_600).apply { this[0] = Short.MAX_VALUE }
        sound.observe(isolatedClick, isolatedClick.size, audibleAt + 599_999L)

        assertFalse(sound.shouldStopSession(audibleAt + 599_999L, startedAt))
        assertTrue(sound.shouldStopSession(audibleAt + 600_000L, startedAt))
    }
}
