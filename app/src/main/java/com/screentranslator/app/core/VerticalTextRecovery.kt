package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.abs

/** Re-read uncertain upright CJK columns as a horizontal row of unrotated glyphs. */
internal object VerticalTextRecovery {
    /** Instrumentation-only hook; never enabled by the running translation service. */
    internal var diagnosticObserver: ((List<Rect>, Boolean, String?, Float?, Int) -> Unit)? = null
    internal var diagnosticBitmapObserver: ((Bitmap) -> Unit)? = null
    /** Bounds, columnBounds and glyphHeight all use the input bitmap's pixel coordinates. */
    data class Result(val text: String, val bounds: Rect, val confidence: Float,
        val glyphHeight: Float = bounds.width().toFloat(), val columnBounds: List<Rect> = listOf(bounds))

    suspend fun recognize(bitmap: Bitmap, bounds: Rect, recognizer: TextRecognizer, sourceConfidence: Float,
        allowDarkBackground: Boolean = false): Result? =
        recognizeColumns(bitmap, listOf(bounds), recognizer, sourceConfidence, allowDarkBackground)

    suspend fun recognizeColumns(bitmap: Bitmap, columns: List<Rect>, recognizer: TextRecognizer, sourceConfidence: Float,
        allowDarkBackground: Boolean = false): Result? {
        var ownedStrip: VerticalTextStrip? = null
        try {
            withContext(Dispatchers.Default) { ownedStrip = VerticalTextStrip.createColumns(bitmap, columns, allowDarkBackground) }
            val strip = ownedStrip ?: run {
                diagnosticObserver?.invoke(columns,allowDarkBackground,null,null,0)
                return null
            }
            diagnosticBitmapObserver?.invoke(strip.bitmap)
            currentCoroutineContext().ensureActive()
            val result = withContext(NonCancellable) {
                recognizer.process(InputImage.fromBitmap(strip.bitmap, 0)).await()
            }
            currentCoroutineContext().ensureActive()
            val text = result.text.filterNot(Char::isWhitespace)
            val points = text.codePoints().toArray()
            val letters = points.filter { Character.isLetterOrDigit(it) }
            val cjk = letters.count(::isCjk)
            val confidence = result.textBlocks.flatMap { it.lines }.map { it.confidence }
                .filter { it.isFinite() && it > 0f }.average().toFloat()
            diagnosticObserver?.invoke(columns,allowDarkBackground,text,confidence.takeIf { it.isFinite() },strip.glyphCount)
            // Rotated horizontal text is not upright vertical text. Accept the alternate
            // reading only with strong, improved CJK evidence, never merely due to angle.
            if (!confidence.isFinite() || confidence < maxOf(.65f, sourceConfidence + .08f) ||
                cjk < 2 || cjk < letters.size * .7 ||
                points.size < strip.glyphCount * .65 || points.size > strip.glyphCount * 1.7) return null
            return Result(text, strip.sourceBounds, confidence, strip.glyphHeight, strip.columnBounds)
        } finally { ownedStrip?.bitmap?.recycle() }
    }

    fun isCjk(codePoint: Int): Boolean = when (Character.UnicodeScript.of(codePoint)) {
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> true
        else -> false
    }
}

