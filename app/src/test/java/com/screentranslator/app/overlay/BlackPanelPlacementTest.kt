package com.screentranslator.app.overlay

import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.ScreenText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BlackPanelPlacementTest {
    @Test fun completeCompactCandidateFitsAtItsOwnSource() {
        val viewport = RectF(10f, 20f, 330f, 420f)
        val blocks = listOf(block(100, 120), block(206, 120))
        val decisions = arrange(blocks, viewport) { index, cap ->
            panel(blocks[index], minOf(130f, cap ?: 130f), 25f)
        }

        assertEquals(RenderingStatus.DISPLAYED, decisions[0].status)
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decisions[1].status)
        assertEquals(206f, requireNotNull(decisions[1].prepared).centerX, .001f)
        assertTrue(requireNotNull(decisions[1].prepared).width < 130f)
        assertSeparateAndInside(decisions, viewport)
    }

    @Test fun clippedRightEdgeUsesNearbyVerticalSpaceAndKeepsSourceCleanup() {
        val viewport = RectF(40f, 80f, 200f, 200f)
        val blocks = listOf(block(160, 117), block(160, 136))
        val original = blocks.map { panel(it, 80f, 25f) }
        val decisions = arrange(blocks, viewport) { index, _ -> original[index] }

        val shifted = requireNotNull(decisions[1].prepared)
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decisions[1].status)
        assertEquals(160f, shifted.centerX, .001f)
        assertTrue(shifted.centerY > 136f && shifted.centerY <= 158f)
        assertSame(requireNotNull(original[1].prepared).sourceBacking, shifted.sourceBacking)
        assertSeparateAndInside(decisions, viewport)
    }

    @Test fun impossiblePlacementKeepsOneVisibleAndDoesNotCleanTheSkippedSource() {
        val viewport = RectF(70f, 90f, 164f, 184f)
        val blocks = listOf(block(117, 137, "First"), block(117, 137, "Second"))
        val decisions = arrange(blocks, viewport) { index, _ -> panel(blocks[index], 88f, 88f) }

        assertTrue(decisions[0].status.isDisplayed)
        assertEquals("First", requireNotNull(decisions[0].prepared).layout.text.toString())
        assertEquals(RenderingStatus.PANEL_NOT_PLACED, decisions[1].status)
        assertNull(decisions[1].prepared)
        assertSeparateAndInside(decisions, viewport)
    }

    @Test fun prefersACompleteNearbyPanelOverAnEllipsizedCompactVersion() {
        val viewport = RectF(0f, 0f, 260f, 80f)
        val blocks = listOf(block(65, 40), block(160, 40, "A complete caption with several words"))
        val decisions = arrange(blocks, viewport) { index, cap ->
            val candidate = panel(blocks[index], minOf(100f, cap ?: 100f), 48f, ellipsize = cap != null)
            if (cap != null && index == 1) {
                assertTrue(requireNotNull(candidate.prepared).layout.getEllipsisCount(0) > 0)
            }
            candidate
        }

        val resolved = requireNotNull(decisions[1].prepared)
        assertEquals(100f, resolved.width, .001f)
        assertTrue(resolved.centerX > 160f && resolved.centerX < 175f)
        assertTrue((0 until resolved.layout.lineCount).none { resolved.layout.getEllipsisCount(it) > 0 })
        assertSeparateAndInside(decisions, viewport)
    }

    @Test fun adjacentShortPanelsStayStableAndDoNotRequestCompaction() {
        val viewport = RectF(4f, 16f, 356f, 600f)
        val blocks = listOf(block(80, 160, "One"), block(141, 163, "Two"))
        val originals = blocks.map { panel(it, 50f, 22f) }
        fun prepareFrame() = arrange(blocks, viewport) { index, width ->
            assertNull(width)
            originals[index]
        }

        val first = prepareFrame()
        val second = prepareFrame()
        assertEquals(originals, first)
        assertEquals(first, second)
        assertSeparateAndInside(first, viewport)
    }

    private fun arrange(blocks: List<ScreenText>, viewport: RectF, prepare: (Int, Float?) -> RenderDecision) =
        BlackPanelPlacement.arrange(blocks, CapturePlacement(1f, 0f, 0f, 360f, viewport), 16f, prepare)

    private fun block(x: Int, y: Int, translation: String = "Text") = ScreenText(
        "Original", Rect(x - 5, y - 4, x + 5, y + 4), Color.BLACK, Color.WHITE, 12f, translation,
    )

    private fun panel(block: ScreenText, width: Float, height: Float, ellipsize: Boolean = false): RenderDecision {
        val paint = TextPaint().apply { textSize = 16f }
        val layout = StaticLayout.Builder.obtain(block.translated, 0, block.translated.length, paint, width.toInt())
            .apply { if (ellipsize) setMaxLines(1).setEllipsize(TextUtils.TruncateAt.END) }.build()
        return RenderDecision(TranslatedTextBlock(
            block.bounds.exactCenterX(), block.bounds.exactCenterY(), width, height, 0f, Color.WHITE, 0f,
            layout, RectF(), 0f, 0f, sourceBacking = RectF(block.bounds), panelColor = Color.BLACK,
        ), RenderingStatus.DISPLAYED)
    }

    private fun assertSeparateAndInside(decisions: List<RenderDecision>, viewport: RectF) {
        val boxes = decisions.mapNotNull { decision -> decision.prepared?.let { panel ->
            RectF(panel.centerX - panel.width / 2, panel.centerY - panel.height / 2,
                panel.centerX + panel.width / 2, panel.centerY + panel.height / 2)
        } }
        for (index in boxes.indices) {
            assertTrue(AdaptiveDisplayBounds.inside(boxes[index], viewport))
            for (other in boxes.drop(index + 1)) {
                assertFalse(RectF.intersects(RectF(boxes[index]).apply { inset(-1f, -1f) }, other))
            }
        }
    }
}
