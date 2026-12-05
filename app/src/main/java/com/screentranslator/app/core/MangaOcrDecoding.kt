package com.screentranslator.app.core

import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln

/** Model-independent math; does not load the native runtime. */
internal object MangaOcrDecoding {
    data class Choice(val tokenId: Int, val logProbability: Double) {
        val probability: Double get() = exp(logProbability)
    }

    fun choose(logits: FloatBuffer, offset: Int, size: Int): Choice? {
        if (size <= 0 || offset < 0 || offset > logits.limit() - size) return null
        var best = 0
        var maximum = Double.NEGATIVE_INFINITY
        for (i in 0 until size) {
            val value = logits.get(offset + i).toDouble()
            if (!value.isFinite()) return null
            if (value > maximum) { maximum = value; best = i }
        }
        var sum = 0.0
        for (i in 0 until size) sum += exp(logits.get(offset + i).toDouble() - maximum)
        return Choice(best, -ln(sum))
    }

    fun isTextToken(id: Int, vocabulary: List<String>): Boolean {
        if (id !in vocabulary.indices || id == 0 || id == 2 || id == 3 || id == 4) return false
        return !vocabulary[id].startsWith("<unused")
    }

    /** Preserve model punctuation and unknown markers. No language repair or substitutions. */
    fun text(ids: List<Int>, vocabulary: List<String>): String = buildString {
        ids.forEach { if (isTextToken(it, vocabulary)) append(vocabulary[it].removePrefix("##")) }
    }.trim()

    // Pillow's RGB -> L uses BT.601 coefficients rounded at 16-bit precision.
    fun gray(argb: Int): Int = (((argb ushr 16 and 255) * 19595 +
        (argb ushr 8 and 255) * 38470 + (argb and 255) * 7471 + 32768) shr 16)

    /** Pillow-style separable bilinear sampling, including widened filter when downsampling. */
    fun resizeGray(source: IntArray, width: Int, height: Int, size: Int = 224,
                   checkActive: () -> Unit = {}): IntArray {
        require(width > 0 && height > 0 && size > 0 && source.size.toLong() == width.toLong() * height)
        val horizontal = if (width == size) source else {
            val weights = weights(width, size)
            IntArray(size * height).also { result ->
                for (y in 0 until height) {
                    checkActive()
                    for (x in 0 until size) {
                        val filter = weights[x]
                        var sum = ROUNDING
                        for (i in filter.coefficients.indices)
                            sum += source[y * width + filter.start + i] * filter.coefficients[i]
                        result[y * size + x] = (sum shr PRECISION).coerceIn(0, 255)
                    }
                }
            }
        }
        if (height == size) return horizontal
        val weights = weights(height, size)
        return IntArray(size * size).also { result ->
            for (y in 0 until size) {
                checkActive()
                val filter = weights[y]
                for (x in 0 until size) {
                    var sum = ROUNDING
                    for (i in filter.coefficients.indices)
                        sum += horizontal[(filter.start + i) * size + x] * filter.coefficients[i]
                    result[y * size + x] = (sum shr PRECISION).coerceIn(0, 255)
                }
            }
        }
    }

    private data class Filter(val start: Int, val coefficients: IntArray)
    private const val PRECISION = 22
    private const val ROUNDING = 1 shl (PRECISION - 1)
    private fun weights(input: Int, output: Int): Array<Filter> {
        val scale = input.toDouble() / output
        val support = maxOf(1.0, scale)
        return Array(output) { index ->
            val center = (index + .5) * scale
            val start = (center - support + .5).toInt().coerceAtLeast(0)
            val end = (center + support + .5).toInt().coerceAtMost(input)
            val values = DoubleArray(end - start) { i -> maxOf(0.0, 1.0 - abs((i + start - center + .5) / support)) }
            val total = values.sum()
            Filter(start, IntArray(values.size) { i -> (values[i] / total * (1 shl PRECISION) + .5).toInt() })
        }
    }
}
