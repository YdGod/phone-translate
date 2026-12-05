package com.screentranslator.app.core

import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Unicode equivalence must not discard recognized text or unnecessarily repaint it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class UnicodeOcrPolicyTest {
    @Test fun matchingJapaneseReadingWinsOverAnExtraIsolatedS() {
        for (text in listOf("きょうはs雨だね", "きょうは雨だねｓ")) {
            val clean = block("きょうは雨だね")
            val noisy = clean.copy(text = text)
            val readings = listOf(OcrCandidate(noisy, "japanese", .93f), OcrCandidate(clean, "japanese", .89f))

            assertEquals(listOf(noisy), OcrSelection.merge(readings.take(1)))
            assertEquals(listOf(clean), OcrSelection.merge(readings))
        }
    }

    @Test fun latinUnitsAndLabelsKeepTheirSWhenAnotherModelMissesIt() {
        for ((original, shorter) in listOf("あと5sでおわり" to "あと5でおわり", "sモードにする" to "モードにする")) {
            val source = block(original)
            val incomplete = source.copy(text = shorter)
            val readings = listOf(OcrCandidate(source, "japanese", .95f), OcrCandidate(incomplete, "japanese", .91f))
            assertEquals(listOf(source), OcrSelection.merge(readings))
        }
    }

    @Test fun strayHangulDoesNotOutrankAgreedEnglishComicParagraph() {
        val text = "(OH! OH: YOU\nARE ONLY PAPER\nYou ARE ONLY\nCARD BOARD AND\nTINSEL! cUPID!\nCUPID! CUPID!"
        val original = block(text)
        val result = OcrSelection.merge(listOf(
            OcrCandidate(original, "latin", .6402953f),
            OcrCandidate(original, "chinese", .6402953f),
            OcrCandidate(block(text.replace("OH! OH: YOU", "애H! 애! Y0u")), "korean", .6094576f),
        ))
        assertEquals(listOf(original), result)
    }

    @Test fun isolatedKanaInLongLatinLineIsNotStrongJapaneseEvidence() {
        val original = block("PLEASE FOLLOW THE ROAD AND OPEN THE DOOR AT THE END")
        val result = OcrSelection.merge(listOf(
            OcrCandidate(original, "latin", .72f),
            OcrCandidate(block("PLEASE FOLLOW THE ROAD AND OPEN THE DOOR AT THE のND"), "japanese", .70f),
        ))
        assertEquals(listOf(original), result)
    }

    @Test fun shortMixedNativeLabelsRetainScriptSupport() {
        for ((text, wrong, script) in listOf(Triple("3階", "3F", "chinese"), Triple("3층", "3F", "korean"), Triple("Aあ", "Aa", "japanese"))) {
            assertEquals(text, OcrSelection.merge(listOf(OcrCandidate(block(wrong), "latin", .9f),
                OcrCandidate(block(text), script, .8f))).single().text)
        }
    }

    @Test fun supplementaryHanOnlyRegionIsNotDroppedByUtf16Filtering() {
        val text = String(Character.toChars(0x20BB7)) // 𠮷, often used in Japanese names.
        val original = block(text)
        val result = OcrSelection.merge(listOf(OcrCandidate(original, "chinese", .9f)))
        assertEquals(listOf(original), result)
        assertEquals(text, result.single().text)
    }

    @Test fun supplementaryHanReceivesNativeScriptEvidenceInsteadOfAsciiMisrecognition() {
        val text = String(Character.toChars(0x20BB7))
        val result = OcrSelection.merge(listOf(
            OcrCandidate(block("X"), "latin", .9f),
            OcrCandidate(block(text), "chinese", .8f)
        ))
        assertEquals(text, result.single().text)
    }

    @Test fun extendedHangulJamoReceivesKoreanScriptEvidence() {
        val text = "\uA960" // Hangul Jamo Extended-A, outside the old hard-coded ranges.
        val result = OcrSelection.merge(listOf(
            OcrCandidate(block("X"), "latin", .9f),
            OcrCandidate(block(text), "korean", .8f)
        ))
        assertEquals(text, result.single().text)
    }

    @Test fun canonicalAccentsContributeToCrossRecognizerAgreement() {
        val result = OcrSelection.merge(listOf(
            OcrCandidate(block("café"), "latin", .9f),
            OcrCandidate(block("cafe\u0301"), "japanese", .9f),
            OcrCandidate(block("cafe\u0301"), "korean", .9f),
            OcrCandidate(block("回日回日"), "chinese", .8f)
        ))
        assertEquals("café", result.single().text)
    }

    @Test fun canonicalNormalizationPreservesParagraphCompletionAcrossAccentedFragment() {
        val fragment = block("Café", Rect(0, 0, 80, 20))
        val paragraph = block("Cafe\u0301\nAdditional text", Rect(0, 0, 200, 70))
        val recognized = listOf("latin", "chinese", "korean").map {
            OcrCandidate(fragment, it, .99f)
        } + OcrCandidate(paragraph, "japanese", .65f)
        assertEquals(listOf(paragraph), OcrSelection.merge(recognized))
    }

    @Test fun canonicallyEquivalentLatinAndHangulKeepTheOriginalRenderingAndCounts() {
        val accent = block("café").copy(translated = "cafe\u0301")
        val hangul = block("한글").copy(translated = "\u1112\u1161\u11AB\u1100\u1173\u11AF")
        assertTrue(TranslationTextPolicy.isUnchanged(accent))
        assertTrue(TranslationTextPolicy.isUnchanged(hangul))
        assertFalse(TranslationTextPolicy.needsOverlay(accent))
        val summary = TranslationResultSummary.from(listOf(accent, hangul))
        assertEquals(2, summary.unchanged)
        assertEquals(0, summary.changed)
    }

    @Test fun normalizationDoesNotEraseAccentsOrCompatibilityForms() {
        listOf("café" to "cafe", "Ａ" to "A", "①" to "1", "가" to "각").forEach { (source, target) ->
            assertTrue("meaningful change must still render: $source -> $target",
                TranslationTextPolicy.needsOverlay(block(source).copy(translated = target)))
        }
    }

    @Test fun emojiAndPunctuationArePreservedWhenTheyAccompanyRecognizedLetters() {
        val original = block("😄 Café!")
        assertEquals(listOf(original), OcrSelection.merge(listOf(OcrCandidate(original, "latin", .9f))))
        assertTrue(OcrSelection.merge(listOf(OcrCandidate(block("😄！"), "latin", .9f))).isEmpty())
    }

    private fun block(text: String, bounds: Rect = Rect(0, 0, 200, 40)) =
        ScreenText(text, bounds, Color.BLACK, Color.WHITE, 20f)
}
