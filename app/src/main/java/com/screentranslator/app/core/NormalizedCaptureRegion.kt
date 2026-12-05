package com.screentranslator.app.core

import android.graphics.Rect
import kotlin.math.roundToInt

/** Fractions of the physical display, independent of the screenshot's pixel size. */
data class NormalizedCaptureRegion(val left: Float, val top: Float, val right: Float, val bottom: Float) {
    init {
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f &&
            left < right && top < bottom)
    }

    fun encode(): String = "$PREFIX$left,$top,$right,$bottom"

    fun bounds(width: Int, height: Int): Rect {
        require(width > 0 && height > 0)
        val x = (left * width).roundToInt().coerceAtMost(width - 1)
        val y = (top * height).roundToInt().coerceAtMost(height - 1)
        return Rect(x, y, (right * width).roundToInt().coerceAtLeast(x + 1),
            (bottom * height).roundToInt().coerceAtLeast(y + 1))
    }

    companion object {
        private const val PREFIX = "custom:"

        fun decode(mode: String): NormalizedCaptureRegion? {
            if (!mode.startsWith(PREFIX)) return null
            val parts = mode.substring(PREFIX.length).split(',', limit = 5)
            if (parts.size != 4) return null
            val (left, top, right, bottom) = parts.map { it.toFloatOrNull() ?: return null }
            return runCatching { NormalizedCaptureRegion(left, top, right, bottom) }.getOrNull()
        }
    }
}
