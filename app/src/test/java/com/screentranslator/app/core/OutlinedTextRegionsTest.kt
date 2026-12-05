package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Region proposals are only geometric evidence. These tests do not pretend to validate OCR text. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class OutlinedTextRegionsTest {
    @Test fun connectedOutlinedColumnsCanBeProposedWithoutAnyRecognizedBoxes() {
        val source = darkImage(240, 280)
        try {
            val words = outlinedColumns(source, 60, 55, connected = true)
            val proposals = OutlinedTextRegions.propose(source)
            assertTrue("the whole multi-column text interval must be available to the later OCR pass: $proposals",
                proposals.any { it.bounds.contains(words) })
            assertTrue(proposals.all { it.evidence >= 3 && it.glyphHeight > 0f && it.score > 0f })
        } finally { source.recycle() }
    }

    @Test fun separatedGlyphsAreGroupedWithoutDependingOnTheBottomRightCorner() {
        for ((left, top) in listOf(25 to 28, 170 to 38, 40 to 190, 175 to 180)) {
            val source = darkImage(320, 340)
            try {
                val words = outlinedColumns(source, left, top, connected = false)
                assertTrue("arbitrary text location $words should remain a proposal",
                    OutlinedTextRegions.propose(source).any { it.bounds.contains(words) })
            } finally { source.recycle() }
        }
    }

    @Test fun reliableKnownCoverageSuppressesRedundantPassButFragmentsDoNotHideTheRest() {
        val source = darkImage(240, 280)
        try {
            val words = outlinedColumns(source, 60, 55, connected = true)
            assertTrue(OutlinedTextRegions.propose(source, knownBounds = listOf(words)).isEmpty())
            val fragment = Rect(words.left, words.top, words.left + 14, words.top + 14)
            assertTrue(OutlinedTextRegions.propose(source, knownBounds = listOf(fragment)).any { it.bounds.contains(words) })
        } finally { source.recycle() }
    }

    @Test fun duplicateAndShiftedModelBoxesDoNotCountTheSameHalfParagraphTwice() {
        val source = darkImage(240, 280)
        try {
            val words = outlinedColumns(source, 60, 55, connected = true)
            val half = Rect(words.left, words.top, words.centerX(), words.bottom)
            val once = OutlinedTextRegions.propose(source, knownBounds = listOf(half))
            assertTrue(once.any { it.bounds.contains(words) })
            assertEquals("repeating one model's detection adds no known coverage", once,
                OutlinedTextRegions.propose(source, knownBounds = listOf(half, Rect(half), Rect(half))))
            val shifted = Rect(half).apply { offset(2, 0) }
            assertTrue("overlapping script boxes still leave the other half unrecognized",
                OutlinedTextRegions.propose(source, knownBounds = listOf(half, shifted))
                    .any { it.bounds.contains(words) })
        } finally { source.recycle() }
    }

    @Test fun distinctKnownFragmentsTogetherCoveringTheParagraphSuppressRedundantDiscovery() {
        val source = darkImage(240, 280)
        try {
            val words = outlinedColumns(source, 60, 55, connected = true)
            val upper = Rect(words.left, words.top, words.right, words.centerY() + 2)
            val lower = Rect(words.left, words.centerY() - 2, words.right, words.bottom)
            assertTrue("true combined coverage should still avoid extra OCR views",
                OutlinedTextRegions.propose(source, knownBounds = listOf(upper, lower)).isEmpty())
        } finally { source.recycle() }
    }

    @Test fun aJoinedBrightHighlightDoesNotRequireEveryCharacterToBeASeparateComponent() {
        val source = darkImage(260, 300)
        try {
            val words = outlinedColumns(source, 70, 90, connected = true)
            // A bright garment/highlight joins the two right columns above the text.
            val canvas = Canvas(source)
            val paint = Paint().apply { color = Color.WHITE }
            canvas.drawRect(90f, 65f, 126f, 93f, paint)
            val proposals = OutlinedTextRegions.propose(source)
            assertTrue("unjoined left column should seed neighboring columns: $proposals",
                proposals.any { it.bounds.contains(words) })
        } finally { source.recycle() }
    }

    @Test fun blankPanelsBordersAndSingleIconsDoNotCreateTextProposals() {
        val source = darkImage(300, 360)
        try {
            assertTrue(OutlinedTextRegions.propose(source).isEmpty())
            val canvas = Canvas(source)
            val paint = Paint().apply { color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = 2f }
            canvas.drawRect(25f, 25f, 65f, 185f, paint)
            canvas.drawRect(100f, 25f, 275f, 30f, paint)
            glyph(canvas, 150, 220, 18)
            assertTrue("long borders and one decorative glyph are not repeated lettering", OutlinedTextRegions.propose(source).isEmpty())
            source.eraseColor(Color.WHITE)
            assertTrue(OutlinedTextRegions.propose(source).isEmpty())
        } finally { source.recycle() }
    }

    @Test fun requestedRegionLimitsOutputAndPlanningNeverChangesInputPixels() {
        val source = darkImage(380, 330)
        try {
            val words = outlinedColumns(source, 210, 140, connected = true)
            outlinedColumns(source, 40, 35, connected = true)
            val before = source.copy(Bitmap.Config.ARGB_8888, false)
            try {
                val area = Rect(190, 120, 300, 270)
                val result = OutlinedTextRegions.propose(source, area)
                assertTrue(result.any { it.bounds.contains(words) })
                assertTrue(result.all { area.contains(it.bounds) })
                assertTrue("region detection must not modify the captured input", source.sameAs(before))
                assertTrue(OutlinedTextRegions.propose(source, Rect(-20, -20, -1, -1)).isEmpty())
            } finally { before.recycle() }
        } finally { source.recycle() }
    }

    @Test fun proposalsAreDeterministicAndStrictlyBudgeted() {
        val source = darkImage(480, 480)
        try {
            outlinedColumns(source, 25, 30, connected = true)
            outlinedColumns(source, 205, 170, connected = true)
            outlinedColumns(source, 370, 330, connected = true)
            val first = OutlinedTextRegions.propose(source, maxRegions = 99)
            assertEquals(2, first.size)
            assertEquals(first, OutlinedTextRegions.propose(source, maxRegions = 99))
            assertEquals(1, OutlinedTextRegions.propose(source, maxRegions = 1).size)
            assertTrue(OutlinedTextRegions.propose(source, maxRegions = 0).isEmpty())
        } finally { source.recycle() }
    }

    @Test fun outputCoordinatesScaleWithTheImageRatherThanUsingFixedPixelLocations() {
        val original = darkImage(240, 280)
        try {
            val words = outlinedColumns(original, 75, 95, connected = true)
            val large = Bitmap.createScaledBitmap(original, 1680, 1960, false)
            try {
                val scaled = Rect(words.left * 7, words.top * 7, words.right * 7, words.bottom * 7)
                val regions = OutlinedTextRegions.propose(large)
                assertTrue("bounded analysis must map its result back to original coordinates: $regions",
                    regions.any { it.bounds.contains(scaled) })
                assertTrue(regions.all { Rect(0, 0, large.width, large.height).contains(it.bounds) })
            } finally { large.recycle() }
        } finally { original.recycle() }
    }

    private fun darkImage(width: Int, height: Int) = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
        eraseColor(Color.rgb(15, 17, 20))
    }

    @Test fun discoveryGetsIndependentBoundedViewsAndDoesNotTrustOneLetterAsFullCoverage() {
        val image = darkImage(240, 280)
        try {
            val bounds = outlinedColumns(image, 60, 55, connected = true)
            fun candidate(text: String) = OcrCandidate(ScreenText(text, bounds, Color.WHITE, Color.BLACK, 14f), "japanese", .99f)
            val plans = OcrEnhancement.discoveryPlan(image, listOf(candidate("I")), "full")
            for (script in listOf("chinese", "japanese")) {
                assertEquals(plans.filter { it.script == script },
                    OcrEnhancement.discoveryPlan(image, listOf(candidate("I")), "full", script))
            }
            for (script in listOf("latin", "korean")) {
                assertTrue(OcrEnhancement.discoveryPlan(image, emptyList(), "full", script).isEmpty())
            }
            assertTrue(plans.isNotEmpty())
            assertTrue(plans.size <= 6)
            assertEquals(setOf("japanese", "chinese"), plans.map { it.script }.toSet())
            assertEquals(setOf(OcrVariantInput.Mode.GRAYSCALE, OcrVariantInput.Mode.INVERT), plans.map { it.mode }.toSet())
            assertTrue(plans.all { it.discoveryBounds != null && it.area.contains(it.discoveryBounds!!) })
            assertTrue(OcrEnhancement.discoveryPlan(image, listOf(candidate("完整识别文字")), "full").isEmpty())
        } finally { image.recycle() }
    }

    @Test fun grayscaleProbeKeepsThinHollowStrokeInteriorsInsteadOfClosingThem() {
        val image = darkImage(80, 80)
        try {
            glyph(Canvas(image), 20, 20, 14)
            val original = image.copy(Bitmap.Config.ARGB_8888, false)
            val input = OcrVariantInput.prepare(image, Rect(10, 10, 50, 50), OcrVariantInput.Mode.GRAYSCALE, 1f)
            try {
                assertTrue(Color.red(input.bitmap.getPixel(17, 17)) < 50)
                assertEquals(Color.WHITE, input.bitmap.getPixel(10, 10))
                assertTrue(image.sameAs(original))
            } finally { input.close(); original.recycle() }
        } finally { image.recycle() }
    }

    private fun outlinedColumns(image: Bitmap, left: Int, top: Int, connected: Boolean): Rect {
        val canvas = Canvas(image)
        val size = 14
        val pitch = if (connected) 16 else 21
        val white = Paint().apply { color = Color.WHITE }
        for (column in 0..2) for (row in 0..5) {
            val x = left + column * 20
            val y = top + row * pitch
            glyph(canvas, x, y, size)
            if (connected && row < 5) canvas.drawRect(x + 6f, y + size.toFloat(), x + 7f, y + pitch.toFloat(), white)
        }
        return Rect(left, top, left + 54, top + 5 * pitch + size)
    }

    private fun glyph(canvas: Canvas, left: Int, top: Int, size: Int) {
        val paint = Paint().apply { color = Color.WHITE }
        canvas.drawRect(left.toFloat(), top.toFloat(), (left + size).toFloat(), (top + size).toFloat(), paint)
        paint.color = Color.rgb(15, 17, 20)
        canvas.drawRect(left + 2f, top + 2f, left + size - 2f, top + size - 2f, paint)
    }
}
