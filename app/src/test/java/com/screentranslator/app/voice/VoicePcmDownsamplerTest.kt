package com.screentranslator.app.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class VoicePcmDownsamplerTest {
    @Test fun incompleteBucketIsRetainedAcrossReads() {
        val converter = VoicePcmDownsampler(48_000)
        val output = ShortArray(2)
        assertEquals(0, converter.convert(shortArrayOf(100, 200), 2, output))
        assertEquals(2, converter.convert(shortArrayOf(300, -300, -600, -900), 4, output))
        assertArrayEquals(shortArrayOf(200, -600), output)
    }

    @Test fun irregularReadsFrom44100HzPreserveExactlyOneSecondOfSamples() {
        val converter = VoicePcmDownsampler(44_100)
        val input = ShortArray(44_100) { -1200 }
        val decoded = ArrayList<Short>()
        var offset = 0
        while (offset < input.size) {
            val end = (offset + 317).coerceAtMost(input.size)
            val next = input.copyOfRange(offset, end)
            val output = ShortArray(next.size)
            val count = converter.convert(next, next.size, output)
            decoded.addAll(output.take(count))
            offset = end
        }
        assertEquals(16_000, decoded.size)
        assertEquals(setOf((-1200).toShort()), decoded.toSet())
    }
}
