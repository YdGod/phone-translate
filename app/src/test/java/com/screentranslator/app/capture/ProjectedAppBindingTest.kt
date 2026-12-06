package com.screentranslator.app.capture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProjectedAppBindingTest {
    @Test fun ignoresHostAndChooserAndWaitsForTheSameAppForTwoHundredMilliseconds() {
        val binding = ProjectedAppBinding(setOf("example.host", "com.android.systemui"))
        assertNull(binding.observe("example.host", 0))
        assertNull(binding.observe("example.host", 250))
        assertNull(binding.observe("com.android.systemui", 300))
        assertNull(binding.observe("com.android.systemui", 550))
        assertNull(binding.packageName)

        assertNull(binding.observe("example.reader", 600))
        assertNull(binding.observe("example.other", 780))
        assertNull(binding.observe("example.reader", 800))
        assertNull(binding.observe("example.reader", 999))
        assertNull(binding.packageName)
        assertEquals("example.reader", binding.observe("example.reader", 1_000))
        assertEquals("example.reader", binding.packageName)
    }

    @Test fun confirmedAppDoesNotRebindWhenAnotherAppBecomesStable() {
        val binding = ProjectedAppBinding(emptySet())
        assertNull(binding.observe("example.reader", 0))
        assertEquals("example.reader", binding.observe("example.reader", 200))

        assertNull(binding.observe(null, 250))
        assertNull(binding.observe("example.other", 300))
        assertNull(binding.observe("example.other", 800))
        assertEquals("example.reader", binding.packageName)
    }
}
