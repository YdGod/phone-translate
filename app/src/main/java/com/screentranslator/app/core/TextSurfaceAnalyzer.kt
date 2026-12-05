package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.ceil

/** Separates source-ink cleanup from the safe rectangle used to lay out a translation.
 * All decisions use local pixels, OCR geometry and relative glyph size, never page coordinates.
 */
object TextSurfaceAnalyzer {
    fun analyze(bitmap: Bitmap, block: ScreenText, otherTextBounds: List<Rect> = emptyList()): TextSurface? {
        if (abs(block.geometry.rotationDegrees) >= .5f) return null
        val body = Rect(block.bounds)
        if (!body.intersect(0, 0, bitmap.width, bitmap.height) || body.width() < 3 || body.height() < 3) return null
        val glyph = block.lineHeight.takeIf { it.isFinite() && it > 2f }
            ?.coerceAtMost(body.height().toFloat()) ?: minOf(body.width(), body.height()).toFloat()
        if (colorDistance(block.background, block.foreground) < 65) return null
        val roi = Rect(body).apply {
            inset(-ceil(glyph * .8f).toInt(), -ceil(glyph * .6f).toInt())
            intersect(0, 0, bitmap.width, bitmap.height)
        }
        val width = roi.width()
        val height = roi.height()
        if (width.toLong() * height > 750_000) return null
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, roi.left, roi.top, width, height)
        val occupied = BooleanArray(pixels.size)
        val neighbours = otherTextBounds.filterNot { it == body }.map(::Rect)
        for (other in neighbours) {
            val reserved = Rect(other).apply { inset(-1, -1) }
            if (!reserved.intersect(roi)) continue
            for (y in reserved.top until reserved.bottom) for (x in reserved.left until reserved.right)
                occupied[(y - roi.top) * width + x - roi.left] = true
        }
        // Build connectivity from strong ink. Weak antialiasing must not join a small
        // ruby character to a nearby frame edge and turn both into one long contour.
        val ink = BooleanArray(pixels.size) { colorDistance(pixels[it], block.background) > 72 }
        // A failed background estimate is an explicit unsafe surface, not a lack
        // of analysis: null lets legacy renderers paint an opaque rectangle.
        if (ink.count { !it } < pixels.size * .5)
            return TextSurface(Rect(), emptyList(), cleanupMode = "complex-background")
        val structural = BooleanArray(pixels.size)
        // Resampling can connect ruby to a frame through a single dark pixel. Extract
        // long straight line cores first, then label their neighboring glyphs separately.
        for (x in 0 until width) {
            var start = -1
            for (y in 0..height) {
                if (y < height && ink[y * width + x]) { if (start < 0) start = y }
                else if (start >= 0) {
                    if (y - start >= glyph * 2.5f) for (at in start until y) structural[at * width + x] = true
                    start = -1
                }
            }
        }
        for (y in 0 until height) {
            var start = -1
            for (x in 0..width) {
                if (x < width && ink[y * width + x]) { if (start < 0) start = x }
                else if (start >= 0) {
                    if (x - start >= glyph * 3f) for (at in start until x) structural[y * width + at] = true
                    start = -1
                }
            }
        }

