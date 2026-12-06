package com.screentranslator.app.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceSubtitlePagesTest {
    @Test fun shortSubtitleKeepsItsInternalNewlineAndPunctuation() {
        assertEquals(emptyList<String>(), voiceSubtitlePages("\n  \t"))
        assertEquals(listOf("第一行。\n第二行！"), voiceSubtitlePages("  第一行。\n第二行！  "))
    }

    @Test fun sentenceBoundaryBeatsLaterClauseBoundaryAndKeepsClosingQuote() {
        val firstSentence = "“" + "字".repeat(27) + "。”"
        val text = firstSentence + "再".repeat(10) + "，" + "后".repeat(53)
        val pages = voiceSubtitlePages(text)

        assertEquals(firstSentence, pages.first())
        assertEquals(text, pages.joinToString(""))
        assertTrue(pages.none { it.startsWith("，") || it.startsWith("。”") })
    }

    @Test fun chineseJapaneseAndKoreanTextCanSplitWithoutSpaces() {
        val text = "汉あ한𠀋".repeat(31)
        val pages = voiceSubtitlePages(text)

        assertEquals(3, pages.size)
        assertEquals(text, pages.joinToString(""))
        assertTrue(pages.all { it.codePointCount(0, it.length) in 1..42 })
    }

    @Test fun latinParagraphSplitsAtWhitespaceBeforeSplittingAWord() {
        val text = List(27) { "example" }.joinToString(" ")
        val pages = voiceSubtitlePages(text)

        assertTrue(pages.size > 1)
        assertEquals(text, pages.joinToString(" "))
        assertTrue(pages.all { it.length <= 84 })
    }

    @Test fun decimalPointIsNotASentenceBoundary() {
        val text = "a".repeat(80) + " 12.34 " + "x".repeat(20)
        val pages = voiceSubtitlePages(text)

        assertEquals("a".repeat(80), pages.first())
        assertTrue(pages[1].startsWith("12.34 "))
        assertEquals(text, pages.joinToString(" "))
    }

    @Test fun straightOpeningQuoteStaysWithTheQuotedWords() {
        val first = "a".repeat(81)
        val text = "$first \"quoted words\" come after the break."
        val pages = voiceSubtitlePages(text)

        assertEquals(first, pages[0])
        assertTrue(pages[1].startsWith("\"quoted words\""))
        assertEquals(text, pages.joinToString(" "))
    }

    @Test fun hardCutKeepsCombiningMarksAndEmojiSequencesTogether() {
        val accent = "e\u0301"
        val emoji = "👩🏽‍💻🇨🇳"
        val prefix = "a".repeat(83) + accent
        val text = prefix + emoji + "x".repeat(90)
        val pages = voiceSubtitlePages(text)

        assertEquals(prefix, pages.first())
        assertTrue(pages[1].startsWith(emoji))
        assertEquals(text, pages.joinToString(""))
    }

    @Test fun readingTimeGrowsWithReadableCharactersAndStaysBounded() {
        val short = voiceSubtitleReadingMillis("嗯。")
        val medium = voiceSubtitleReadingMillis("请在下一站下车后换乘去机场方向的列车。")
        val long = voiceSubtitleReadingMillis("字".repeat(60))

        assertEquals(1_000L, short)
        assertTrue(medium in (short + 1) until long)
        assertEquals(2_600L, long)
        assertEquals(voiceSubtitleReadingMillis("这是一句字幕"), voiceSubtitleReadingMillis("这是一句字幕…… ！"))
    }
}
