package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * Pixel-only proposals for bright, often outlined, lettering on dark illustration regions.
 * A proposal is NOT an OCR result or proof of text. The caller must recognize/validate it.
 * In particular, no coordinates, text contents, or presumed source language are encoded here.
 */
internal object OutlinedTextRegions {
    data class Region(val bounds: Rect, val textBounds: Rect, val glyphHeight: Float,
                      val evidence: Int, val score: Float)

    private data class Component(val box: Rect, val pixels: Int, val dark: Float)
    private data class Seed(val box: Rect, val glyph: Float, val evidence: Int)
    private data class Group(val box: Rect, val glyph: Float, val evidence: Int, val score: Float)
    private const val MAX_ANALYSIS_EDGE = 1280
    private const val MAX_PROPOSALS = 2

    fun propose(bitmap: Bitmap,
                requestedArea: Rect? = null,
                knownBounds: List<Rect> = emptyList(), maxRegions: Int = MAX_PROPOSALS): List<Region> {
        if (maxRegions <= 0 || bitmap.isRecycled) return emptyList()
        val area = requestedArea?.let(::Rect) ?: Rect(0, 0, bitmap.width, bitmap.height)
        if (!area.intersect(0, 0, bitmap.width, bitmap.height) || area.width() < 12 || area.height() < 18) return emptyList()
        val scale = minOf(1f, MAX_ANALYSIS_EDGE.toFloat() / maxOf(area.width(), area.height()))
        val w = (area.width() * scale).roundToInt().coerceAtLeast(1)
        val h = (area.height() * scale).roundToInt().coerceAtLeast(1)
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(w * h)
        try {
            Canvas(image).drawBitmap(bitmap, area, Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
            image.getPixels(pixels, 0, w, 0, 0, w, h)
        } finally { image.recycle() }
        val light = BooleanArray(pixels.size)
        val dark = BooleanArray(pixels.size)
        for (i in pixels.indices) {
            val c = pixels[i]
            val luma = (Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8
            val opaque = Color.alpha(c) >= 192
            light[i] = opaque && luma >= 185
            dark[i] = opaque && luma < 110
        }
        val grid = Grid(w, h, light, dark)
        val components = grid.components()
        val seeds = mutableListOf<Seed>()
        val maxGlyph = minOf(w, h).coerceAtLeast(40) * .18f

        // Outlines frequently touch across successive characters. A long component with
        // several horizontal stroke bursts can be an entire column, not one giant glyph.
        for (component in components) {
            val box = component.box
            if (box.width() < 5 || box.width() > maxGlyph || box.height() < box.width() * 2.2f ||
                box.height() > box.width() * 16f || component.dark < .55f) continue
            val bursts = grid.rowBursts(box)
            if (bursts >= 3 && grid.rowVariation(box) >= 1.5f) {
                seeds += Seed(Rect(box), box.width().toFloat(), maxOf(3, minOf(bursts, (box.height() / box.width()).coerceAtLeast(3))))
            }
        }

        // Disconnected glyphs and radicals: link similarly sized marks in a vertical
        // rhythm. Isolated icons, punctuation dots and long straight panel borders fail.
        val glyphs = components.filter { c ->
            val b = c.box
            b.width() >= 4 && b.height() >= 5 && b.width() <= maxGlyph && b.height() <= maxGlyph * 1.5f &&
                b.width() >= b.height() * .28f && b.width() <= b.height() * 2.5f && c.dark >= .5f
        }.sortedByDescending { it.pixels }.take(1200)
        val consumed = BooleanArray(glyphs.size)
        for (start in glyphs.indices) {
            if (consumed[start]) continue
            val members = mutableListOf(start)
            consumed[start] = true
            var head = 0
            while (head < members.size) {
                val a = glyphs[members[head++]].box
                for (j in glyphs.indices) {
                    if (consumed[j]) continue
                    val b = glyphs[j].box
                    val size = maxOf(a.height(), b.height()).toFloat()
                    val centerDistance = abs(a.exactCenterY() - b.exactCenterY())
                    if (minOf(a.height(), b.height()) < size * .38f ||
                        abs(a.exactCenterX() - b.exactCenterX()) > maxOf(a.width(), b.width()) * .52f ||
                        centerDistance < minOf(a.height(), b.height()) * .7f || centerDistance > size * 3f) continue
                    consumed[j] = true
                    members += j
                }
            }
            if (members.size < 3) continue
            val box = Rect(glyphs[members.first()].box)
            members.drop(1).forEach { box.union(glyphs[it].box) }
            val heights = members.map { glyphs[it].box.height() }.sorted()
            val glyph = heights[heights.size / 2].toFloat()
            if (box.height() < glyph * 2.6f || box.height() < box.width() * 1.65f) continue
            val occupied = members.sumOf { glyphs[it].pixels }
            if (occupied.toFloat() / (box.width() * box.height()) < .075f || grid.darkFraction(box) < .45f) continue
            seeds += Seed(box, glyph, members.size)
        }

        val groups = seeds.mapNotNull { seed ->
            val box = grid.extendColumns(seed)
            // A caller may request a tight crop around a complete column. Occupying a
            // large fraction of that crop is not evidence against text; the seed's
            // glyph geometry and repeated stroke bursts already establish structure.
            if (box.width() > maxOf(seed.glyph * 6f, w * .45f)) return@mapNotNull null
            val darkFraction = grid.darkFraction(box)
            val fill = grid.lightFraction(box)
            if (darkFraction < .45f || fill !in .075f..0.65f) return@mapNotNull null
            val sourceBox = toSource(box, area, w, h)
            val knownCoverage = coveredFraction(sourceBox, knownBounds)
            if (knownCoverage >= .85f) return@mapNotNull null
            val score = (seed.evidence.coerceAtMost(12) + 2f * (box.width() / seed.glyph).coerceAtMost(4f)) *
                darkFraction * (1f - knownCoverage) * (1f - knownCoverage)
            Group(box, seed.glyph, seed.evidence, score)
        }.sortedWith(compareByDescending<Group> { it.score }.thenBy { it.box.top }.thenBy { it.box.left })

        val chosen = mutableListOf<Region>()
        for (group in groups) {
            val textBounds = toSource(group.box, area, w, h)
            if (chosen.any { overlapFraction(it.textBounds, textBounds) > .45f }) continue
            val glyphHeight = group.glyph * area.height() / h
            val padded = Rect(textBounds).apply {
                inset(-ceil(glyphHeight * .65f).toInt(), -ceil(glyphHeight * .6f).toInt())
                intersect(area)
            }
            chosen += Region(padded, textBounds, glyphHeight, group.evidence, group.score)
            if (chosen.size >= minOf(maxRegions, MAX_PROPOSALS)) break
        }
        return chosen
    }

    private fun toSource(box: Rect, area: Rect, w: Int, h: Int) = Rect(
        area.left + floor(box.left.toDouble() * area.width() / w).toInt(),
        area.top + floor(box.top.toDouble() * area.height() / h).toInt(),
        area.left + ceil(box.right.toDouble() * area.width() / w).toInt(),
        area.top + ceil(box.bottom.toDouble() * area.height() / h).toInt())

    private fun coveredFraction(box: Rect, known: List<Rect>): Float {
        val area = box.width().toLong() * box.height()
        if (area <= 0L) return 0f
        // Different script models often detect the same fragment. Count the union,
        // not the sum, or duplicate half-paragraphs would hide the unrecognized half.
        val overlaps = known.mapNotNull { bounds ->
            Rect(box).takeIf { it.intersect(bounds) }
        }.distinct()
        if (overlaps.isEmpty()) return 0f
        if (overlaps.any { it == box }) return 1f
        data class Edge(val x: Int, val top: Int, val bottom: Int, val delta: Int)
        val edges = overlaps.flatMap { listOf(
            Edge(it.left, it.top, it.bottom, 1), Edge(it.right, it.top, it.bottom, -1)
        ) }.sortedBy { it.x }
        // Exact coordinate sweep: memory depends on intersecting OCR rectangles,
        // never on full-resolution screen pixels or the size of a proposed crop.
        val verticalDeltas = java.util.TreeMap<Int, Int>()
        fun update(y: Int, delta: Int) {
            val count = (verticalDeltas[y] ?: 0) + delta
            if (count == 0) verticalDeltas.remove(y) else verticalDeltas[y] = count
        }
        var covered = 0L
        var previousX = edges.first().x
        var index = 0
        while (index < edges.size) {
            val x = edges[index].x
            var depth = 0
            var previousY = 0
            var coveredHeight = 0L
            for ((y, delta) in verticalDeltas) {
                if (depth > 0) coveredHeight += y.toLong() - previousY
                depth += delta
                previousY = y
            }
            covered += (x.toLong() - previousX) * coveredHeight
            while (index < edges.size && edges[index].x == x) {
                val edge = edges[index++]
                update(edge.top, edge.delta)
                update(edge.bottom, -edge.delta)
            }
            previousX = x
        }
        return (covered.toDouble() / area).toFloat().coerceIn(0f, 1f)
    }

    private fun overlapFraction(a: Rect, b: Rect): Float {
        val overlap = Rect(a)
        if (!overlap.intersect(b)) return 0f
        val smaller = minOf(a.width().toFloat() * a.height(), b.width().toFloat() * b.height())
        return if (smaller > 0f) overlap.width().toFloat() * overlap.height() / smaller else 0f
    }

    private class Grid(val width: Int, val height: Int, val light: BooleanArray, val dark: BooleanArray) {
        fun components(): List<Component> {
            val visited = BooleanArray(light.size)
            val queue = IntArray(light.size)
            val result = mutableListOf<Component>()
            val maxWidth = maxOf(12, (width * .3f).toInt())
            for (i in light.indices) {
                if (!light[i] || visited[i]) continue
                var head = 0; var tail = 1
                queue[0] = i; visited[i] = true
                var left = i % width; var right = left; var top = i / width; var bottom = top
                while (head < tail) {
                    val at = queue[head++]; val x = at % width; val y = at / width
                    left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
                    for (dy in -1..1) for (dx in -1..1) {
                        val nx = x + dx; val ny = y + dy
                        if (nx !in 0 until width || ny !in 0 until height) continue
                        val next = ny * width + nx
                        if (!visited[next] && light[next]) { visited[next] = true; queue[tail++] = next }
                    }
                }
                val box = Rect(left, top, right + 1, bottom + 1)
                val fill = tail.toFloat() / (box.width() * box.height())
                if (tail < 6 || box.width() < 3 || box.height() < 3 || box.width() > maxWidth ||
                    fill !in .08f..0.88f) continue
                val surroundings = Rect(box).apply {
                    val pad = maxOf(2, minOf(width(), height()) / 2)
                    inset(-pad, -pad); intersect(0, 0, this@Grid.width, this@Grid.height)
                }
                val background = darkFraction(surroundings)
                if (background >= .45f) result += Component(box, tail, background)
            }
            return result
        }

        fun rowBursts(box: Rect): Int {
            val threshold = maxOf(3, (box.width() * .33f).toInt())
            var count = 0; var inside = false
            for (y in box.top until box.bottom) {
                var value = 0
                for (x in box.left until box.right) if (light[y * width + x]) value++
                val strong = value >= threshold
                if (strong && !inside) count++
                inside = strong
            }
            return count
        }

        fun rowVariation(box: Rect): Float {
            val values = (box.top until box.bottom).map { y ->
                (box.left until box.right).count { x -> light[y * width + x] }
            }.sorted()
            if (values.size < 4) return 0f
            // Raster resampling can move a thin outline's horizontal stroke rows
            // across the 25% percentile boundary. Quartiles then become identical
            // even though the repeated strong/weak row pattern survives. Interdeciles
            // preserve that evidence; isolated top/bottom border caps still fail the
            // separate three-burst requirement rather than being accepted as letters.
            val last = values.lastIndex
            return (values[last * 9 / 10] - values[last / 10]).toFloat()
        }

        fun extendColumns(seed: Seed): Rect {
            val box = Rect(seed.box)
            val maxGap = maxOf(3, (seed.glyph * 1.25f).toInt())
            val search = Rect(maxOf(0, box.left - (seed.glyph * 4f).toInt()), box.top,
                minOf(width, box.right + (seed.glyph * 4f).toInt()), box.bottom)
            val threshold = maxOf(3, (search.height() * .035f).toInt())
            val spans = mutableListOf<Rect>()
            var start = -1
            for (x in search.left..search.right) {
                val hits = if (x < search.right) (search.top until search.bottom).count { light[it * width + x] } else 0
                if (hits >= threshold) { if (start < 0) start = x }
                else if (start >= 0) { spans += Rect(start, search.top, x, search.bottom); start = -1 }
            }
            // Recover adjacent columns even if a white outline connects them to a shirt
            // highlight outside this vertical text interval. A thin panel border is not a column.
            repeat(3) {
                for (span in spans) {
                    if (span.width() < maxOf(4f, seed.glyph * .25f) || span.width() > seed.glyph * 4f) continue
                    val gap = maxOf(box.left - span.right, span.left - box.right, 0)
                    if (gap > maxGap || darkFraction(span) < .45f || lightFraction(span) !in .07f..0.65f) continue
                    if (maxOf(box.right, span.right) - minOf(box.left, span.left) <= seed.glyph * 6f) box.union(span)
                }
            }
            return box
        }

        fun darkFraction(box: Rect) = fraction(box, dark)
        fun lightFraction(box: Rect) = fraction(box, light)
        private fun fraction(box: Rect, mask: BooleanArray): Float {
            if (box.isEmpty) return 0f
            var hits = 0
            for (y in box.top until box.bottom) for (x in box.left until box.right) if (mask[y * width + x]) hits++
            return hits.toFloat() / (box.width() * box.height())
        }
    }
}