        val labels = IntArray(pixels.size)
        val queue = IntArray(pixels.size)
        val components = mutableListOf<Component>()
        for (start in pixels.indices) {
            if (!ink[start] || labels[start] != 0) continue
            val id = components.size + 1
            var head = 0
            var tail = 1
            queue[0] = start
            labels[start] = id
            var left = start % width
            var right = left
            var top = start / width
            var bottom = top
            while (head < tail) {
                val pixel = queue[head++]
                val x = pixel % width
                val y = pixel / width
                left = minOf(left, x); right = maxOf(right, x)
                top = minOf(top, y); bottom = maxOf(bottom, y)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val next = ny * width + nx
                    if (ink[next] && labels[next] == 0 && structural[next] == structural[start]) {
                        labels[next] = id; queue[tail++] = next
                    }
                }
            }
            components += Component(id, Rect(roi.left + left, roi.top + top, roi.left + right + 1, roi.top + bottom + 1),
                queue.copyOf(tail), left == 0 || top == 0 || right == width - 1 || bottom == height - 1, structural[start])
        }

        val candidates = BooleanArray(components.size + 1)
        var mainInk = 0
        var dangerousContour = false
        var verifiedContourOverlap = false
        for (component in components) {
            val box = component.bounds
            if (component.pixels.all { occupied[it] }) continue
            val longThin = maxOf(box.width(), box.height()) > glyph * 2 && minOf(box.width(), box.height()) < glyph * .2
            val verifiedColumn = block.verifiedMangaText && block.writingDirection == WritingDirection.VERTICAL &&
                isVerifiedColumn(component, body, glyph, block.lineCount, width, roi, occupied)
            // Large/edge-connected components are usually balloon outlines or artwork.
            if (component.structural || component.touchesEdge || (box.height() > glyph * 1.8 && !verifiedColumn) || longThin) {
                if (Rect.intersects(box, body)) dangerousContour = true
                if (block.verifiedMangaText && component.pixels.any { body.contains(roi.left + it % width, roi.top + it / width) })
                    verifiedContourOverlap = true
                continue
            }
            val main = body.contains(box.centerX(), box.centerY()) && box.width() <= maxOf(glyph * 2, body.width().toFloat())
            val small = box.width() <= glyph * .7 && box.height() <= glyph * .7
            // Ruby sits beside a vertical line or above a horizontal line. A blanket
            // expansion in all directions would also erase neighboring illustration strokes.
            val rightRuby = box.left >= body.right - glyph * .1 && box.left - body.right <= glyph * .55 &&
                box.centerY() in body.top until body.bottom
            val topRuby = box.bottom <= body.top + glyph * .1 && body.top - box.bottom <= glyph * .55 &&
                box.centerX() in body.left until body.right
            if (main || (small && (rightRuby || topRuby))) {
                candidates[component.id] = true
                if (main) mainInk += component.pixels.size
            }
        }
        // Flag surfaces where the overlay must use a local backing.
        fun unsafe(): TextSurface? = if (dangerousContour) TextSurface(Rect(), emptyList(), cleanupMode = "unsafe-contour") else null
        // A verified sentence may include several connected columns. If one of them
        // still joins an unclassified contour, do not erase only the easy columns and
        // leave the rest visible. Let the overlay cover the source as a unit.
        if (verifiedContourOverlap) return unsafe()
        if (mainInk < maxOf(3f, glyph * glyph * .06f)) return unsafe()

        // Non-text ink is a barrier. Accepted letters are replaceable holes in the
        // same background region; otherwise each glyph would obstruct layout analysis.
        var seed = -1
        var seedDistance = Long.MAX_VALUE
        for (y in body.top until body.bottom) for (x in body.left until body.right) {
            val index = (y - roi.top) * width + x - roi.left
            if (ink[index] || occupied[index]) continue
            val dx = x - body.centerX()
            val dy = y - body.centerY()
            val distance = dx.toLong() * dx + dy.toLong() * dy
            if (distance < seedDistance) { seedDistance = distance; seed = index }
        }
        if (seed < 0) return unsafe()
        val reachable = BooleanArray(pixels.size)
        var head = 0
        var tail = 1
        queue[0] = seed
        reachable[seed] = true
        while (head < tail) {
            val index = queue[head++]
            val x = index % width
            val y = index / width
            for (direction in 0..3) {
                val nx = x + when (direction) { 0 -> -1; 1 -> 1; else -> 0 }
                val ny = y + when (direction) { 2 -> -1; 3 -> 1; else -> 0 }
                if (nx !in 0 until width || ny !in 0 until height) continue
                val next = ny * width + nx
                if (!reachable[next] && !occupied[next] && (!ink[next] || candidates[labels[next]])) {
                    reachable[next] = true; queue[tail++] = next
                }
            }
        }
        val selected = components.filter { candidates[it.id] && it.pixels.any { index -> reachable[index] } }
        if (selected.isEmpty()) return unsafe()
        val selectedIds = BooleanArray(components.size + 1)
        selected.forEach { selectedIds[it.id] = true }
        val clearance = ceil(glyph * .07f).toInt().coerceIn(1, 3)
        val protected = BooleanArray(pixels.size)
        val protectedCore = BooleanArray(pixels.size)
        for (index in pixels.indices) if (ink[index] && !selectedIds[labels[index]]) {
            protectedCore[index] = true
            around(index, width, height, clearance) { protected[it] = true }
        }

        val fill = IntArray(pixels.size)
        val erase = BooleanArray(pixels.size)
        val dilation = ceil(glyph * .045f).toInt().coerceIn(1, 3)
        for (component in selected) {
            val background = surroundingColor(component, pixels, ink, width, height, block.background)
            component.pixels.forEach { index ->
                around(index, width, height, dilation) { next ->
                    if (!protectedCore[next] && !occupied[next] && reachable[next]) {
                        // Layout needs a generous contour clearance; erasure does not.
                        // Otherwise that clearance itself preserves nearby ruby glyphs.
                        val replacement = if (protected[next] && !ink[next])
                            edgeBackground(next, pixels, labels, selectedIds, components, width, height, glyph, background)
                            else background
                        if (replacement != null) { erase[next] = true; fill[next] = replacement }
                    }
                }
            }
        }
        // Grow only low-contrast pixels actually connected to selected ink. This
        // removes faint antialiasing/compression shadows beyond the old fixed dilation,
        // without whitening an entire bounding rectangle or crossing another text block.
        val weakDistance = IntArray(pixels.size) { -1 }
        val weakBackground = IntArray(pixels.size)
        head = 0; tail = 0
        for (component in selected) for (index in component.pixels) {
            if (occupied[index] || !erase[index]) continue
            weakDistance[index] = 0; weakBackground[index] = fill[index]; queue[tail++] = index
        }
        val maximumHalo = ceil(glyph * .16f).toInt().coerceIn(2, 6)
        while (head < tail) {
            val index = queue[head++]
            if (weakDistance[index] >= maximumHalo) continue
            val x = index % width; val y = index / width
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx; val ny = y + dy
                if (nx !in 0 until width || ny !in 0 until height) continue
                val next = ny * width + nx
                if (weakDistance[next] >= 0 || occupied[next] || !reachable[next] || protectedCore[next]) continue
                val background = weakBackground[index]
                if (colorDistance(pixels[next], background) < 6) continue
                val replacement = if (protected[next] && !ink[next])
                    edgeBackground(next, pixels, labels, selectedIds, components, width, height, glyph, background)
                    else background
                if (replacement == null) continue
                weakDistance[next] = weakDistance[index] + 1
                weakBackground[next] = background
                erase[next] = true; fill[next] = replacement
                queue[tail++] = next
            }
        }
        // JPEG ringing can be disconnected from a glyph by one or two background
        // pixels. Only after cleanup demonstrates a nearly uniform body do we bridge
        // those gaps, within a small distance of accepted strong text. Never extend
        // this extra cleanup into a protected contour, another block or texture.
        var consistentBodyPixels = 0
        for (y in body.top until body.bottom) for (x in body.left until body.right) {
            val at = (y - roi.top) * width + x - roi.left
            if (colorDistance(if (erase[at]) fill[at] else pixels[at], block.background) <= 18) consistentBodyPixels++
        }
        if (consistentBodyPixels >= body.width().toLong() * body.height() * .95) {
            val maximumDistance = ceil(glyph * .24f).toInt().coerceIn(2, 6)
            // Each pixel has three states: zero, one or two consecutive flat pixels
            // since the last weak ink. Keeping them separate preserves a valid short
            // route when another route reached the same pixel through a longer gap.
            val visited = ByteArray(pixels.size)
            val gapQueue = IntArray(pixels.size * 3)
            var gapHead = 0; var gapTail = 0
            for (component in selected) for (at in component.pixels) {
                if (occupied[at] || protected[at] || !erase[at]) continue
                visited[at] = 1
                gapQueue[gapTail++] = at * 3
            }
            for (step in 1..maximumDistance) {
                val layerEnd = gapTail
                while (gapHead < layerEnd) {
                    val state = gapQueue[gapHead++]
                    val at = state / 3; val gap = state % 3
                    val x = at % width; val y = at / width
                    for (dy in -1..1) for (dx in -1..1) {
                        val nx = x + dx; val ny = y + dy
                        if (nx !in 0 until width || ny !in 0 until height) continue
                        val next = ny * width + nx
                        if (occupied[next] || protected[next] || !reachable[next]) continue
                        val difference = colorDistance(pixels[next], block.background)
                        if (difference > 50 && !erase[next]) continue
                        val nextGap = if (difference < 6) gap + 1 else 0
                        if (nextGap > 2) continue
                        val flag = 1 shl nextGap
                        if ((visited[next].toInt() and flag) != 0) continue
                        visited[next] = (visited[next].toInt() or flag).toByte()
                        gapQueue[gapTail++] = next * 3 + nextGap
                        if (!erase[next] && difference in 6..50) {
                            erase[next] = true
                            fill[next] = block.background
                        }
                    }
                }
                if (gapHead == gapTail) break
            }
        }
        val spans = mutableListOf<EraseSpan>()
        for (y in 0 until height) {
            var x = 0
            while (x < width) {
                val index = y * width + x
                if (!erase[index]) { x++; continue }
                val start = x
                val color = fill[index]
                while (x < width && erase[y * width + x] && fill[y * width + x] == color) x++
                spans += EraseSpan(roi.top + y, roi.left + start, roi.left + x, color)
            }
        }
        val allowed = BooleanArray(pixels.size) { reachable[it] && !occupied[it] && !protected[it] && (!ink[it] || selectedIds[labels[it]]) }
        val layoutSearch = Rect(body).apply {
            // Small associated ruby is part of the cleaned speech area, too. Its old
            // location can provide useful width without expanding into arbitrary artwork.
            selected.forEach { union(it.bounds) }
            inset(clearance, clearance)
        }
        val missedSourceInk = components.any { component ->
            candidates[component.id] && body.contains(component.bounds) &&
                component.pixels.any { !erase[it] && !occupied[it] }
        }
        val layout = layoutSearch.takeUnless { it.isEmpty }?.let { largestRectangle(allowed, width, roi, it) }?.takeIf {
            it.width() >= minOf(glyph * .65f, body.width() * .5f) &&
                it.height() >= minOf(glyph * .65f, body.height() * .5f) &&
                it.width().toLong() * it.height() >= body.width().toLong() * body.height() * .2
        }
        if (block.verifiedMangaText) {
            if (layout == null) return TextSurface(Rect(), spans, cleanupMode = "local-pixel", requiresSourceBacking = missedSourceInk)
            // A verified caption on hair/clothes need not sit in a closed balloon.
            // Its extra layout space is strictly local, flat after precise cleanup,
            // and never changes the erase mask or borrows distant connected black.
            val margin = ceil(glyph * .35f).toInt()
            val captionSearch = Rect(body).apply { inset(-margin, -margin); intersect(roi) }
            val captionAllowed = BooleanArray(pixels.size) { at ->
                reachable[at] && !occupied[at] && !protected[at] &&
                    colorDistance(if (erase[at]) fill[at] else pixels[at], block.background) <= 18
            }
            val caption = largestRectangle(captionAllowed, width, roi, captionSearch, body)
            val expanded = caption != null && caption.width().toLong() * caption.height() > layout.width().toLong() * layout.height() * 1.1
            return TextSurface(if (expanded) caption!! else layout, spans, layoutExpanded = expanded,
                cleanupMode = if (expanded) "verified-local-caption" else "local-pixel", requiresSourceBacking = missedSourceInk)
        }
        val bubble = BubbleInterior.find(bitmap, body, block.background, glyph, spans, neighbours,
            recoverHorizontalInk = block.writingDirection == WritingDirection.HORIZONTAL)
        val expanded = bubble?.layoutBounds
        val useExpanded = expanded != null && (layout == null ||
            expanded.width().toLong() * expanded.height() > layout.width().toLong() * layout.height() * 1.1)
        if (bubble != null) spans.addAll(bubble.recoveredSpans)
        return TextSurface(if (useExpanded) expanded!! else layout ?: Rect(), spans, layoutExpanded = useExpanded,
            cleanupMode = if (useExpanded) "closed-flat-bubble" else "local-pixel", requiresSourceBacking = missedSourceInk)
    }

    private data class Component(val id: Int, val bounds: Rect, val pixels: IntArray, val touchesEdge: Boolean, val structural: Boolean)

    /** Verification permits inspecting a connected text column, not treating its box as ink. */
    private fun isVerifiedColumn(component: Component, body: Rect, glyph: Float, columns: Int, stride: Int,
        roi: Rect, occupied: BooleanArray): Boolean {
        val box = component.bounds
        // Cell detection follows the glyph core and can clip its two/three-pixel
        // printed outline. Admit only that small complete-component fringe; the
        // edge/structure/occupancy and row-shape checks remain mandatory.
        val padding = ceil(glyph * .2f).toInt().coerceIn(1, 4)
        val maximumWidth = if (columns in 2..4) minOf(body.width().toFloat(), glyph * columns + padding) else glyph * 1.8f
        if (component.structural || component.touchesEdge || !body.contains(box.centerX(), box.centerY()) ||
            box.width() < glyph * .25f || box.width() > maximumWidth || component.pixels.any { occupied[it] }) return false
        if (!Rect(body).apply { inset(-padding, -padding) }.contains(box)) return false
        val density = component.pixels.size.toFloat() / (box.width().toLong() * box.height())
        if (density !in .12f..0.75f) return false
        val rows = IntArray(box.height())
        component.pixels.forEach { rows[roi.top + it / stride - box.top]++ }
        // A line or solid illustration slab is not a sequence of glyphs. Require
        // repeated substantial changes in occupied row width, with clear variation.
        if ((rows.maxOrNull() ?: 0) - (rows.minOrNull() ?: 0) < maxOf(3f, glyph * .2f)) return false
        val changes = (1 until rows.size).count { abs(rows[it] - rows[it - 1]) >= maxOf(2f, glyph * .1f) }
        return changes >= maxOf(4, ceil(box.height() / glyph).toInt() * 2)
    }

    private inline fun around(index: Int, width: Int, height: Int, radius: Int, action: (Int) -> Unit) {
        val x = index % width
        val y = index / width
        for (ny in maxOf(0, y - radius)..minOf(height - 1, y + radius))
            for (nx in maxOf(0, x - radius)..minOf(width - 1, x + radius)) action(ny * width + nx)
    }

    private fun surroundingColor(component: Component, pixels: IntArray, ink: BooleanArray,
        width: Int, height: Int, fallback: Int): Int {
        val red = IntArray(256); val green = IntArray(256); val blue = IntArray(256)
        var count = 0
        component.pixels.forEach { index ->
            around(index, width, height, 2) { next ->
                if (!ink[next] && colorDistance(pixels[next], fallback) <= 25) {
                    red[Color.red(pixels[next])]++; green[Color.green(pixels[next])]++; blue[Color.blue(pixels[next])]++; count++
                }
            }
        }
        fun median(histogram: IntArray): Int {
            var total = 0
            for (value in histogram.indices) { total += histogram[value]; if (total > count / 2) return value }
            return 0
        }
        return if (count == 0) fallback else Color.rgb(median(red), median(green), median(blue))
    }

    /** Near a contour, sample along it rather than whitening its antialiased edge. */
    private fun edgeBackground(index: Int, pixels: IntArray, labels: IntArray, selected: BooleanArray,
        components: List<Component>, width: Int, height: Int, glyph: Float, fallback: Int): Int? {
        var barrier = 0
        around(index, width, height, 3) { at ->
            val label = labels[at]
            if (label != 0 && !selected[label]) barrier = label
        }
        if (barrier == 0) return fallback
        // A curved outline changes its antialiased fringe along its length. Sampling
        // along a bounding-box axis would whiten that fringe. Keep it byte-for-byte;
        // only the explicitly detected straight-line cores admit this reconstruction.
        if (!components[barrier - 1].structural) return null
        val box = components[barrier - 1].bounds
        val vertical = box.height() >= box.width()
        val x = index % width; val y = index / width
        val samples = mutableListOf<Int>()
        for (distance in ceil(glyph * .55f).toInt()..ceil(glyph * 1.1f).toInt()) for (sign in listOf(-1, 1)) {
            val nx = x + if (vertical) 0 else distance * sign
            val ny = y + if (vertical) distance * sign else 0
            if (nx in 0 until width && ny in 0 until height) {
                val at = ny * width + nx
                if (!selected[labels[at]]) samples += pixels[at]
            }
        }
        if (samples.size < 3) return null
        val color = Color.rgb(samples.map(Color::red).sorted()[samples.size / 2],
            samples.map(Color::green).sorted()[samples.size / 2], samples.map(Color::blue).sorted()[samples.size / 2])
        // A matching value already belongs to the line/background, so leave it exact.
        return color.takeIf { colorDistance(it, pixels[index]) > 18 }
    }

    private fun largestRectangle(allowed: BooleanArray, stride: Int, roi: Rect, search: Rect, anchor: Rect? = null): Rect? {
        val heights = IntArray(search.width())
        val stack = IntArray(search.width() + 1)
        var bestArea = 0L
        var best: Rect? = null
        for (y in search.top until search.bottom) {
            for (x in heights.indices) {
                val index = (y - roi.top) * stride + search.left + x - roi.left
                heights[x] = if (allowed[index]) heights[x] + 1 else 0
            }
            var size = 0
            for (x in 0..heights.size) {
                val current = if (x == heights.size) 0 else heights[x]
                while (size > 0 && heights[stack[size - 1]] > current) {
                    val h = heights[stack[--size]]
                    val left = if (size == 0) 0 else stack[size - 1] + 1
                    val area = (x - left).toLong() * h
                    if (area > bestArea) {
                        val candidate = Rect(search.left + left, y + 1 - h, search.left + x, y + 1)
                        if (anchor != null) {
                            val overlap = Rect(candidate)
                            if (!overlap.intersect(anchor) || overlap.width().toLong() * overlap.height() < anchor.width().toLong() * anchor.height() * .5)
                                continue
                        }
                        bestArea = area
                        best = candidate
                    }
                }
                stack[size++] = x
            }
        }
        return best
    }

    private fun colorDistance(a: Int, b: Int): Int = maxOf(abs(Color.red(a) - Color.red(b)),
        abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))
}
