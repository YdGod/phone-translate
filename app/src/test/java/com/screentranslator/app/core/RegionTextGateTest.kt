package com.screentranslator.app.core

import com.screentranslator.app.core.RegionTextGate.Change
import org.junit.Assert.assertEquals
import org.junit.Test

class RegionTextGateTest {
    @Test fun ignoresWhitespaceAndOcrBlockLayoutWhileContentRemainsTheSame() {
        val gate = RegionTextGate()

        assertEquals(Change.CHANGED, gate.observe(listOf("Ｌｅａｖｅ　ａｔ ７！")))
        assertEquals(Change.SAME, gate.observe(listOf(" Leave\n", "\tat 7! ")))
        assertEquals(Change.SAME, gate.observe(listOf("Leave at\u00a07!")))
    }

    @Test fun ignoresSegmentationInsideChineseAndJapaneseText() {
        val gate = RegionTextGate()

        assertEquals(Change.CHANGED, gate.observe(listOf("火車要出發了。")))
        assertEquals(Change.SAME, gate.observe(listOf("火車", "要出發了。")))
        assertEquals(Change.CHANGED, gate.observe(listOf("電車が出発します。")))
        assertEquals(Change.SAME, gate.observe(listOf("電車 が\n出発 します。")))
    }

    @Test fun confirmsSmallMeaningfulChangesAndAcceptsUnrelatedTextImmediately() {
        val gate = RegionTextGate()

        assertEquals(Change.CHANGED, gate.observe(listOf("Meet at 7!")))
        assertEquals(Change.SAME, gate.observe(listOf("Meet at 8!")))
        assertEquals(Change.CHANGED, gate.observe(listOf("Meet at 8!")))
        assertEquals(Change.SAME, gate.observe(listOf("Meet at 8?")))
        assertEquals(Change.CHANGED, gate.observe(listOf("Meet at 8?")))
        assertEquals(Change.CHANGED, gate.observe(listOf("Do not meet at 8?")))
        assertEquals(Change.CHANGED, gate.observe(listOf("Keep apart")))
        assertEquals(Change.SAME, gate.observe(listOf("Keep a part")))
        assertEquals(Change.CHANGED, gate.observe(listOf("Keep a part")))
    }

    @Test fun retainsTheSameSubtitleWhenOcrMissesAWordForOneFrame() {
        val gate = RegionTextGate()
        val full = listOf("I can't remember his name.")
        val partial = listOf("can't remember his name.")

        assertEquals(Change.CHANGED, gate.observe(full))
        assertEquals(Change.SAME, gate.observe(partial))
        assertEquals(Change.SAME, gate.observe(full))
        assertEquals(Change.SAME, gate.observe(partial))
        assertEquals(Change.CHANGED, gate.observe(partial))
    }

    @Test fun keepsTheCurrentSubtitleThroughOneEmptyObservation() {
        val gate = RegionTextGate()

        assertEquals(Change.SAME, gate.observe(emptyList()))
        assertEquals(Change.CHANGED, gate.observe(listOf("Wait here")))
        assertEquals(Change.SAME, gate.observe(emptyList()))
        assertEquals(Change.SAME, gate.observe(listOf("Wait here")))
        assertEquals(Change.SAME, gate.observe(listOf("  ")))
        assertEquals(Change.CLEARED, gate.observe(emptyList()))
        assertEquals(Change.SAME, gate.observe(emptyList()))
        assertEquals(Change.CHANGED, gate.observe(listOf("Wait here")))
    }

    @Test fun resetLetsTheSameTextStartANewSession() {
        val gate = RegionTextGate()

        assertEquals(Change.CHANGED, gate.observe(listOf("Wait here")))
        assertEquals(Change.SAME, gate.observe(emptyList()))
        gate.reset()
        assertEquals(Change.SAME, gate.observe(emptyList()))
        assertEquals(Change.CHANGED, gate.observe(listOf("Wait here")))
    }
}
