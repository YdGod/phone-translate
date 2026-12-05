package com.screentranslator.app.core

import java.text.Normalizer

/** Tracks recognized text in a selected area independently of background motion. */
internal class RegionTextGate {
    enum class Change { SAME, CHANGED, CLEARED }

    private var activeText = ""
    private var possibleCorrection: String? = null
    private var emptyObservations = 0

    fun observe(texts: List<String>): Change {
        val text = normalize(texts)
        if (text.isNotEmpty()) {
            emptyObservations = 0
            if (text == activeText) {
                possibleCorrection = null
                return Change.SAME
            }
            // A moving background can make OCR lose a glyph or a short word for one frame.
            // Require the same small change twice; accept a substantially new line immediately.
            if (possibleCorrection != text && isSmallEdit(text)) {
                possibleCorrection = text
                return Change.SAME
            }
            activeText = text
            possibleCorrection = null
            return Change.CHANGED
        }

        possibleCorrection = null
        if (activeText.isEmpty()) return Change.SAME
        emptyObservations++
        if (emptyObservations < 2) return Change.SAME
        reset()
        return Change.CLEARED
    }

    fun reset() {
        activeText = ""
        possibleCorrection = null
        emptyObservations = 0
    }

    private fun isSmallEdit(text: String): Boolean {
        val prefix = activeText.commonPrefixWith(text).length
        val suffix = activeText.drop(prefix).commonSuffixWith(text.drop(prefix)).length
        val unchanged = prefix + suffix
        val changed = maxOf(activeText.length, text.length) - unchanged
        return unchanged >= 2 && changed <= (unchanged / 4).coerceIn(1, 5)
    }

    private fun normalize(texts: List<String>): String {
        val text = Normalizer.normalize(texts.joinToString(" "), Normalizer.Form.NFKC)
        return buildString {
            var previous = -1
            var pendingSpace = false
            text.codePoints().forEach { point ->
                if (Character.isWhitespace(point) || Character.isSpaceChar(point)) {
                    pendingSpace = previous >= 0
                } else {
                    // Ignore OCR block and line splits inside Chinese and Japanese text.
                    if (pendingSpace && !(VerticalTextRecovery.isCjk(previous) && VerticalTextRecovery.isCjk(point))) {
                        append(' ')
                    }
                    appendCodePoint(point)
                    previous = point
                    pendingSpace = false
                }
            }
        }
    }
}
