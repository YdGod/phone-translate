package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.ceil

/** Conservative expansion into a nearly uniform region connected to the source text.
 * A narrow tail/highlight may connect a balloon to the page margin. Only a substantial
 * interior that separates from that margin under erosion is accepted in that case.
 */
internal object BubbleInterior {
    fun find(bitmap: Bitmap, body: Rect, background: Int, glyph: Float,
        erased: List<EraseSpan>, otherTextBounds: List<Rect>): Rect? {
        val search = Rect(body).apply {
            inset(-ceil(maxOf(glyph * 6f, body.width() * .8f)).toInt(),
                -ceil(maxOf(glyph * 5f, body.height() * .6f)).toInt())
            intersect(0, 0, bitmap.width, bitmap.height)
        }
        val width = search.width(); val height = search.height()
        if (width.toLong() * height > 750_000 || width <= 0 || height <= 0) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, search.left, search.top, width, height)
        erased.forEach { span ->
            if (span.y in search.top until search.bottom) {
                for (x in maxOf(search.left, span.startX) until minOf(search.right, span.endX))
                    pixels[(span.y - search.top) * width + x - search.left] = span.color
            }
        }
        val flat = BooleanArray(pixels.size) { distance(pixels[it], background) <= 18 }
        var connected = component(flat, width, search, body) ?: return null
        val clearance = ceil(glyph * .12f).toInt().coerceIn(2, 5)
        if (touchesEdge(connected, width, height)) {
            // Do not flood the opened region back into the original mask: that would
            // immediately reattach the thin lightning/tail/page gutter we just cut.
            // A bounded dilation restores the balloon edge while preserving the split.
            val radii = listOf(clearance, ceil(glyph * .4f).toInt(), ceil(glyph * .8f).toInt())
                .map { it.coerceIn(clearance, 28) }.distinct()
            connected = radii.firstNotNullOfOrNull { radius ->
                val core = component(neighborhood(flat, width, height, radius, erode = true), width, search, body)
                    ?: return@firstNotNullOfOrNull null
                if (touchesEdge(core, width, height)) return@firstNotNullOfOrNull null
                val opened = neighborhood(core, width, height, radius, erode = false)
                for (at in opened.indices) opened[at] = opened[at] && flat[at]
                // Dilation can jump across a thin outline into an unrelated white
                // island. Keep only the body-connected part of this bounded opening.
                component(opened, width, search, body)?.takeUnless { touchesEdge(it, width, height) }
            } ?: return null
        }
        val region = Rect()
        var regionPixels = 0
        var bodyPixels = 0
        for (at in connected.indices) if (connected[at]) {
            val x = search.left + at % width; val y = search.top + at / width
            region.union(x, y, x + 1, y + 1)
            regionPixels++
            if (body.contains(x, y)) bodyPixels++
        }
        val bodyArea = body.width().toLong() * body.height()
        // Reject small holes inside letters and locally enclosed illustration details.
        // Evidence must extend outside the original ink envelope by a meaningful amount.
        if (regionPixels < maxOf(bodyArea * 1.2, glyph * glyph * 8.0) ||
            bodyPixels < bodyArea * .55 || region.width() < body.width() || region.height() < body.height()) return null
        // Erode against all boundary/ink pixels, not just the bounding rectangle.
        // An integral count keeps this linear even on a large bubble.
        val allowed = neighborhood(connected, width, height, clearance, erode = true)
        for (other in otherTextBounds) {
            if (other == body) continue
            val reserved = Rect(other).apply { inset(-clearance, -clearance) }
            if (!reserved.intersect(search)) continue
            for (y in reserved.top until reserved.bottom) for (x in reserved.left until reserved.right)
                allowed[(y - search.top) * width + x - search.left] = false
        }
        val localRegion = Rect(region).apply { intersect(search) }
        return largestRectangle(allowed, width, search, localRegion, body)
    }

    private fun component(mask: BooleanArray, width: Int, search: Rect, body: Rect): BooleanArray? {
        var seed = -1
        var closest = Long.MAX_VALUE
        for (y in body.top until body.bottom) for (x in body.left until body.right) {
            val at = (y - search.top) * width + x - search.left
            if (!mask[at]) continue
            val dx = x - body.centerX(); val dy = y - body.centerY()
            val distance = dx.toLong() * dx + dy.toLong() * dy
            if (distance < closest) { closest = distance; seed = at }
        }
        if (seed < 0) return null
        val connected = BooleanArray(mask.size)
        val queue = IntArray(mask.size)
        var head = 0; var tail = 1
        queue[0] = seed; connected[seed] = true
        while (head < tail) {
            val at = queue[head++]
            val x = at % width; val y = at / width
            for (direction in 0..3) {
                val nx = x + when (direction) { 0 -> -1; 1 -> 1; else -> 0 }
                val ny = y + when (direction) { 2 -> -1; 3 -> 1; else -> 0 }
                if (nx !in 0 until width || ny !in 0 until search.height()) continue
                val next = ny * width + nx
                if (mask[next] && !connected[next]) { connected[next] = true; queue[tail++] = next }
            }
        }
        return connected
    }

    private fun touchesEdge(mask: BooleanArray, width: Int, height: Int): Boolean =
        (0 until width).any { mask[it] || mask[(height - 1) * width + it] } ||
            (0 until height).any { mask[it * width] || mask[it * width + width - 1] }

    private fun neighborhood(mask: BooleanArray, width: Int, height: Int, radius: Int, erode: Boolean): BooleanArray {
        val stride = width + 1
        val prefix = IntArray(stride * (height + 1))
        for (y in 0 until height) {
            var row = 0
            for (x in 0 until width) {
                if (mask[y * width + x] != erode) row++
                prefix[(y + 1) * stride + x + 1] = prefix[y * stride + x + 1] + row
            }
        }
        return BooleanArray(mask.size) { at ->
            val x = at % width; val y = at / width
            val left = maxOf(0, x - radius); val right = minOf(width, x + radius + 1)
            val top = maxOf(0, y - radius); val bottom = minOf(height, y + radius + 1)
            val count = prefix[bottom * stride + right] - prefix[top * stride + right] -
                prefix[bottom * stride + left] + prefix[top * stride + left]
            // Clipping rather than padding with a barrier deliberately keeps a truly
            // open flat canvas connected to the search boundary after erosion.
            if (erode) count == 0 else count > 0
        }
    }

    private fun largestRectangle(allowed: BooleanArray, stride: Int, origin: Rect, area: Rect, anchor: Rect): Rect? {
        val heights = IntArray(area.width())
        val stack = IntArray(area.width() + 1)
        var bestArea = 0L
        var best: Rect? = null
        for (y in area.top until area.bottom) {
            for (x in heights.indices) {
                val at = (y - origin.top) * stride + area.left + x - origin.left
                heights[x] = if (allowed[at]) heights[x] + 1 else 0
            }
            var size = 0
            for (x in 0..heights.size) {
                val current = if (x == heights.size) 0 else heights[x]
                while (size > 0 && heights[stack[size - 1]] > current) {
                    val h = heights[stack[--size]]
                    val left = if (size == 0) 0 else stack[size - 1] + 1
                    val value = (x - left).toLong() * h
                    if (value <= bestArea) continue
                    val candidate = Rect(area.left + left, y + 1 - h, area.left + x, y + 1)
                    val overlap = Rect(candidate)
                    if (!overlap.intersect(anchor) || overlap.width().toLong() * overlap.height() < anchor.width().toLong() * anchor.height() * .25) continue
                    best = candidate; bestArea = value
                }
                stack[size++] = x
            }
        }
        return best
    }

    private fun distance(first: Int, second: Int) = maxOf(abs(Color.red(first) - Color.red(second)),
        abs(Color.green(first) - Color.green(second)), abs(Color.blue(first) - Color.blue(second)))
}
