package com.screentranslator.app.core

import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.floor

/**
 * Joins columns that the caller has already confirmed contain upright vertical glyphs.
 * Rotation alone is not such evidence: a sideways horizontal label must not enter here.
 */
internal object VerticalTextGrouping {
    fun groupConfirmedColumns(
        columns: List<ScreenText>,
        canJoin: (right: ScreenText, left: ScreenText) -> Boolean = { _, _ -> true },
    ): List<ScreenText> = proposeGroups(columns, canJoin).map(::uprightParagraph)
        .sortedWith(compareBy<ScreenText> { it.bounds.top }.thenBy { it.bounds.left })

    /** Geometry-only proposals: callers must verify upright glyphs before using the result. */
    fun proposeGroups(columns: List<ScreenText>, canJoin: (ScreenText, ScreenText) -> Boolean = { _, _ -> true }): List<List<ScreenText>> {
        val remaining = columns.sortedWith(
            compareByDescending<ScreenText> { it.bounds.exactCenterX() }.thenBy { it.bounds.top }
        ).toMutableList()
        val groups = mutableListOf<List<ScreenText>>()
        while (remaining.isNotEmpty()) {
            val first = remaining.removeAt(0)
            val group = mutableListOf(first)
            while (true) {
                val right = group.last()
                val next = remaining.indexOfFirst { left ->
                    adjacent(right, left) && sameRow(first, left) && canJoin(right, left)
                }
                if (next < 0) break
                group += remaining.removeAt(next)
            }
            groups += group.toList()
        }
        return groups
    }

    private fun sameRow(first: ScreenText, second: ScreenText): Boolean {
        val firstWidth = glyphSize(first)
        val secondWidth = glyphSize(second)
        val glyphSize = minOf(firstWidth, secondWidth)
        if (glyphSize <= 0f || maxOf(firstWidth, secondWidth) > glyphSize * 1.45f) return false
        if (abs(first.bounds.top - second.bounds.top) > glyphSize * .8f) return false
        val overlap = minOf(first.bounds.bottom, second.bounds.bottom) - maxOf(first.bounds.top, second.bounds.top)
        val shorterHeight = minOf(first.bounds.height(), second.bounds.height())
        return shorterHeight > 0 && overlap >= shorterHeight * .7f
    }

    private fun adjacent(right: ScreenText, left: ScreenText): Boolean {
        if (left.bounds.exactCenterX() >= right.bounds.exactCenterX() || !sameRow(right, left)) return false
        val glyphSize = minOf(glyphSize(right), glyphSize(left))
        val gap = right.bounds.left - left.bounds.right
        // A little overlap is normal after OCR rounds bounding boxes. Large overlap is
        // an alternative recognition of the same column, not the next reading column.
        return gap >= -glyphSize * .25f && gap <= glyphSize * .8f
    }

    private fun uprightParagraph(columns: List<ScreenText>): ScreenText {
        val bounds = Rect(columns.first().bounds)
        columns.drop(1).forEach { bounds.union(it.bounds) }
        val widths = columns.map(::glyphSize).sorted()
        val middle = widths.size / 2
        val glyphSize = if (widths.size % 2 == 0) (widths[middle - 1] + widths[middle]) / 2f else widths[middle]
        // Column width estimates an upright glyph's height. A column's full length is
        // not a font size; derive horizontal row capacity for the existing text fitter.
        val rows = floor(bounds.height() / glyphSize).toInt().coerceAtLeast(1)
        return columns.first().copy(
            text = columns.joinToString("") { it.text.replace("\r", "").replace("\n", "").trim() },
            bounds = bounds,
            geometry = TextGeometry.fromBounds(bounds),
            lineHeight = glyphSize,
            lineCount = if (columns.any { it.writingDirection == WritingDirection.VERTICAL }) columns.sumOf { it.lineCount.coerceAtLeast(1) } else rows,
            alignment = TextAlignment.START,
        )
    }

    private fun glyphSize(block: ScreenText): Float = if (block.writingDirection == WritingDirection.VERTICAL)
        block.lineHeight.takeIf { it.isFinite() && it > 1f } ?: block.bounds.width().toFloat().coerceAtLeast(1f)
        else block.bounds.width().toFloat().coerceAtLeast(1f)
}
