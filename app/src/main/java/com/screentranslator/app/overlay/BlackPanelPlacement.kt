package com.screentranslator.app.overlay

import android.graphics.RectF
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.ScreenText
import kotlin.math.abs

/** Places complete panel boxes in one frame while keeping each panel near its own text. */
internal object BlackPanelPlacement {
    fun arrange(
        blocks: List<ScreenText>,
        placement: CapturePlacement,
        fontSize: Float,
        prepare: (index: Int, maxPanelWidth: Float?) -> RenderDecision,
    ): List<RenderDecision> {
        val occupied = mutableListOf<RectF>()
        val viewport = placement.viewport
        val font = fontSize.takeIf { it.isFinite() && it > 0f } ?: 16f
        val gap = maxOf(1f, font * .16f)
        val viewportShortEdge = viewport?.let { minOf(it.width(), it.height()) } ?: Float.POSITIVE_INFINITY
        val maxShift = minOf(font * 2.75f, viewportShortEdge * .18f)
        val anchors = blocks.map { block ->
            if (block.bounds.isEmpty) null else RectF(
                placement.offsetX + block.bounds.left * placement.scale,
                placement.offsetY + block.bounds.top * placement.scale,
                placement.offsetX + block.bounds.right * placement.scale,
                placement.offsetY + block.bounds.bottom * placement.scale,
            ).takeIf { it.isUsable() }
        }

        return blocks.indices.map { index ->
            val initial = prepare(index, null)
            val initialPanel = initial.prepared ?: return@map initial
            val initialBox = initialPanel.box()
            val candidates = mutableListOf(Candidate(initial, initialBox))
            val neighboringText = anchors.mapIndexedNotNull { other, anchor -> anchor.takeIf { other != index } }
            fun avoidsNeighborText(box: RectF) = neighboringText.none { anchor ->
                box.contains(anchor.centerX(), anchor.centerY())
            }
            fun fits(box: RectF) = box.isUsable() && AdaptiveDisplayBounds.inside(box, viewport) &&
                occupied.none { it.collides(box, gap) }
            fun accept(candidate: Candidate): RenderDecision {
                occupied.add(candidate.box)
                return candidate.decision
            }
            if (fits(initialBox) && avoidsNeighborText(initialBox)) return@map accept(candidates.first())

            val readableWidth = minOf(initialBox.width(), font * 4.5f)
            for (width in compactScales.map { maxOf(readableWidth, initialBox.width() * it) }.distinct()) {
                if (width >= initialBox.width() - GAP_TOLERANCE) continue
                val prepared = prepare(index, width)
                val panel = prepared.prepared ?: continue
                if (!panel.isComplete()) continue
                val box = panel.box()
                if (box.width() > width + GAP_TOLERANCE) continue
                val candidate = Candidate(prepared.copy(status = RenderingStatus.DISPLAYED_ADAPTED), box)
                if (fits(box) && avoidsNeighborText(box)) return@map accept(candidate)
                candidates.add(candidate)
            }

            var nearest: OffsetCandidate? = null
            var fallback: OffsetCandidate? = null
            for (candidate in candidates) {
                val box = candidate.box
                if (!box.isUsable()) continue
                val nearby = RectF(box).apply { inset(-maxShift, -maxShift) }
                val obstacles = (occupied + neighboringText).filter { it.collides(nearby, gap) }
                val horizontal = listOf(0f) + obstacles.flatMap {
                    listOf(it.left - gap - box.right, it.right + gap - box.left)
                }
                val vertical = listOf(0f) + obstacles.flatMap {
                    listOf(it.top - gap - box.bottom, it.bottom + gap - box.top)
                }
                for (x in horizontal.distinct().filter { abs(it) <= maxShift }) {
                    for (y in vertical.distinct().filter { abs(it) <= maxShift }) {
                        val distance = x * x + y * y
                        if (distance > maxShift * maxShift) continue
                        val movedBox = RectF(box).apply { offset(x, y) }
                        if (!fits(movedBox)) continue
                        val preferred = avoidsNeighborText(movedBox)
                        if (preferred && distance >= (nearest?.distance ?: Float.POSITIVE_INFINITY)) continue
                        if (!preferred && fallback?.let {
                                distance > it.distance || distance == it.distance && movedBox.area() >= it.candidate.box.area()
                            } == true) continue
                        val moved = if (distance == 0f) candidate else candidate.shifted(x, y, movedBox)
                        val result = OffsetCandidate(moved, distance)
                        if (preferred) nearest = result else fallback = result
                    }
                }
            }
            val placed = (nearest ?: fallback)?.candidate
            if (placed != null) accept(placed) else RenderDecision(null, RenderingStatus.PANEL_NOT_PLACED)
        }
    }

    private data class Candidate(val decision: RenderDecision, val box: RectF) {
        fun shifted(x: Float, y: Float, bounds: RectF): Candidate {
            val panel = requireNotNull(decision.prepared)
            return Candidate(decision.copy(
                prepared = panel.copy(centerX = panel.centerX + x, centerY = panel.centerY + y),
                status = RenderingStatus.DISPLAYED_ADAPTED,
            ), bounds)
        }
    }

    private data class OffsetCandidate(val candidate: Candidate, val distance: Float)

    private fun TranslatedTextBlock.box(): RectF =
        AdaptiveDisplayBounds.envelope(centerX, centerY, width, height, rotationDegrees)

    private fun TranslatedTextBlock.isComplete(): Boolean = layout.lineCount > 0 &&
        layout.getLineEnd(layout.lineCount - 1) >= layout.text.length &&
        (0 until layout.lineCount).none { layout.getEllipsisCount(it) > 0 }

    private fun RectF.area(): Float = width() * height()

    private fun RectF.isUsable(): Boolean = !isEmpty && left.isFinite() && top.isFinite() &&
        right.isFinite() && bottom.isFinite()

    private fun RectF.collides(other: RectF, gap: Float): Boolean =
        left < other.right + gap - GAP_TOLERANCE && right > other.left - gap + GAP_TOLERANCE &&
            top < other.bottom + gap - GAP_TOLERANCE && bottom > other.top - gap + GAP_TOLERANCE

    private val compactScales = listOf(.82f, .66f, .52f)
    private const val GAP_TOLERANCE = .01f
}
