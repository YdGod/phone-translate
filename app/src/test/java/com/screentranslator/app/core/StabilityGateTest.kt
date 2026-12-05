package com.screentranslator.app.core

import org.junit.Assert.*
import org.junit.Test

class StabilityGateTest {
    @Test fun localMessageChangeInvalidatesAnOtherwiseStaticPage() {
        val original = IntArray(48 * 72) { 240 }
        val updated = original.copyOf()
        // Less than 0.5% of the frame, but concentrated inside a message/button region.
        for (y in 32 until 36) for (x in 16 until 20) updated[y * 48 + x] = 40
        assertTrue(StabilityGate.differs(original, updated))
    }

    @Test fun smallRenderingNoiseDoesNotTriggerPaidRetranslation() {
        val original = IntArray(48 * 72) { 240 }
        val updated = IntArray(48 * 72) { if (it % 3 == 0) 238 else 240 }
        assertFalse(StabilityGate.differs(original, updated))
    }

    @Test fun waitsForSettlingAndSubmitsOnce() {
        val gate = StabilityGate()
        assertTrue(gate.observe(IntArray(100) { 50 }, 0))
        assertFalse(gate.ready(500, 650))
        assertFalse(gate.observe(IntArray(100) { 51 }, 700))
        assertTrue(gate.ready(700, 650))
        gate.markSubmitted()
        assertFalse(gate.ready(3000, 650))
    }

    @Test fun scrollingInvalidatesOldGeneration() {
        val gate = StabilityGate()
        gate.observe(IntArray(100) { 40 }, 0)
        val request = gate.generation
        gate.markSubmitted()
        assertTrue(gate.observe(IntArray(100) { 120 }, 800))
        assertTrue(gate.generation > request)
        assertFalse(gate.ready(900, 650))
        assertTrue(gate.ready(1450, 650))
    }

    @Test fun slowAccumulatedMotionResetsAnchor() {
        val gate = StabilityGate()
        gate.observe(IntArray(100) { 40 }, 0)
        assertFalse(gate.observe(IntArray(100) { 43 }, 300))
        assertTrue(gate.observe(IntArray(100) { 46 }, 600))
        assertFalse(gate.ready(700, 650))
    }

    @Test fun networkFailureBacksOffButNewPageCanStartFresh() {
        val gate = StabilityGate()
        gate.observe(IntArray(100) { 40 }, 0)
        gate.markSubmitted()
        gate.retry(1000, 5000)
        assertFalse(gate.ready(2000, 650))
        assertTrue(gate.ready(6000, 650))
        gate.observe(IntArray(100) { 140 }, 2100)
        assertTrue(gate.ready(2800, 650))
    }
}
