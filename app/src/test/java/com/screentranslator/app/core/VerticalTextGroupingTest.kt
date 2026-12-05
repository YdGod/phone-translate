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
class VerticalTextGroupingTest {
    @Test fun mangaColumnsReadRightToLeftDespiteSlightlyDifferentTops() {
        val right = column("余はライオンを", Rect(354, 186, 380, 343))
        val left = column("捨てた!!", Rect(329, 194, 354, 272))
        val merged = VerticalTextGrouping.groupConfirmedColumns(listOf(left, right)).single()
        assertEquals("余はライオンを捨てた!!", merged.text)
        assertEquals(Rect(329, 186, 380, 343), merged.bounds)
        assertEquals(0f, merged.geometry.rotationDegrees, 0f)
        assertEquals(51f, merged.geometry.width, 0f)
        assertEquals(157f, merged.geometry.height, 0f)
        assertEquals(25.5f, merged.lineHeight, 0f)
        assertEquals(6, merged.lineCount)
        assertEquals("ja", merged.targetLanguageTag)
        // Grouping never mutates recognizer-owned coordinate objects.
        assertEquals(Rect(354, 186, 380, 343), right.bounds)
        assertEquals(Rect(329, 194, 354, 272), left.bounds)
    }

    @Test fun differentBubblesWithWideHorizontalGapStaySeparate() {
        val result = VerticalTextGrouping.groupConfirmedColumns(listOf(
            column("右の吹き出し", Rect(200, 40, 220, 180)),
            column("左の吹き出し", Rect(140, 42, 160, 180)),
        ))
        assertEquals(2, result.size)
        assertEquals(setOf("右の吹き出し", "左の吹き出し"), result.map { it.text }.toSet())
    }

    @Test fun verticallyOffsetBubblesAndDifferentGlyphSizesStaySeparate() {
        val right = column("右", Rect(100, 20, 120, 160))
        val below = column("下", Rect(77, 90, 97, 190))
        val small = column("小", Rect(86, 22, 96, 90))
        assertEquals(2, VerticalTextGrouping.groupConfirmedColumns(listOf(right, below)).size)
        assertEquals(2, VerticalTextGrouping.groupConfirmedColumns(listOf(right, small)).size)
    }

    @Test fun shortColumnsNeedSufficientVerticalOverlap() {
        val right = column("右", Rect(100, 20, 120, 50))
        val left = column("左", Rect(77, 35, 97, 65))
        // Top difference is within 0.8 glyphs, but only half the short column overlaps.
        assertEquals(2, VerticalTextGrouping.groupConfirmedColumns(listOf(right, left)).size)
    }

    @Test fun bubbleBoundaryCallbackCanRejectNearbyColumns() {
        val right = column("右", Rect(100, 20, 120, 140))
        val left = column("左", Rect(77, 22, 97, 120))
        var calls = 0
        val result = VerticalTextGrouping.groupConfirmedColumns(listOf(left, right)) { candidateRight, candidateLeft ->
            calls++
            assertSame(right, candidateRight)
            assertSame(left, candidateLeft)
            false
        }
        assertEquals(1, calls)
        assertEquals(2, result.size)
    }

    @Test fun columnsDoNotDriftIntoAnotherRowThroughPairwiseMatches() {
        val result = VerticalTextGrouping.groupConfirmedColumns(listOf(
            column("一", Rect(100, 20, 120, 160)),
            column("二", Rect(77, 32, 97, 160)),
            column("三", Rect(54, 44, 74, 160)),
        ))
        assertEquals(2, result.size)
        assertEquals(listOf("一二", "三"), result.map { it.text })
    }

    @Test fun singleConfirmedColumnBecomesUprightWithoutRotatingGlyphs() {
        val original = column("ラ\nイ\r\nオン", Rect(50, 80, 70, 160))
        val result = VerticalTextGrouping.groupConfirmedColumns(listOf(original)).single()
        assertEquals("ライオン", result.text)
        assertEquals(0f, result.geometry.rotationDegrees, 0f)
        assertEquals(20f, result.lineHeight, 0f)
        assertEquals(4, result.lineCount)
        assertEquals(TextAlignment.START, result.alignment)
    }

    @Test fun alternativeOverlappingColumnsAreNotConcatenated() {
        val result = VerticalTextGrouping.groupConfirmedColumns(listOf(
            column("同じ列", Rect(100, 20, 120, 160)),
            column("別の認識", Rect(102, 21, 122, 160)),
        ))
        assertEquals(2, result.size)
    }

    private fun column(text: String, bounds: Rect) = ScreenText(
        text, bounds, Color.BLACK, Color.WHITE, bounds.height().toFloat(),
        geometry = TextGeometry(bounds.exactCenterX(), bounds.exactCenterY(),
            bounds.height().toFloat(), bounds.width().toFloat(), 90f),
        alignment = TextAlignment.END,
        targetLanguageTag = "ja",
    )
}
