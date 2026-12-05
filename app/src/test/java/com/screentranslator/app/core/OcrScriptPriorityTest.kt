package com.screentranslator.app.core

import org.junit.Assert.*
import org.junit.Test

class OcrScriptPriorityTest {
    private val japanese = "余はライオンを捨てた。これから新しい世界へ出発します。物語の続きを読んでください。"
    private val english = "This is the main article about a journey through the mountains and across the ocean."
    private val korean = "한국어로 된 긴 문장을 인식하고 화면에 번역을 표시합니다."
    private fun source(text: String, confidence: Float = .9f) = OcrScriptPriority.Evidence(text, confidence)

    @Test fun freshSessionKeepsEveryScriptInStableDefaultOrder() {
        assertEquals(listOf("latin", "chinese", "japanese", "korean"), OcrScriptPriority().orderedScripts())
    }

    @Test fun japaneseBodyOutweighsSmallLatinMenus() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(japanese), source("Home"), source("Menu"), source("OK")))
        assertEquals("japanese", priority.orderedScripts().first())
        assertEveryFallbackPresent(priority)
    }

    @Test fun realMangaAddressBarDoesNotOutweighShortJapaneseDialogue() {
        for (confidence in listOf(.65f, .7f, .8f)) {
            val priority = OcrScriptPriority()
            priority.observe(listOf(source("合るcn.bing.com/images/sea"), source("译"), source("x"),
                source("余はライオンを捨てた!", confidence)))
            assertEquals("short manga dialogue at confidence $confidence", "japanese", priority.orderedScripts().first())
            assertEveryFallbackPresent(priority)
        }
    }

    @Test fun addressesDoNotHideEnglishProseInTheSameOcrBlock() {
        val priority = OcrScriptPriority()
        repeat(10) { priority.observe(listOf(source(japanese))) }
        priority.observe(listOf(source(
            "Read the full story at https://example.com/news and contact reader@example.com for more details.")))
        assertEquals("latin", priority.orderedScripts().first())
    }

    @Test fun bareDomainsPathsAndEmailDoNotTeachLatinInsteadOfJapanese() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source("https://example.com/long/path?q=hello"),
            source("www.example.com/articles/read"), source("reader+news@example.co.uk"),
            source("余はライオンを捨てた!", .7f)))
        assertEquals("japanese", priority.orderedScripts().first())
    }

    @Test fun bareDomainRemovalRetainsSurroundingEnglishWords() {
        val priority = OcrScriptPriority()
        repeat(5) { priority.observe(listOf(source(japanese))) }
        priority.observe(listOf(source("Visit example.org/library for the full story about our journey.")))
        assertEquals("latin", priority.orderedScripts().first())
    }

    @Test fun severalTinyButtonsAndNumbersDoNotAccumulateIntoBodyEvidence() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(japanese)))
        priority.observe(listOf("Home", "Menu", "Next", "Back", "More", "Help", "Save", "Open", "12345")
            .map { source(it) })
        assertEquals("japanese", priority.orderedScripts().first())
    }

    @Test fun oneJapanesePageImmediatelyReplacesTwentyEnglishPages() {
        val priority = OcrScriptPriority()
        repeat(20) { priority.observe(listOf(source(english))) }
        priority.observe(listOf(source(japanese)))
        assertEquals("japanese", priority.orderedScripts().first())
        assertEveryFallbackPresent(priority)
    }

    @Test fun oneEnglishPageImmediatelyReplacesTwentyJapanesePages() {
        val priority = OcrScriptPriority()
        repeat(20) { priority.observe(listOf(source(japanese))) }
        priority.observe(listOf(source(english)))
        assertEquals("latin", priority.orderedScripts().first())
    }

    @Test fun oneKoreanPageImmediatelyReplacesTwentyEnglishPages() {
        val priority = OcrScriptPriority()
        repeat(20) { priority.observe(listOf(source(english))) }
        priority.observe(listOf(source(korean)))
        assertEquals("korean", priority.orderedScripts().first())
        assertEveryFallbackPresent(priority)
    }

    @Test fun japaneseThenKoreanThenEnglishSwitchesOnEachPage() {
        val priority = OcrScriptPriority()
        listOf(japanese to "japanese", korean to "korean", english to "latin").forEach { (text, expected) ->
            priority.observe(listOf(source(text)))
            assertEquals(expected, priority.orderedScripts().first())
            assertEveryFallbackPresent(priority)
        }
    }

    @Test fun smallAmountOfOldLanguageDoesNotDelaySwitchToNewMainText() {
        for ((letter, expected) in listOf("あ" to "japanese", "한" to "korean")) {
            val priority = OcrScriptPriority()
            repeat(20) { priority.observe(listOf(source(english))) }
            priority.observe(listOf(source(letter.repeat(85)), source("a".repeat(15))))
            assertEquals(expected, priority.orderedScripts().first())
            assertEveryFallbackPresent(priority)
        }
    }

    @Test fun mixedNewPageDoesNotRetainAnAbsentOldLanguage() {
        val priority = OcrScriptPriority()
        repeat(20) { priority.observe(listOf(source("中文".repeat(20)))) }
        assertEquals("chinese", priority.orderedScripts().first())
        // No language reaches 60%, but the old Chinese preference has disappeared.
        priority.observe(listOf(source("한".repeat(40)), source("a".repeat(35)), source("あ".repeat(25))))
        assertEquals("korean", priority.orderedScripts().first())
        assertEveryFallbackPresent(priority)
    }

    @Test fun tiedNewLanguagesCanReplaceAnAbsentOldPreference() {
        val priority = OcrScriptPriority()
        repeat(20) { priority.observe(listOf(source(english))) }
        priority.observe(listOf(source("あ".repeat(50)), source("한".repeat(50))))
        assertTrue(priority.orderedScripts().first() in setOf("japanese", "korean"))
        assertEveryFallbackPresent(priority)
    }

    @Test fun clearSixtyFortyMajoritySwitchesAtDocumentedThreshold() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(japanese)))
        priority.observe(listOf(source("한".repeat(60), 1f), source("あ".repeat(40), 1f)))
        assertEquals("korean", priority.orderedScripts().first())
    }

    @Test fun nearBalancedPageRetainsParticipatingPreferredLanguage() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(japanese)))
        priority.observe(listOf(source("한".repeat(59), 1f), source("あ".repeat(41), 1f)))
        assertEquals("japanese", priority.orderedScripts().first())
    }

    @Test fun balancedMixedPagesDoNotContinuouslySwapThePreferredScript() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(japanese)))
        repeat(12) {
            priority.observe(listOf(source("あ".repeat(40)), source("a".repeat(40))))
            assertEquals("japanese", priority.orderedScripts().first())
        }
    }

    @Test fun lowConfidenceAndInvalidConfidenceDoNotTeachTheWrongLanguage() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(english), source(japanese.repeat(50), .3f), source(japanese, Float.NaN)))
        assertEquals("latin", priority.orderedScripts().first())
    }

    @Test fun punctuationNumbersAndUnsupportedScriptsCannotSelectAScript() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source("12345 😄 !!!"), source("Привет мир"), source("مرحبا بالعالم")))
        assertEquals("latin", priority.orderedScripts().first())
        assertEveryFallbackPresent(priority)
    }

    @Test fun noReliableTextEventuallyClearsAnOldPreferenceWithoutRemovingFallbacks() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(japanese)))
        priority.observe(emptyList())
        assertEquals("japanese", priority.orderedScripts().first())
        repeat(2) { priority.observe(listOf(source("OK"))) }
        assertEquals("latin", priority.orderedScripts().first())
        assertEveryFallbackPresent(priority)
    }

    @Test fun hanOnlyTextSelectsChineseAndKanaSuppliesJapaneseContext() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source("今天的故事主要讲述旅途中的见闻和朋友之间的感情。")))
        assertEquals("chinese", priority.orderedScripts().first())
        priority.observe(listOf(source(japanese), source("物語開始")))
        assertEquals("japanese", priority.orderedScripts().first())
    }

    @Test fun latinLanguagesShareOneRecognizerAndUnicodeNormalizationIsSupported() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source("Cafe\u0301 et cre\u0300me bru\u0302le\u0301e sont de\u0301licieux.")))
        assertEquals("latin", priority.orderedScripts().first())
        priority.observe(listOf(source(korean)))
        assertEquals("korean", priority.orderedScripts().first())
        assertEveryFallbackPresent(priority)
    }

    @Test fun supplementaryHanIsCountedAsAWholeCharacter() {
        val priority = OcrScriptPriority()
        priority.observe(listOf(source(String(Character.toChars(0x20BB7)).repeat(15))))
        assertEquals("chinese", priority.orderedScripts().first())
    }

    private fun assertEveryFallbackPresent(priority: OcrScriptPriority) {
        val order = priority.orderedScripts()
        assertEquals(4, order.size)
        assertEquals(setOf("latin", "chinese", "japanese", "korean"), order.toSet())
    }
}