internal data class VerticalTextStrip(val bitmap: Bitmap, val sourceBounds: Rect, val glyphCount: Int,
    val glyphHeight: Float = sourceBounds.width().toFloat(), val columnBounds: List<Rect> = listOf(sourceBounds)) {
    companion object {
        fun createColumns(source: Bitmap, columns: List<Rect>, allowDarkBackground: Boolean = false): VerticalTextStrip? {
            if (columns.size !in 1..4) return null
            val chosen = if (allowDarkBackground && columns.all { isDarkColumn(source, it) })
                discoverDarkColumns(source, columns) else columns
            if (chosen.size == 1) return create(source, chosen.single(), allowDarkBackground)
            val strips = mutableListOf<VerticalTextStrip>()
            try {
                for (column in chosen) strips += create(source, column, allowDarkBackground) ?: return null
                val width = strips.sumOf { it.bitmap.width }
                val height = strips.maxOf { it.bitmap.height }
                if (width > 8192 || width.toLong() * height > 1_000_000) return null
                val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    image.eraseColor(Color.WHITE)
                    val canvas = Canvas(image)
                    val sourceBounds = Rect(strips.first().sourceBounds)
                    var x = 0f
                    strips.forEach { strip ->
                        canvas.drawBitmap(strip.bitmap, x, (height - strip.bitmap.height) / 2f, null)
                        sourceBounds.union(strip.sourceBounds)
                        x += strip.bitmap.width
                    }
                    val heights = strips.map { it.glyphHeight }.sorted()
                    return VerticalTextStrip(image, sourceBounds, strips.sumOf { it.glyphCount }, heights[heights.size / 2],
                        strips.flatMap { it.columnBounds })
                } catch (error: Throwable) { image.recycle(); throw error }
            } finally { strips.forEach { it.bitmap.recycle() } }
        }

        fun create(source: Bitmap, requested: Rect, allowDarkBackground: Boolean = false): VerticalTextStrip? {
            if (allowDarkBackground && isDarkColumn(source, requested)) return createDark(source, requested)
            val bounds = Rect(requested)
            if (!bounds.intersect(0, 0, source.width, source.height)) return null
            val width = bounds.width()
            // Native vertical boxes can cut off detached punctuation dots. Recover a
            // small top/bottom margin from the source, without touching neighboring columns.
            bounds.inset(0, -maxOf(2, width / 5))
            bounds.intersect(0, 0, source.width, source.height)
            val height = bounds.height()
            if (width !in 8..256 || height > 4096 || width.toLong() * height > 1_000_000 ||
                height < width * 2 || height > width * 40) return null
            val pixels = IntArray(width * height)
            source.getPixels(pixels, 0, width, bounds.left, bounds.top, width, height)
            fun dark(pixel: Int): Boolean = Color.red(pixel) * 77 + Color.green(pixel) * 150 + Color.blue(pixel) * 29 < 150 * 256
            // This recovery handles dark print on a light speech bubble. Do not reflow
            // arbitrary comic artwork, reversed captions, or very dense textured regions.
            if (pixels.count { !dark(it) } < pixels.size * .55) return null
            val rows = IntArray(height) { y -> (0 until width).count { x -> dark(pixels[y * width + x]) } }
            val runs = mutableListOf<IntRange>()
            var start = -1
            for (y in 0..height) {
                val occupied = y < height && rows[y] >= maxOf(2, width / 12)
                if (occupied && start < 0) start = y
                if (!occupied && start >= 0) { runs += start until y; start = -1 }
            }
            // A glyph such as ラ has a detached top stroke. Join short adjacent runs
            // within one character cell, while keeping full-height neighboring glyphs apart.
            val glyphs = mutableListOf<Rect>()
            var index = 0
            while (index < runs.size) {
                val top = runs[index].first
                var bottom = runs[index].last + 1
                index++
                while (index < runs.size && bottom - top < width * .55 &&
                    runs[index].first - bottom <= width * .25 && runs[index].last + 1 - top <= width * 1.35) {
                    bottom = runs[index].last + 1
                    index++
                }
                var left = width
                var right = 0
                for (y in top until bottom) for (x in 0 until width) if (dark(pixels[y * width + x])) {
                    left = minOf(left, x); right = maxOf(right, x + 1)
                }
                if (right - left >= width * .2 && bottom - top >= width * .15) {
                    glyphs += Rect(bounds.left + left, bounds.top + top, bounds.left + right, bounds.top + bottom)
                }
            }
            if (glyphs.size !in 2..40 || glyphs.count { it.width().toFloat() / it.height() in .45f..1.8f } < glyphs.size * .7) return null
            val cell = glyphs.maxOf { maxOf(it.width(), it.height()) }
            val gap = maxOf(2, cell / 8)
            val padding = maxOf(4, cell / 3)
            val output = Bitmap.createBitmap(glyphs.size * (cell + gap) - gap + padding * 2,
                cell + padding * 2, Bitmap.Config.ARGB_8888)
            output.eraseColor(Color.WHITE)
            val canvas = Canvas(output)
            val sourceBounds = Rect(glyphs.first())
            glyphs.forEachIndexed { i, glyph ->
                sourceBounds.union(glyph)
                val x = padding + i * (cell + gap) + (cell - glyph.width()) / 2
                val y = padding + (cell - glyph.height()) / 2
                canvas.drawBitmap(source, glyph, Rect(x, y, x + glyph.width(), y + glyph.height()), null)
            }
            val heights = glyphs.map { it.height() }.sorted()
            return VerticalTextStrip(output, sourceBounds, glyphs.size, heights[heights.size / 2].toFloat(), listOf(Rect(sourceBounds)))
        }

        private fun luma(color: Int) = (Color.red(color) * 77 + Color.green(color) * 150 + Color.blue(color) * 29) shr 8

        private fun isDarkColumn(source: Bitmap, requested: Rect): Boolean {
            val area = Rect(requested)
            if (!area.intersect(0, 0, source.width, source.height) || area.width() !in 8..256 ||
                area.height() < area.width() * 1.7 || area.width().toLong() * area.height() > 1_000_000) return false
            var dark = 0; var light = 0; var total = 0
            val step = maxOf(1, minOf(area.width(), area.height()) / 32)
            for (y in area.top until area.bottom step step) for (x in area.left until area.right step step) {
                val value = luma(source.getPixel(x, y))
                if (value < 130) dark++
                if (value > 185) light++
                total++
            }
            return total > 0 && dark > total * .5 && light in maxOf(3, total / 30)..(total * .48).toInt()
        }

        /** Geometric proposals only; every proposal must pass independent glyph segmentation. */
        private fun discoverDarkColumns(source: Bitmap, anchors: List<Rect>): List<Rect> {
            val widths = anchors.map { it.width() }.sorted()
            val glyph = widths[widths.size / 2].toFloat()
            if (glyph !in 8f..180f) return anchors
            val anchorArea = Rect(anchors.first()).apply { anchors.drop(1).forEach { union(it) } }
            val search = Rect(anchorArea).apply {
                inset(-ceil(glyph * 3.2f).toInt(), -ceil(glyph * .8f).toInt())
                intersect(0, 0, source.width, source.height)
            }
            if (search.width().toLong() * search.height() > 500_000) return anchors
            val histogram = IntArray(search.width())
            for (x in search.left until search.right) for (y in anchorArea.top.coerceAtLeast(0) until anchorArea.bottom.coerceAtMost(source.height))
                if (luma(source.getPixel(x, y)) > 185) histogram[x - search.left]++
            val threshold = maxOf(3, (anchorArea.height() * .12).toInt())
            val runs = mutableListOf<IntRange>()
            var start = -1
            for (x in 0..histogram.size) {
                val hit = x < histogram.size && histogram[x] >= threshold
                if (hit && start < 0) start = x
                if (!hit && start >= 0) { runs += start until x; start = -1 }
            }
            val proposals = mutableListOf<Rect>()
            for (run in runs) {
                val runWidth = run.last + 1 - run.first
                if (runWidth < glyph * .3 || runWidth > glyph * 1.45 || run.first == 0 || run.last == histogram.lastIndex) continue
                val center = search.left + (run.first + run.last + 1) / 2f
                val box = Rect((center - glyph / 2).roundToInt(), search.top,
                    (center + glyph / 2).roundToInt(), search.bottom)
                if (!box.intersect(0, 0, source.width, source.height) || !isDarkColumn(source, box)) continue
                val cells = darkGlyphs(source, box) ?: continue
                // Do not append a detached hair highlight/art stroke below the phrase.
                // Discovery may extend past a native box, but only through a tightly
                // spaced sequence of glyph cells near that box's vertical extent.
                val sequences = mutableListOf<MutableList<Rect>>()
                for (cell in cells) {
                    if (sequences.isEmpty() || cell.top - sequences.last().last().bottom > glyph * .3f)
                        sequences += mutableListOf(cell)
                    else sequences.last() += cell
                }
                val sequence = sequences.filter { it.size >= 2 }.maxByOrNull { group ->
                    val top = maxOf(group.first().top, anchorArea.top)
                    val bottom = minOf(group.last().bottom, anchorArea.bottom)
                    (bottom - top).coerceAtLeast(0)
                } ?: continue
                val actual = Rect(sequence.first()).apply { sequence.drop(1).forEach { union(it) } }
                val overlap = minOf(actual.bottom, anchorArea.bottom) - maxOf(actual.top, anchorArea.top)
                if (abs(actual.top - anchorArea.top) > glyph || overlap < minOf(actual.height(), anchorArea.height()) * .55 ||
                    actual.width() < glyph * .45 || actual.width() > glyph * 1.35) continue
                box.top = actual.top; box.bottom = actual.bottom
                if (proposals.none { abs(it.exactCenterX() - box.exactCenterX()) < glyph * .65 }) proposals += box
            }
            // Expansion must retain a column corresponding to an anchor, and must be
            // one tight adjacent sequence rather than detached white facial details.
            val anchorProposal = proposals.minByOrNull { candidate -> anchors.minOf { abs(it.exactCenterX() - candidate.exactCenterX()) } }
                ?.takeIf { candidate -> anchors.any { abs(it.exactCenterX() - candidate.exactCenterX()) <= glyph * .65 } }
                ?: return anchors
            val connected = mutableListOf(anchorProposal)
            for (candidate in proposals.sortedBy { abs(it.exactCenterX() - anchorProposal.exactCenterX()) }) {
                if (candidate in connected || connected.size >= 4) continue
                if (connected.any { abs(it.exactCenterX() - candidate.exactCenterX()) <= glyph * 1.65 }) connected += candidate
            }
            return connected.sortedByDescending { it.exactCenterX() }
        }

        private fun darkGlyphs(source: Bitmap, requested: Rect): List<Rect>? {
            val bounds = Rect(requested).apply { inset(0, -maxOf(2, requested.width() / 5)) }
            if (!bounds.intersect(0, 0, source.width, source.height)) return null
            val width = bounds.width(); val height = bounds.height()
            if (width !in 8..256 || height !in 1..4096 || height < width * 1.7 || height > width * 40 ||
                width.toLong() * height > 1_000_000) return null
            val rows = IntArray(height) { y -> (bounds.left until bounds.right).count { x -> luma(source.getPixel(x, bounds.top + y)) > 185 } }
            val runs = mutableListOf<IntRange>()
            var start = -1
            for (y in 0..height) {
                val hit = y < height && rows[y] >= maxOf(2, width / 12)
                if (hit && start < 0) start = y
                if (!hit && start >= 0) { runs += start until y; start = -1 }
            }
            val cells = mutableListOf<IntRange>()
            var at = 0
            while (at < runs.size) {
                val top = runs[at].first
                var bottom = runs[at].last + 1
                at++
                while (at < runs.size && bottom - top < width * .45 && runs[at].first - bottom < width * .25 &&
                    runs[at].last + 1 - top < width * 1.35) { bottom = runs[at].last + 1; at++ }
                val count = if (bottom - top > width * 1.6) ((bottom - top) / (width * .8)).roundToInt().coerceAtLeast(2) else 1
                var previous = top
                for (part in 1..count) {
                    val expected = top + (bottom - top) * part / count
                    val end = if (part == count) bottom else {
                        val radius = maxOf(1, (width * .16).roundToInt())
                        val low = maxOf(previous + (width * .5).toInt(), expected - radius)
                        val high = minOf(bottom - (count - part) * maxOf(2, (width * .45).toInt()), expected + radius)
                        if (low > high) expected else (low..high).minBy { y ->
                            (rows.getOrElse(y - 1) { 0 } + rows.getOrElse(y) { 0 }).toDouble() + abs(y - expected) * .2
                        }
                    }
                    if (end > previous) cells += previous until end
                    previous = end
                }
            }
            val glyphs = cells.mapNotNull { run ->
                var left = width; var right = -1
                var top = height; var bottom = -1
                for (y in run) for (x in 0 until width) if (luma(source.getPixel(bounds.left + x, bounds.top + y)) > 185) {
                    left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
                }
                if (right < left || right - left + 1 < width * .15 || bottom - top + 1 < width * .15) null
                else Rect(bounds.left + left, bounds.top + top, bounds.left + right + 1, bounds.top + bottom + 1)
            }
            if (glyphs.size !in 2..40 || glyphs.count { it.width().toFloat() / it.height() in .25f..1.8f } < glyphs.size * .75) return null
            return glyphs
        }

        private fun createDark(source: Bitmap, requested: Rect): VerticalTextStrip? {
            val glyphs = darkGlyphs(source, requested) ?: return null
            val heights = glyphs.map { it.height() }.sorted()
            val glyphHeight = heights[heights.size / 2].toFloat()
            val scale = (48f / glyphHeight).coerceIn(1f, 3f)
            val cell = ceil(glyphs.maxOf { maxOf(it.width(), it.height()) } * scale).toInt().coerceIn(24, 96)
            val padding = maxOf(6, cell / 4)
            val gap = maxOf(4, cell / 7)
            val width = glyphs.size * (cell + gap) - gap + padding * 2
            val height = cell + padding * 2
            if (width > 8192 || width.toLong() * height > 1_000_000) return null
            val output = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                output.eraseColor(Color.WHITE)
                val sourceBounds = Rect(glyphs.first())
                glyphs.forEachIndexed { index, glyph ->
                    sourceBounds.union(glyph)
                    val rasterScale = minOf(scale, cell.toFloat() / maxOf(glyph.width(), glyph.height()))
                    val w = (glyph.width() * rasterScale).roundToInt().coerceIn(1, cell)
                    val h = (glyph.height() * rasterScale).roundToInt().coerceIn(1, cell)
                    val margin = 3
                    val stride = w + margin * 2
                    val ink = BooleanArray(stride * (h + margin * 2))
                    for (y in 0 until h) for (x in 0 until w) {
                        val sx = glyph.left + minOf(glyph.width() - 1, x * glyph.width() / w)
                        val sy = glyph.top + minOf(glyph.height() - 1, y * glyph.height() / h)
                        ink[(y + margin) * stride + x + margin] = luma(source.getPixel(sx, sy)) > 185
                    }
                    // Closing is confined to one already-separated glyph, so it cannot
                    // connect characters or adjacent columns as whole-image closing did.
                    val radius = (cell / 24).coerceIn(1, 3)
                    val dilated = BooleanArray(ink.size)
                    for (y in margin until h + margin) for (x in margin until w + margin) {
                        if (!ink[y * stride + x]) continue
                        for (dy in -radius..radius) for (dx in -radius..radius) dilated[(y + dy) * stride + x + dx] = true
                    }
                    val left = padding + index * (cell + gap) + (cell - w) / 2
                    val top = padding + (cell - h) / 2
                    for (y in 0 until h) for (x in 0 until w) {
                        var filled = true
                        for (dy in -radius..radius) for (dx in -radius..radius)
                            if (!dilated[(y + margin + dy) * stride + x + margin + dx]) filled = false
                        if (filled) output.setPixel(left + x, top + y, Color.BLACK)
                    }
                }
                return VerticalTextStrip(output, sourceBounds, glyphs.size, glyphHeight, listOf(Rect(sourceBounds)))
            } catch (error: Throwable) { output.recycle(); throw error }
        }
    }
}
