package com.screentranslator.app.core

import android.graphics.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/** Readability for the actual foreground/background paint pair; source pixels are untouched.
 * Relative luminance follows WCAG's sRGB definition:
 * https://www.w3.org/WAI/WCAG22/Understanding/contrast-minimum.html
 */
object TextContrast {
    const val MINIMUM_RATIO = 4.5
    private val linear = DoubleArray(256) { value ->
        val channel = value / 255.0
        if (channel <= .04045) channel / 12.92 else ((channel + .055) / 1.055).pow(2.4)
    }

    fun luminance(color: Int): Double = .2126 * linear[Color.red(color)] +
        .7152 * linear[Color.green(color)] + .0722 * linear[Color.blue(color)]

    fun ratio(foreground: Int, background: Int): Double {
        val base = composite(background, Color.WHITE)
        val painted = composite(foreground, base)
        val first = luminance(painted)
        val second = luminance(base)
        return (maxOf(first, second) + .05) / (minOf(first, second) + .05)
    }

    /** Keep an already readable ink color exactly. Otherwise make the smallest black/
     * white blend needed for readability, retaining its tint where possible. Intentional
     * transparent text is used by pixel diagnostics and must stay transparent.
     */
    fun readable(foreground: Int, background: Int, minimumRatio: Double = MINIMUM_RATIO): Int {
        require(minimumRatio.isFinite() && minimumRatio in 1.0..21.0)
        if (Color.alpha(foreground) == 0 || ratio(foreground, background) >= minimumRatio) return foreground
        val base = composite(background, Color.WHITE)
        val ink = composite(foreground, base)
        val candidates = listOf(Color.BLACK, Color.WHITE).mapNotNull { endpoint ->
            if (ratio(endpoint, base) < minimumRatio) return@mapNotNull null
            var low = 0.0
            var high = 1.0
            repeat(20) {
                val middle = (low + high) / 2.0
                if (ratio(blend(ink, endpoint, middle), base) >= minimumRatio) high = middle else low = middle
            }
            blend(ink, endpoint, high)
        }
        // At least one endpoint reaches 4.5:1 against any opaque sRGB background.
        // For a stricter caller-provided target that is impossible, use the best endpoint.
        return candidates.minByOrNull { distanceSquared(ink, it) }
            ?: listOf(Color.BLACK, Color.WHITE).maxBy { ratio(it, base) }
    }

    private fun blend(start: Int, end: Int, amount: Double): Int = Color.rgb(
        (Color.red(start) + (Color.red(end) - Color.red(start)) * amount).roundToInt(),
        (Color.green(start) + (Color.green(end) - Color.green(start)) * amount).roundToInt(),
        (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * amount).roundToInt(),
    )

    private fun composite(color: Int, backdrop: Int): Int {
        val alpha = Color.alpha(color)
        if (alpha == 255) return color
        if (alpha == 0) return backdrop
        val fraction = alpha / 255.0
        return blend(backdrop, Color.rgb(Color.red(color), Color.green(color), Color.blue(color)), fraction)
    }

    private fun distanceSquared(first: Int, second: Int): Long {
        val red = Color.red(first) - Color.red(second)
        val green = Color.green(first) - Color.green(second)
        val blue = Color.blue(first) - Color.blue(second)
        return red.toLong() * red + green.toLong() * green + blue.toLong() * blue
    }
}
