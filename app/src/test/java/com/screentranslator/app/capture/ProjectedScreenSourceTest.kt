package com.screentranslator.app.capture

import java.nio.ByteBuffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ProjectedScreenSourceTest {
    @Test fun packsRowsWithoutIncludingAlignmentPaddingOrRequiringPaddingOnTheLastRow() {
        val source = ByteBuffer.wrap(byteArrayOf(
            0, 0,
            1, 2, 3, 4, 5, 6, 7, 8, 99, 99, 99, 99,
            9, 10, 11, 12, 13, 14, 15, 16,
        )).apply { position(2) }

        val packed = packProjectedRgba(source, ByteBuffer.allocate(32), width = 2, height = 2,
            pixelStride = 4, rowStride = 12)

        assertEquals(2, source.position())
        assertEquals(16, packed.remaining())
        assertArrayEquals(ByteArray(16) { (it + 1).toByte() }, ByteArray(16).also(packed::get))
    }

    @Test fun packsRgbaChannelsWhenAdjacentPixelsHaveSpaceBetweenThem() {
        val source = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 99, 99, 5, 6, 7, 8))

        val packed = packProjectedRgba(source, ByteBuffer.allocate(8), width = 2, height = 1,
            pixelStride = 6, rowStride = 10)

        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), ByteArray(8).also(packed::get))
    }
}
