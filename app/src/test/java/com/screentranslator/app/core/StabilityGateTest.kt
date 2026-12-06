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

    @Test fun shiftingOcclusionsDoNotCancelSubmittedPageButVisibleScrollStillDoes() {
        val gate = StabilityGate()
        val original = IntArray(StabilityGate.SAMPLE_COLUMNS * StabilityGate.SAMPLE_ROWS) { 240 }
        gate.observe(original, 0)
        assertTrue(gate.ready(650, 650))
        gate.markSubmitted()
        val submittedGeneration = gate.generation
        val covered = original.copyOf()
        val movedCoverage = original.copyOf()
        for (y in 1..4) for (x in 16..19) {
            covered[y * StabilityGate.SAMPLE_COLUMNS + x] = StabilityGate.OBSCURED
            movedCoverage[y * StabilityGate.SAMPLE_COLUMNS + x + 4] = StabilityGate.OBSCURED
        }
        assertFalse(gate.observe(covered, 800))
        assertFalse(gate.observe(movedCoverage, 950))
        assertFalse(gate.observe(original, 1_100))
        assertEquals(submittedGeneration, gate.generation)
        assertFalse(gate.ready(3_000, 650))

        val scrolled = movedCoverage.copyOf()
        for (y in 32..35) for (x in 16..19) scrolled[y * StabilityGate.SAMPLE_COLUMNS + x] = 40
        assertTrue(gate.observe(scrolled, 3_100))
        assertEquals(submittedGeneration + 1, gate.generation)
        assertFalse(gate.ready(3_749, 650))
        assertTrue(gate.ready(3_750, 650))
    }

    @Test fun revealingPointsMissingFromTheSubmittedOcrFrameQueuesAFreshRead() {
        val gate = StabilityGate()
        val masked = IntArray(StabilityGate.SAMPLE_COLUMNS * StabilityGate.SAMPLE_ROWS) { 240 }
        val index = 2 * StabilityGate.SAMPLE_COLUMNS + 23
        masked[index] = StabilityGate.OBSCURED
        gate.observe(masked, 0)
        assertTrue(gate.ready(650, 650))
        gate.markSubmitted()
        val submittedGeneration = gate.generation

        val revealed = masked.copyOf().also { it[index] = 35 }
        assertFalse("Revealing a masked sample is not motion", StabilityGate.differs(masked, revealed))
        assertTrue(gate.observe(revealed, 800))
        assertEquals(submittedGeneration + 1, gate.generation)
        assertFalse(gate.ready(1_449, 650))
        assertTrue(gate.ready(1_450, 650))
        gate.markSubmitted()
        assertFalse(gate.observe(revealed, 2_000))
        assertFalse(gate.ready(2_000, 650))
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
