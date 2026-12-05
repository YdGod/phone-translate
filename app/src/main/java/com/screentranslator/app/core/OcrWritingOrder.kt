package com.screentranslator.app.core

import android.graphics.Rect
import kotlin.math.abs

/** ML Kit's line angle describes a reading baseline, not necessarily rotated CJK glyphs. */
internal object OcrWritingOrder {
    data class Line(val text: String, val bounds: Rect, val geometry: TextGeometry)

    fun normalize(block: ScreenText, lines: List<Line>): ScreenText {
        if (lines.isEmpty()) return block
        val allLetters = block.text.codePoints().filter { Character.isLetterOrDigit(it) }.toArray()
        val cjk = allLetters.count(VerticalTextRecovery::isCjk)
        if (cjk == 0 || cjk < allLetters.size * .45) return block
        val vertical = lines.filter { abs(it.geometry.rotationDegrees) in 65f..115f }
        val verticalWeight = vertical.sumOf { it.text.codePointCount(0, it.text.length) }
        if (verticalWeight < block.text.filterNot(Char::isWhitespace).codePointCount(0, block.text.filterNot(Char::isWhitespace).length) * .6) return block
        val sizes = vertical.map { it.geometry.height }.filter { it.isFinite() && it > 1f }.sorted()
        if (sizes.isEmpty()) return block
        val glyphSize = sizes[sizes.size / 2]
        val body = vertical.filter { it.geometry.height >= glyphSize * .55f }
        if (body.isEmpty()) return block
        // Sort columns inside a native OCR paragraph before translation. High OCR
        // confidence must not preserve a wrong left-to-right column order.
        val ordered = body.sortedWith(compareByDescending<Line> { it.bounds.exactCenterX() }.thenBy { it.bounds.top })
        return block.copy(
            text = ordered.joinToString("") { it.text.replace("\r", "").replace("\n", "").trim() },
            geometry = TextGeometry.fromBounds(block.bounds),
            lineHeight = glyphSize,
            lineCount = body.size,
            alignment = TextAlignment.START,
            writingDirection = WritingDirection.VERTICAL,
        )
    }
}
