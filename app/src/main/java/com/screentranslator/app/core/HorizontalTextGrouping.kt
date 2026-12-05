package com.screentranslator.app.core

import android.graphics.Rect
import kotlin.math.abs

/** Conservative geometric proposals for horizontal paragraphs split by native OCR.
 * Call before translation and surface analysis. The caller must veto cross-balloon
 * joins using the original image; proximity alone is not evidence of one paragraph.
 */
internal object HorizontalTextGrouping {
    fun groupParagraphs(
        blocks: List<ScreenText>,
        canJoin: (upper: ScreenText, lower: ScreenText) -> Boolean,
    ): List<ScreenText> {
        val remaining = blocks.sortedWith(compareBy<ScreenText> { it.bounds.top }.thenBy { it.bounds.left }).toMutableList()
        val output = mutableListOf<ScreenText>()
        while (remaining.isNotEmpty()) {
            val first = remaining.removeAt(0)
            if (!eligible(first)) { output += first; continue }
            val paragraph = mutableListOf(first)
            while (true) {
                val upper = paragraph.last()
                val next = remaining.indices.filter { index ->
                    val lower = remaining[index]
                    compatible(first, lower) && compatible(upper, lower) && adjacent(upper, lower)
                }.minWithOrNull(compareBy<Int> { remaining[it].bounds.top - upper.bounds.bottom }
                    .thenBy { abs(remaining[it].bounds.exactCenterX() - upper.bounds.exactCenterX()) }) ?: break
                val lower = remaining[next]
                // Do not skip a nearer blocked row and jump across its separator.
                if (!canJoin(upper, lower)) break
                paragraph += remaining.removeAt(next)
            }
            output += if (paragraph.size == 1) first else merge(paragraph)
        }
        return output.sortedWith(compareBy<ScreenText> { it.bounds.top }.thenBy { it.bounds.left })
    }

    private fun eligible(block: ScreenText): Boolean {
        if (block.writingDirection != WritingDirection.HORIZONTAL || block.translated.isNotBlank() || block.text.isBlank()) return false
        val geometry = block.geometry
        if (!geometry.rotationDegrees.isFinite() || abs(geometry.rotationDegrees) > 3f ||
            !geometry.centerX.isFinite() || !geometry.centerY.isFinite() ||
            !geometry.width.isFinite() || !geometry.height.isFinite() || geometry.width <= 0f || geometry.height <= 0f ||
            block.bounds.width() <= 0 || block.bounds.height() <= 0) return false
        // A stack of single CJK glyphs can be a missed vertical column. Do not turn
        // those square glyph boxes into a purported horizontal paragraph.
        return block.bounds.width() >= glyphSize(block) * 1.4f
    }

    private fun compatible(anchor: ScreenText, candidate: ScreenText): Boolean {
        if (!eligible(candidate) || anchor.targetLanguageTag != candidate.targetLanguageTag) return false
        val firstSize = glyphSize(anchor)
        val secondSize = glyphSize(candidate)
        val size = minOf(firstSize, secondSize)
        if (maxOf(firstSize, secondSize) > size * 1.3f ||
            abs(anchor.geometry.rotationDegrees - candidate.geometry.rotationDegrees) > 1.5f) return false
        val a = anchor.bounds
        val b = candidate.bounds
        val intersection = minOf(a.right, b.right) - maxOf(a.left, b.left)
        val union = maxOf(a.right, b.right) - minOf(a.left, b.left)
        if (intersection <= 0 || intersection < union * .55f) return false
        val tolerance = size * .5f
        return abs(a.left - b.left) <= tolerance || abs(a.right - b.right) <= tolerance ||
            abs(a.exactCenterX() - b.exactCenterX()) <= tolerance
    }

    private fun adjacent(upper: ScreenText, lower: ScreenText): Boolean {
        if (lower.bounds.top <= upper.bounds.top) return false
        val size = minOf(glyphSize(upper), glyphSize(lower))
        val gap = lower.bounds.top - upper.bounds.bottom
        // Small rounded-box overlap is harmless; large overlap is an alternative
        // recognition of the same line, which belongs to OCR deduplication instead.
        return gap >= -size * .15f && gap <= size
    }

    private fun merge(paragraph: List<ScreenText>): ScreenText {
        val bounds = Rect(paragraph.first().bounds)
        paragraph.drop(1).forEach { bounds.union(it.bounds) }
        val text = buildString {
            paragraph.forEach { block ->
                if (isNotEmpty() && last() != '\n' && last() != '\r' &&
                    block.text.firstOrNull() != '\n' && block.text.firstOrNull() != '\r') append('\n')
                append(block.text)
            }
        }
        val lineWeights = paragraph.map { it.lineCount.coerceAtLeast(1) }
        val sourceLines = lineWeights.sum()
        val explicitLines = text.replace("\r\n", "\n").replace('\r', '\n').count { it == '\n' } + 1
        val lineHeight = paragraph.indices.sumOf { glyphSize(paragraph[it]).toDouble() * lineWeights[it] }.toFloat() / sourceLines
        return paragraph.first().copy(
            text = text,
            bounds = bounds,
            // Only small baseline noise was accepted; target glyphs remain upright.
            geometry = TextGeometry.fromBounds(bounds),
            lineHeight = lineHeight,
            lineCount = maxOf(sourceLines, explicitLines),
            alignment = alignment(paragraph, lineHeight),
            surface = null, // Previously estimated per-block layout/erasure cannot describe the merged paragraph.
        )
    }

    private fun alignment(paragraph: List<ScreenText>, glyphSize: Float): TextAlignment {
        fun spread(values: List<Float>) = values.maxOrNull()!! - values.minOrNull()!!
        val left = spread(paragraph.map { it.bounds.left.toFloat() })
        val right = spread(paragraph.map { it.bounds.right.toFloat() })
        val center = spread(paragraph.map { it.bounds.exactCenterX() })
        val tolerance = glyphSize * .5f
        return when {
            center <= tolerance && left > tolerance && right > tolerance -> TextAlignment.CENTER
            right <= tolerance && left > tolerance -> TextAlignment.END
            left <= tolerance && right > tolerance -> TextAlignment.START
            paragraph.map { it.alignment }.distinct().size == 1 -> paragraph.first().alignment
            else -> TextAlignment.START
        }
    }

    private fun glyphSize(block: ScreenText): Float = block.lineHeight.takeIf { it.isFinite() && it > 1f }
        ?: (block.bounds.height().toFloat() / block.lineCount.coerceAtLeast(1)).coerceAtLeast(1f)
}
