package com.screentranslator.app.core

import java.nio.FloatBuffer
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

class MangaOcrDecodingTest {
    @Test fun choiceReadsOnlyFinalStepAndNormalizesLargeLogitsStably() {
        val logits = FloatBuffer.wrap(floatArrayOf(9000f, 9000f, 9000f, 1000f, 1001f, 999f))
        val choice = MangaOcrDecoding.choose(logits, 3, 3)!!
        assertEquals(1, choice.tokenId)
        assertEquals(.6652409558, choice.probability, 1e-9)
        assertEquals(-.4076059644, choice.logProbability, 1e-9)
    }

    @Test fun choiceIsInvariantToLogitShiftAndDoesNotMoveBufferPosition() {
        val shifted = FloatBuffer.wrap(floatArrayOf(-100f, -98f, -99f)).also { it.position(2) }
        val a = MangaOcrDecoding.choose(shifted, 0, 3)!!
        val b = MangaOcrDecoding.choose(FloatBuffer.wrap(floatArrayOf(0f, 2f, 1f)), 0, 3)!!
        assertEquals(a, b)
        assertEquals(2, shifted.position())
    }

    @Test fun malformedOrNonfiniteLogitsAreNotAcceptedAsConfidentTokens() {
        assertNull(MangaOcrDecoding.choose(FloatBuffer.wrap(floatArrayOf(Float.NaN, 1f)), 0, 2))
        assertNull(MangaOcrDecoding.choose(FloatBuffer.wrap(floatArrayOf(Float.POSITIVE_INFINITY)), 0, 1))
        assertNull(MangaOcrDecoding.choose(FloatBuffer.wrap(floatArrayOf(1f)), 1, 1))
        assertNull(MangaOcrDecoding.choose(FloatBuffer.wrap(floatArrayOf(1f)), 0, 0))
    }

    @Test fun decodingDropsOnlySpecialsAndKeepsActualPunctuationAndUnknownEvidence() {
        val vocabulary = listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "[MASK]", "<unused0>", "風", "##景", "!", "~")
        assertEquals("風景!~[UNK]", MangaOcrDecoding.text(listOf(2, 2, 6, 7, 8, 9, 1, 5, 0, 4, 3), vocabulary))
        assertTrue(MangaOcrDecoding.isTextToken(1, vocabulary))
        assertFalse(MangaOcrDecoding.isTextToken(3, vocabulary))
        assertFalse(MangaOcrDecoding.isTextToken(5, vocabulary))
    }

    @Test fun grayscaleUsesVerifiedBt601Weights() {
        assertEquals(76, MangaOcrDecoding.gray(0xffff0000.toInt()))
        assertEquals(150, MangaOcrDecoding.gray(0xff00ff00.toInt()))
        assertEquals(29, MangaOcrDecoding.gray(0xff0000ff.toInt()))
        assertEquals(255, MangaOcrDecoding.gray(0xffffffff.toInt()))
    }

    @Test fun bilinearUpsamplingMatchesPillowFixture() {
        // Expected samples generated independently with Pillow 13, Image.Resampling.BILINEAR.
        val result = MangaOcrDecoding.resizeGray(intArrayOf(0, 64, 128, 255), 2, 2, 4)
        assertArrayEquals(intArrayOf(0, 16, 48, 64, 32, 52, 92, 112, 96, 124, 179, 207, 128, 160, 223, 255), result)
    }

    @Test fun downsamplingUsesAntialiasingAndMatchesPillowFixture() {
        val source = intArrayOf(10, 70, 150, 230, 35, 250, 180, 90, 20, 210,
            50, 100, 175, 200, 60, 220, 140, 80, 0, 245)
        val result = MangaOcrDecoding.resizeGray(source, 5, 4, 3)
        assertArrayEquals(intArrayOf(91, 133, 122, 146, 129, 125, 152, 102, 134), result)
    }

    @Test fun preprocessingCooperatesWithCancellation() {
        var checkpoints = 0
        try {
            MangaOcrDecoding.resizeGray(IntArray(30 * 40), 30, 40, 224) {
                if (++checkpoints == 3) throw CancellationException("cancelled test")
            }
            fail("expected cancellation")
        } catch (_: CancellationException) {
            assertEquals(3, checkpoints)
        }
    }
}
