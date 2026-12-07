package com.screentranslator.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationSessionOwnerTest {
    @Test fun switchStopsTheOldSourceBeforeTheNewOneOpens() {
        val owner = TranslationSessionOwner()
        val screen = Any()
        val voice = Any()
        val events = mutableListOf<String>()
        owner.takeOver(screen) { events += "close screen" }
        owner.takeOver(screen) { error("The same service can switch its own source") }
        events += "open app capture"
        owner.takeOver(voice) { events += "close voice" }
        events += "open audio"
        assertFalse(owner.release(screen))
        owner.takeOver(screen) { events += "close screen again" }
        events += "open full capture"
        assertTrue(owner.release(screen))
        assertEquals(listOf("open app capture", "close screen", "open audio", "close voice", "open full capture"), events)
    }
}
