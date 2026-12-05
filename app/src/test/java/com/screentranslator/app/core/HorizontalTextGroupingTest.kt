package com.screentranslator.app.core

import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HorizontalTextGroupingTest {
    @Test fun adjacentRowsFromTheSamePepperBubbleBecomeOneCompleteParagraph() {
        val upper = block("まず最初に、\nこの黒雲から", Rect(852, 295, 986, 346), 21f, 2).copy(alignment = TextAlignment.CENTER)
        val lower = block("霧の真珠を集めて", Rect(828, 355, 1011, 376), 21f)
        var calls = 0
        val result = HorizontalTextGrouping.groupParagraphs(listOf(lower, upper)) { a, b ->
            calls++
            assertSame(upper, a); assertSame(lower, b)
            true
        }.single()
        assertEquals(1, calls)
        assertEquals("まず最初に、\nこの黒雲から\n霧の真珠を集めて", result.text)
        assertEquals(Rect(828, 295, 1011, 376), result.bounds)
        assertEquals(3, result.lineCount)
        assertEquals(21f, result.lineHeight, 0f)
        assertEquals(TextAlignment.CENTER, result.alignment)
        assertEquals(WritingDirection.HORIZONTAL, result.writingDirection)
        assertEquals(TextGeometry.fromBounds(result.bounds), result.geometry)
        assertEquals(Rect(852, 295, 986, 346), upper.bounds)
        assertEquals(Rect(828, 355, 1011, 376), lower.bounds)
    }

    @Test fun translatedAndVerticalBlocksAreNotReinterpretedAsRawHorizontalRows() {
        val translated = block("One", Rect(10, 10, 110, 30)).copy(translated = "一")
        val vertical = block("二", Rect(10, 35, 110, 55)).copy(writingDirection = WritingDirection.VERTICAL)
        val result = HorizontalTextGrouping.groupParagraphs(listOf(vertical, translated)) { _, _ -> fail("Ineligible blocks must not propose a join"); true }
        assertEquals(2, result.size)
        assertSame(translated, result.first()); assertSame(vertical, result.last())
    }

    @Test fun largeGapsDifferentSizesAndIntentionalTiltStayIndependent() {
        val first = block("First", Rect(10, 10, 130, 30))
        assertEquals(2, group(first, block("Far", Rect(10, 70, 130, 90))).size)
        assertEquals(2, group(first, block("Small", Rect(10, 35, 130, 47), 12f)).size)
        val tilted = block("Tilted", Rect(10, 35, 130, 55)).copy(geometry = TextGeometry(70f, 45f, 120f, 20f, 45f))
        assertEquals(2, group(first, tilted).size)
    }

    @Test fun sideBySideColumnsAndOverlappingOcrAlternativesNeverConcatenate() {
        val first = block("Left", Rect(10, 10, 100, 30))
        val right = block("Right", Rect(115, 11, 205, 31))
        assertEquals(2, group(first, right).size)
        val duplicate = block("Alternative", Rect(11, 12, 101, 32))
        assertEquals(2, group(first, duplicate).size)
    }

    @Test fun aPixelBoundaryVetoCannotBeSkippedToReachAnotherRow() {
        val first = block("A", Rect(10, 10, 110, 30))
        val second = block("B", Rect(10, 35, 110, 55))
        val third = block("C", Rect(10, 60, 110, 80))
        val calls = mutableListOf<Pair<String, String>>()
        val result = HorizontalTextGrouping.groupParagraphs(listOf(third, first, second)) { upper, lower ->
            calls += upper.text to lower.text
            upper !== first
        }
        assertEquals(listOf("A", "B\nC"), result.map { it.text })
        assertEquals(listOf("A" to "B", "B" to "C"), calls)
    }

    @Test fun indentationCannotDriftAcrossColumnsThroughPairwiseMatches() {
        val first = block("First", Rect(10, 10, 110, 30))
        val second = block("Second", Rect(19, 35, 119, 55))
        val third = block("Third", Rect(28, 60, 128, 80))
        assertEquals(listOf("First\nSecond", "Third"), group(first, second, third).map { it.text })
    }

    @Test fun explicitBreaksAndMeasuredLineHeightRemainIntactWhileSurfaceIsRecomputed() {
        val upper = block("First\r\nSecond\n", Rect(10, 10, 130, 52), 20f, 2)
            .copy(surface = TextSurface(Rect(0, 0, 150, 70), emptyList()))
        val lower = block("Third", Rect(10, 58, 130, 80), 22f)
        val result = group(upper, lower).single()
        assertEquals("First\r\nSecond\nThird", result.text)
        assertEquals(3, result.lineCount)
        assertEquals((20f * 2 + 22f) / 3, result.lineHeight, .001f)
        assertNull(result.surface)
        assertNotNull(upper.surface)
    }

    @Test fun alignedRightAndLeftEdgesRetainTheirPhysicalAlignment() {
        val right = group(
            block("A wider row", Rect(10, 10, 150, 30)),
            block("Shorter row", Rect(40, 35, 150, 55)),
        ).single()
        assertEquals(TextAlignment.END, right.alignment)
        val left = group(
            block("A wider row", Rect(10, 10, 150, 30)),
            block("Shorter row", Rect(10, 35, 120, 55)),
        ).single()
        assertEquals(TextAlignment.START, left.alignment)
    }

    @Test fun squareGlyphsAreNotMistakenForHorizontalRowsOfAVerticalSentence() {
        val first = block("あ", Rect(20, 10, 40, 30))
        val second = block("い", Rect(20, 34, 40, 54))
        assertEquals(2, group(first, second).size)
    }

    private fun group(vararg blocks: ScreenText) = HorizontalTextGrouping.groupParagraphs(blocks.toList()) { _, _ -> true }
    private fun block(text: String, bounds: Rect, height: Float = 20f, lines: Int = 1) =
        ScreenText(text, bounds, Color.BLACK, Color.WHITE, height, lineCount = lines)
}
