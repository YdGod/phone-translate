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
class OcrWritingOrderTest {
    @Test fun verticalJapaneseParagraphUsesRightToLeftColumnsAndUprightGeometry() {
        val bounds = Rect(40, 20, 160, 190)
        val native = block("行ったんだ\n裏山に探検に\n昨日は\n友達と小学校の", bounds)
        val result = OcrWritingOrder.normalize(native, listOf(
            line("行ったんだ", Rect(40, 25, 60, 130)), line("裏山に探検に", Rect(70, 23, 90, 160)),
            line("昨日は", Rect(140, 20, 160, 80)), line("友達と小学校の", Rect(105, 22, 125, 190))))
        assertEquals("昨日は友達と小学校の裏山に探検に行ったんだ", result.text)
        assertEquals(WritingDirection.VERTICAL, result.writingDirection)
        assertEquals(0f, result.geometry.rotationDegrees, 0f)
        assertEquals(20f, result.lineHeight, .01f)
        assertEquals(4, result.lineCount)
        assertEquals(bounds, result.bounds)
    }

    @Test fun confidenceIsNotAnOrientationGateAndNumbersStayInTheSentence() {
        val bounds = Rect(20, 30, 44, 190)
        val candidate = OcrCandidate(block("3時間しか寝てない!", bounds), "japanese", .99f)
        val result = OcrWritingOrder.normalize(candidate.block, listOf(line(candidate.block.text, bounds)))
        assertEquals(candidate.block.text, result.text)
        assertEquals(WritingDirection.VERTICAL, result.writingDirection)
    }

    @Test fun aSingleCjkGlyphInAVerticalLineMustNotBeTurnedSideways() {
        val bounds = Rect(10, 10, 30, 30)
        val result = OcrWritingOrder.normalize(block("何", bounds), listOf(line("何", bounds)))
        assertEquals(WritingDirection.VERTICAL, result.writingDirection)
        assertEquals(0f, result.geometry.rotationDegrees, 0f)
    }

    @Test fun englishRotationAndOrdinaryHorizontalCjkKeepTheirOwnDirection() {
        val english = block("SIDE LABEL", Rect(10, 10, 30, 170))
        assertEquals(english, OcrWritingOrder.normalize(english, listOf(line(english.text, english.bounds))))
        val horizontal = block("日本語の見出し", Rect(10, 10, 190, 35)).copy(geometry = TextGeometry(100f, 22.5f, 180f, 25f, 0f))
        assertEquals(horizontal, OcrWritingOrder.normalize(horizontal,
            listOf(OcrWritingOrder.Line(horizontal.text, horizontal.bounds, horizontal.geometry))))
    }

    @Test fun aSlantedVerticalBaselineDoesNotRotateTranslatedCjkGlyphs() {
        val bounds = Rect(10, 10, 65, 180)
        val result = OcrWritingOrder.normalize(block("あの頃僕らは", bounds), listOf(line("あの頃僕らは", bounds, 99f)))
        assertEquals(WritingDirection.VERTICAL, result.writingDirection)
        assertEquals(0f, result.geometry.rotationDegrees, 0f)
    }

    @Test fun aNarrowColumnJoinsAnExistingMulticolumnParagraphUsingGlyphSize() {
        val right = upright("こんくらい…", Rect(100, 10, 120, 150), 1)
        val left = upright("いやもっと長かった!", Rect(50, 12, 95, 150), 2)
        val result = VerticalTextGrouping.groupConfirmedColumns(listOf(left, right)).single()
        assertEquals("こんくらい…いやもっと長かった!", result.text)
        assertEquals(3, result.lineCount)
        assertEquals(WritingDirection.VERTICAL, result.writingDirection)
        assertEquals(20f, result.lineHeight, .01f)
    }

    @Test fun aSpeechBoundaryPreventsNearbyColumnsFromBeingMerged() {
        val right = upright("昨日は", Rect(80, 10, 100, 100), 1)
        val left = upright("別の台詞", Rect(55, 10, 75, 100), 1)
        assertEquals(2, VerticalTextGrouping.groupConfirmedColumns(listOf(left, right)) { _, _ -> false }.size)
    }

    private fun block(text: String, bounds: Rect) = ScreenText(text, bounds, Color.BLACK, Color.WHITE, 20f,
        geometry = TextGeometry(bounds.exactCenterX(), bounds.exactCenterY(), bounds.height().toFloat(), bounds.width().toFloat(), 90f))
    private fun line(text: String, bounds: Rect, angle: Float = 90f) = OcrWritingOrder.Line(text, bounds,
        TextGeometry(bounds.exactCenterX(), bounds.exactCenterY(), bounds.height().toFloat(), bounds.width().toFloat(), angle))
    private fun upright(text: String, bounds: Rect, columns: Int) = block(text, bounds).copy(
        geometry = TextGeometry.fromBounds(bounds), writingDirection = WritingDirection.VERTICAL, lineCount = columns)
}
