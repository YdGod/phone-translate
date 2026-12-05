package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OcrGeometryTest {
    @Test fun recoversLocalDimensionsAndClockwiseRotationInsteadOfAxisAlignedEnvelope() {
        val original = TextGeometry(130f, 100f, 100f, 30f, 30f)
        val result = TextGeometry.fromCorners(corners(original), Rect(70, 60, 190, 140))
        assertEquals(original.centerX, result.centerX, .6f)
        assertEquals(original.centerY, result.centerY, .6f)
        assertEquals(100f, result.width, 1.3f)
        assertEquals(30f, result.height, 1.3f)
        assertEquals(30f, result.rotationDegrees, 1f)
    }

    @Test fun preservesQuarterTurnAndFallsBackForDegenerateCorners() {
        val geometry = TextGeometry.fromCorners(arrayOf(Point(80, 20), Point(80, 120), Point(60, 120), Point(60, 20)), Rect(60, 20, 80, 120))
        assertEquals(90f, geometry.rotationDegrees, .01f)
        assertEquals(100f, geometry.width, .01f)
        assertEquals(20f, geometry.height, .01f)
        val bounds = Rect(12, 15, 80, 40)
        assertEquals(TextGeometry.fromBounds(bounds), TextGeometry.fromCorners(Array(4) { Point(0, 0) }, bounds))
    }

    @Test fun duplicateLatinResultsAcrossFourRecognizersProduceOneTextRegion() {
        val candidates = listOf("latin", "chinese", "japanese", "korean").mapIndexed { index, script ->
            OcrCandidate(block("Hello world", Rect(10, 10, 130, 35)), script, .97f - index * .03f)
        }
        val result = OcrSelection.merge(candidates)
        assertEquals(1, result.size)
        assertEquals("Hello world", result.single().text)
    }

    @Test fun nativeScriptReplacesPlausibleLatinMisrecognitionInSameRegion() {
        val area = Rect(0, 0, 200, 40)
        val result = OcrSelection.merge(listOf(
            OcrCandidate(block("lll t1 HI", area), "latin", .79f),
            OcrCandidate(block("自动识别文字", area), "chinese", .91f)
        ))
        assertEquals("自动识别文字", result.single().text)
    }

    @Test fun agreementAcrossRecognizersOutranksAnIsolatedWrongScriptGuess() {
        val area = Rect(0, 0, 200, 40)
        val result = OcrSelection.merge(listOf(
            OcrCandidate(block("Open menu", area), "latin", .93f),
            OcrCandidate(block("Open menu", area), "japanese", .90f),
            OcrCandidate(block("Open menu", area), "korean", .90f),
            OcrCandidate(block("回日回日", area), "chinese", .80f)
        ))
        assertEquals("Open menu", result.single().text)
    }

    @Test fun adjacentTiltedLinesAreNotMistakenForDuplicateScriptResults() {
        val first = block("First diagonal line", Rect(10, 40, 194, 158))
            .copy(geometry = TextGeometry(102f, 99f, 200f, 20f, 30f))
        val second = block("Second diagonal line", Rect(0, 62, 182, 180))
            .copy(geometry = TextGeometry(90f, 121f, 200f, 20f, 30f))
        val result = OcrSelection.merge(listOf(
            OcrCandidate(first, "latin", .95f), OcrCandidate(second, "latin", .95f),
            OcrCandidate(first.copy(text = "First diagonal line"), "chinese", .90f)
        ))
        assertEquals(2, result.size)
        assertEquals(setOf(first.text, second.text), result.map { it.text }.toSet())
    }

    @Test fun retainsDifferentScriptsOnTheSamePageAndSuppressesParagraphFragments() {
        val paragraph = block("Welcome to your new home\nOpen the menu to continue", Rect(10, 10, 300, 70))
        val result = OcrSelection.merge(listOf(
            OcrCandidate(paragraph, "latin", .96f),
            OcrCandidate(block("Welcome to your new home", Rect(10, 10, 300, 34)), "chinese", .94f),
            OcrCandidate(block("Open the menu to continue", Rect(10, 40, 300, 70)), "korean", .93f),
            OcrCandidate(block("これは日本語です", Rect(10, 100, 220, 130)), "japanese", .91f),
            OcrCandidate(block("안녕하세요", Rect(10, 150, 220, 180)), "korean", .93f),
            OcrCandidate(block("欢迎使用", Rect(10, 200, 220, 230)), "chinese", .95f)
        ))
        assertEquals(4, result.size)
        assertEquals(paragraph.text, result.first().text)
        assertEquals(listOf("これは日本語です", "안녕하세요", "欢迎使用"), result.drop(1).map { it.text })
    }

    @Test fun denseChartKeepsRecognizedRegionsBeyondTheFirstSixty() {
        val candidates = (0 until 80).map { index ->
            OcrCandidate(block("あ $index", Rect(10, index * 30, 100, index * 30 + 20)), "japanese", .9f)
        }
        val result = OcrSelection.merge(candidates.reversed())
        assertEquals(80, result.size)
        assertEquals(candidates.map { it.block.text }, result.map { it.text })
    }

    @Test fun confidentSharedLabelDoesNotEraseTheRestOfAJapaneseParagraph() {
        val paragraph = block("Open\nこれは日本語です", Rect(0, 0, 200, 100))
        val candidates = listOf("latin", "chinese", "korean").map { script ->
            OcrCandidate(block("Open", Rect(0, 0, 80, 20)), script, .99f)
        } + OcrCandidate(paragraph, "japanese", .85f)
        assertEquals(listOf(paragraph), OcrSelection.merge(candidates))
    }

    @Test fun completeParagraphReplacesSeveralConfidentFragmentsWithoutLosingOtherRegions() {
        val paragraph = block("OPEN\nこれは日本語です\nClose", Rect(0, 0, 200, 100))
        val other = block("別の画像", Rect(250, 0, 350, 40))
        val fragments = listOf(
            block("Open", Rect(0, 0, 80, 20)),
            block("Close", Rect(0, 70, 80, 90))
        ).flatMap { fragment ->
            listOf("latin", "chinese", "korean").map { script -> OcrCandidate(fragment, script, .99f) }
        }
        val result = OcrSelection.merge(fragments + listOf(
            OcrCandidate(paragraph, "japanese", .65f), OcrCandidate(other, "japanese", .9f)
        ))
        assertEquals(listOf(paragraph, other), result)
    }

    @Test fun largerConflictingGuessDoesNotReplaceConfidentRecognizedText() {
        val label = block("Open", Rect(0, 0, 80, 20))
        val candidates = listOf("latin", "chinese", "korean").map { script ->
            OcrCandidate(label, script, .99f)
        } + OcrCandidate(block("Close\nこれは日本語です", Rect(0, 0, 200, 100)), "japanese", .65f)
        assertEquals(listOf(label), OcrSelection.merge(candidates))
    }

    @Test fun additionalTextDoesNotReplaceAFragmentThatIsOnlyPartiallyInside() {
        val label = block("Open", Rect(0, 0, 80, 20))
        val candidates = listOf("latin", "chinese", "korean").map { script ->
            OcrCandidate(label, script, .99f)
        } + OcrCandidate(block("Open\nこれは日本語です", Rect(20, 0, 200, 100)), "japanese", .65f)
        assertEquals(listOf(label), OcrSelection.merge(candidates))
    }

    @Test fun rotatedContainmentUsesTheTextPolygonInsteadOfItsBoundingEnvelope() {
        val label = block("Open", Rect(61, 82, 118, 139)).copy(
            geometry = TextGeometry(89.3934f, 110.6066f, 60f, 20f, 45f)
        )
        // The label's envelope is inside the paragraph's envelope, but one quarter of
        // its actual text rectangle lies outside the paragraph along its local Y axis.
        val paragraph = block("Open\nこれは日本語です", Rect(15, 15, 185, 185)).copy(
            geometry = TextGeometry(100f, 100f, 200f, 40f, 45f)
        )
        val candidates = listOf("latin", "chinese", "korean").map { script ->
            OcrCandidate(label, script, .99f)
        } + OcrCandidate(paragraph, "japanese", .65f)
        assertEquals(listOf(label), OcrSelection.merge(candidates))
    }

    @Test fun infersPhysicalCenterAndRightAlignmentFromOriginalLinePositions() {
        val outer = TextGeometry(100f, 100f, 100f, 50f, 0f)
        val longLine = TextGeometry(100f, 85f, 100f, 20f, 0f)
        assertEquals(TextAlignment.CENTER, OcrSelection.alignment(outer, listOf(longLine, TextGeometry(100f, 115f, 50f, 20f, 0f))))
        assertEquals(TextAlignment.END, OcrSelection.alignment(outer, listOf(longLine, TextGeometry(125f, 115f, 50f, 20f, 0f))))
        assertEquals(TextAlignment.START, OcrSelection.alignment(outer, listOf(longLine, TextGeometry(75f, 115f, 50f, 20f, 0f))))
    }

    @Test fun alignmentUsesRotatedLocalCoordinates() {
        val outer = TextGeometry(100f, 100f, 100f, 50f, 90f)
        val result = OcrSelection.alignment(outer, listOf(
            TextGeometry(115f, 100f, 100f, 20f, 90f),
            TextGeometry(85f, 100f, 50f, 20f, 90f)
        ))
        assertEquals(TextAlignment.CENTER, result)
    }

    @Test fun paletteRetainsMeasuredRgbEvenWhenForegroundAndBackgroundHaveSimilarLuminance() {
        val background = Color.rgb(95, 0, 0)
        val foreground = Color.rgb(0, 0, 255)
        val bitmap = Bitmap.createBitmap(100, 60, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(background)
        for (y in 20 until 40) for (x in 35 until 65) bitmap.setPixel(x, y, foreground)
        val colors = FrameAnalysis.colors(bitmap, Rect(20, 15, 80, 45))
        assertEquals(foreground, colors.first)
        assertEquals(background, colors.second)
        bitmap.recycle()
    }

    @Test fun rotatedPaletteDoesNotSampleContrastingCornersOfAxisAlignedEnvelope() {
        val bitmap = Bitmap.createBitmap(180, 180, Bitmap.Config.ARGB_8888)
        val background = Color.rgb(238, 247, 231)
        val foreground = Color.rgb(186, 36, 62)
        val geometry = TextGeometry(90f, 90f, 110f, 24f, 45f)
        val angle = Math.toRadians(45.0)
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
            val localX = (x - 90) * cos(angle) + (y - 90) * sin(angle)
            val localY = -(x - 90) * sin(angle) + (y - 90) * cos(angle)
            bitmap.setPixel(x, y, when {
                abs(localX) < 40 && abs(localY) < 7 -> foreground
                abs(localX) < 60 && abs(localY) < 19 -> background
                else -> Color.BLUE
            })
        }
        val colors = FrameAnalysis.colors(bitmap, Rect(40, 40, 140, 140), geometry)
        assertEquals(foreground, colors.first)
        assertEquals(background, colors.second)
        assertTrue(geometry.width > geometry.height)
        bitmap.recycle()
    }

    private fun block(text: String, bounds: Rect) = ScreenText(text, bounds, Color.BLACK, Color.WHITE, 20f)

    private fun corners(geometry: TextGeometry): Array<Point> {
        val angle = Math.toRadians(geometry.rotationDegrees.toDouble())
        return arrayOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1).map { (horizontal, vertical) ->
            val x = horizontal * geometry.width / 2
            val y = vertical * geometry.height / 2
            Point((geometry.centerX + x * cos(angle) - y * sin(angle)).roundToInt(),
                (geometry.centerY + x * sin(angle) + y * cos(angle)).roundToInt())
        }.toTypedArray()
    }
}
