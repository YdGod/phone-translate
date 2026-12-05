package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Evidence gate for a generative recognizer: a fluent answer is not evidence of visible text. */
internal object MangaOcrGate {
    data class Proposal(
        val textBounds: Rect,
        val cropBounds: Rect,
        val seedText: String,
        val glyphHeight: Float,
        val lineCount: Int,
        val writingDirection: WritingDirection,
        val evidenceGlyphs: Int,
    )

    fun propose(bitmap: Bitmap, blocks: List<ScreenText>, candidates: List<OcrCandidate>, area: Rect): List<Proposal> {
        if (candidates.isEmpty() || blocks.none { kanaCount(it.text) >= 2 }) return emptyList()
        val available = Rect(area)
        if (!available.intersect(0, 0, bitmap.width, bitmap.height)) return emptyList()
        val seeds = blocks.filter { block ->
            !block.verifiedMangaText && cjkLetters(block.text).size >= 2 && available.contains(block.bounds.centerX(), block.bounds.centerY()) &&
                block.bounds.width() >= 8 && block.bounds.height() >= 12 &&
                block.bounds.width().toLong() * block.bounds.height() <= 250_000
        }.mapNotNull { block ->
            val supporters = candidates.filter { it.confidence.isFinite() && it.confidence >= .2f &&
                cjkLetters(it.block.text).size >= 2 && OcrSelection.overlaps(it.block, block) }
            if (supporters.isEmpty()) return@mapNotNull null
            val box = Rect(block.bounds)
            if (!box.intersect(available)) return@mapNotNull null
            val contrast = contrast(bitmap, box)
            if (contrast.range < 90 || contrast.minority !in .025.. .48) return@mapNotNull null
            val confidence = supporters.maxOf { it.confidence }
            if (confidence >= .9f && !contrast.lightInk) return@mapNotNull null
            // A weak independent model may corroborate where text is, but cannot
            // provide the seed wording or authorize a generated answer by itself.
            val locatorScripts = candidates.filter { other ->
                other.confidence.isFinite() && other.confidence >= .1f && cjkLetters(other.block.text).size >= 2 &&
                    symmetricOverlap(other.block.bounds, block.bounds) >= .6
            }.map { it.script }.toSet()
            Seed(block, supporters, locatorScripts.size >= 2,
                (1.0 - confidence) * 2 + if (contrast.lightInk) 1.0 else 0.0)
        }.sortedByDescending { it.priority }.take(12)
        val result = mutableListOf<Proposal>()
        for (seed in seeds) {
            val block = seed.block
            val vertical = block.writingDirection == WritingDirection.VERTICAL ||
                (block.bounds.height() > block.bounds.width() * 1.7 && abs(block.geometry.rotationDegrees) in 65f..115f)
            // A complete native Japanese paragraph is stronger localization evidence
            // than a second script seeing only one line. This route is horizontal-only
            // and still requires the same image structure and generated-text checks.
            val strongHorizontalSeed = !vertical && seed.supporters.any { candidate ->
                candidate.script == "japanese" && candidate.confidence >= .65f &&
                    kanaCount(candidate.block.text) >= 2 && symmetricOverlap(candidate.block.bounds, block.bounds) >= .8
            }
            var strip: VerticalTextStrip? = null
            val evidence: Evidence?
            try {
                strip = if (vertical) VerticalTextStrip.createColumns(bitmap, listOf(block.bounds), allowDarkBackground = true) else null
                evidence = if (strip != null && strip.glyphCount in 3..96 &&
                    visibleStructure(bitmap, strip.sourceBounds, strip.glyphHeight, vertical))
                    Evidence(Rect(strip.sourceBounds), strip.glyphHeight, strip.columnBounds.size, strip.glyphCount)
                else {
                    // Failure to split into cells cannot authorize a blind rectangle scan.
                    // Require two script models at the same existing region and image evidence.
                    if (!seed.hasIndependentLocator && !strongHorizontalSeed) null
                    else fallbackEvidence(bitmap, block, available, vertical)
                }
            } finally { strip?.bitmap?.recycle() }
            if (evidence == null || evidence.glyphs !in 3..96 || evidence.glyphHeight !in 6f..180f) continue
            // Pixel segmentation may miss a detached stroke or an entire neighboring
            // column already covered by the native paragraph. Never crop that existing
            // seed away before model recognition or report a smaller replacement box.
            val bounds = Rect(evidence.bounds).apply { union(block.bounds) }
            // Do not ask the generator to complete clipped letters at a user-selected
            // region edge: the character-count evidence belongs to the whole region.
            if (!available.contains(bounds)) continue
            val crop = Rect(bounds).apply {
                inset(-ceil(evidence.glyphHeight * .35f).toInt().coerceIn(2, 24),
                    -ceil(evidence.glyphHeight * .35f).toInt().coerceIn(2, 24))
            }
            if (!crop.intersect(available)) continue
            if (crop.width().toLong() * crop.height() > 400_000 || maxOf(crop.width(), crop.height()) > 1600) continue
            val seedTexts = (listOf(block.text) + seed.supporters.map { it.block.text }).distinct().joinToString("\n")
            val sourceGlyph = block.lineHeight.takeIf { it.isFinite() && it > 1f } ?: evidence.glyphHeight
            val proposal = Proposal(bounds, crop, seedTexts, minOf(sourceGlyph, evidence.glyphHeight), evidence.columns,
                if (vertical) WritingDirection.VERTICAL else WritingDirection.HORIZONTAL, evidence.glyphs)
            val duplicate = result.indexOfFirst { overlapFraction(it.textBounds, bounds) > .55 }
            if (duplicate >= 0) {
                val previous = result[duplicate]
                if (proposal.evidenceGlyphs > previous.evidenceGlyphs)
                    result[duplicate] = proposal.copy(seedText = previous.seedText + "\n" + seedTexts)
            } else if (result.size < 3) result += proposal
        }
        return result
    }

    /** A punctuation/spacing variant is not new OCR content or new erasure authority. */
    fun sameContent(first: String, second: String): Boolean {
        fun letters(text: String) = normalize(text).codePoints().filter { Character.isLetterOrDigit(it) }.toArray()
        val original = letters(first)
        return original.isNotEmpty() && original.contentEquals(letters(second))
    }

    fun accept(proposal: Proposal, text: String, meanConfidence: Float): Boolean {
        if (!meanConfidence.isFinite() || meanConfidence !in .1f..1f || proposal.evidenceGlyphs !in 3..96 ||
            proposal.cropBounds.isEmpty || proposal.textBounds.isEmpty || text.contains('\uFFFD')) return false
        val normalized = normalize(text)
        val points = normalized.codePoints().toArray()
        val letters = points.filter { Character.isLetterOrDigit(it) }
        val cjk = letters.count(VerticalTextRecovery::isCjk)
        if (cjk < 2 || cjk < letters.size * .7 || points.size < maxOf(2.0, proposal.evidenceGlyphs * .5) ||
            points.size > proposal.evidenceGlyphs * 2 + 4 || points.size > 196) return false
        val recognized = cjkLetters(normalized)
        // A larger crop may recover neighboring columns, but part of an actual ML Kit
        // seed must still be represented in order. Confidence alone is never sufficient.
        return proposal.seedText.lineSequence().map(::cjkLetters).filter { it.size >= 2 }.any { seed ->
            // Short, uncertain four-character seeds can contain two substituted
            // glyphs. Retain at least half in order, still requiring two characters
            // and the independent visible-region/length checks above.
            val required = maxOf(2, ceil(minOf(seed.size, recognized.size) * .5).toInt())
            longestCommonSubsequence(seed, recognized) >= required
        }
    }

    private data class Seed(val block: ScreenText, val supporters: List<OcrCandidate>, val hasIndependentLocator: Boolean, val priority: Double)
    private data class Evidence(val bounds: Rect, val glyphHeight: Float, val columns: Int, val glyphs: Int)
    private data class Contrast(val range: Int, val minority: Double, val lightInk: Boolean)

    private fun contrast(bitmap: Bitmap, box: Rect): Contrast {
        val histogram = IntArray(256)
        var count = 0
        val step = maxOf(1, minOf(box.width(), box.height()) / 40)
        for (y in box.top until box.bottom step step) for (x in box.left until box.right step step) {
            histogram[luma(bitmap.getPixel(x, y))]++; count++
        }
        if (count == 0) return Contrast(0, 0.0, false)
        fun percentile(fraction: Double): Int {
            var sum = 0
            for (value in histogram.indices) { sum += histogram[value]; if (sum >= maxOf(1, (count * fraction).toInt())) return value }
            return 255
        }
        val low = percentile(.08); val high = percentile(.92)
        val split = (low + high) / 2
        val lower = histogram.take(split + 1).sum()
        val upper = count - lower
        return Contrast(high - low, minOf(lower, upper).toDouble() / count, lower > upper)
    }

    private fun fallbackEvidence(bitmap: Bitmap, block: ScreenText, available: Rect, vertical: Boolean): Evidence? {
        val glyph = block.lineHeight.takeIf { it.isFinite() && it in 6f..180f }
            ?: minOf(block.bounds.width(), block.bounds.height()).toFloat()
        if (!vertical) {
            val count = cjkLetters(block.text).size
            return if (visibleStructure(bitmap, block.bounds, glyph, false))
                Evidence(Rect(block.bounds), glyph, maxOf(1, block.lineCount), count) else null
        }
        val search = Rect(block.bounds).apply {
            inset(-ceil(glyph * 3f).toInt(), -ceil(glyph * .8f).toInt())
        }
        if (!search.intersect(available)) return null
        if (search.width().toLong() * search.height() > 400_000) return null
        // A tight outlined-letter box can contain more white outline than black
        // background. Determine polarity from its bounded surrounding region instead.
        val white = contrast(bitmap, search).lightInk
        val histogram = IntArray(search.width())
        for (x in search.left until search.right) for (y in block.bounds.top until block.bounds.bottom) {
            val value = luma(bitmap.getPixel(x, y))
            if (if (white) value > 180 else value < 100) histogram[x - search.left]++
        }
        val minimum = maxOf(3, (block.bounds.height() * .14f).toInt())
        val maximum = (block.bounds.height() * .72f).toInt()
        val ranges = mutableListOf<IntRange>()
        var start = -1
        for (x in 0..histogram.size) {
            val hit = x < histogram.size && histogram[x] in minimum..maximum
            if (hit && start < 0) start = x
            if (!hit && start >= 0) { ranges += start until x; start = -1 }
        }
        val centers = ranges.mapNotNull { run ->
            val width = run.last + 1 - run.first
            if (width < glyph * .3f || width > glyph * 1.5f) return@mapNotNull null
            search.left + (run.first + run.last + 1) / 2f
        }.toMutableList()
        // A light collar or a touching outline can merge adjacent x-projection bands.
        // The original ML box remains an independent anchor; nearby glyph-pitch
        // proposals still need the full image-structure test below.
        for (offset in -3..3) centers += block.bounds.exactCenterX() + offset * glyph
        val columns = centers.distinct().mapNotNull { center ->
            val column = Rect((center - glyph * .55f).roundToInt(), search.top,
                (center + glyph * .55f).roundToInt(), search.bottom)
            if (!column.intersect(available)) return@mapNotNull null
            if (!visibleStructure(bitmap, column, glyph, true, white)) return@mapNotNull null
            trimToInk(bitmap, column, white, glyph, block.bounds)?.takeIf { box ->
                abs(box.top - block.bounds.top) <= glyph &&
                    minOf(box.bottom, block.bounds.bottom) - maxOf(box.top, block.bounds.top) >= minOf(box.height(), block.bounds.height()) * .55
            }
        }.sortedBy { abs(it.centerX() - block.bounds.centerX()) }
        val anchor = columns.firstOrNull { abs(it.centerX() - block.bounds.centerX()) <= glyph * .75f } ?: return null
        val selected = mutableListOf(anchor)
        for (column in columns) {
            if (selected.size == 4) break
            if (selected.any { overlapFraction(it, column) > .4 }) continue
            if (selected.any { abs(it.centerX() - column.centerX()) <= glyph * 1.8f }) selected += column
        }
        val bounds = Rect(selected.first()).apply { selected.drop(1).forEach { union(it) } }
        val estimated = selected.sumOf { (it.height() / (glyph * .8f)).roundToInt().coerceAtLeast(2) }
        return Evidence(bounds, glyph * .85f, selected.size, estimated)
    }

    private fun visibleStructure(bitmap: Bitmap, box: Rect, glyph: Float, vertical: Boolean, lightInkOverride: Boolean? = null): Boolean {
        if (box.isEmpty || box.width().toLong() * box.height() > 100_000) return false
        val c = contrast(bitmap, box)
        // Balanced dark/light coverage is valid for hollow/outlined lettering; the
        // row reversals and component tests distinguish it from a simple split edge.
        if (c.range < 90 || c.minority !in .08.. .5) return false
        val lightInk = lightInkOverride ?: c.lightInk
        val primary = if (vertical) box.height() else box.width()
        val secondary = if (vertical) box.width() else box.height()
        if (primary < glyph * 1.8) return false
        val rows = IntArray(primary)
        val columns = IntArray(secondary)
        for (y in box.top until box.bottom) for (x in box.left until box.right) {
            val value = luma(bitmap.getPixel(x, y))
            if (if (lightInk) value > 180 else value < 100) {
                rows[if (vertical) y - box.top else x - box.left]++
                columns[if (vertical) x - box.left else y - box.top]++
            }
        }
        val activeColumns = columns.count { it > primary * .07 }
        val varying = (1 until rows.size).count { abs(rows[it] - rows[it - 1]) >= maxOf(1, (glyph * .08f).toInt()) }
        var reversals = 0
        var lastSign = 0
        for (index in 1 until rows.size) {
            val delta = rows[index] - rows[index - 1]
            if (abs(delta) < maxOf(2, (glyph * .08f).toInt())) continue
            val sign = if (delta > 0) 1 else -1
            if (lastSign != 0 && sign != lastSign) reversals++
            lastSign = sign
        }
        val activeRows = rows.count { it >= maxOf(2, (secondary * .07f).toInt()) }
        // A continuous hair/rule has little row variation, while random speckle fills
        // most rows/columns without enough compact glyph-sized foreground structure.
        return activeColumns >= glyph * .35 && activeRows >= primary * .35 &&
            varying >= maxOf(4, (primary / glyph * 1.5f).toInt()) &&
            reversals >= maxOf(4, (primary / glyph * 2f).toInt()) && compactInkComponent(bitmap, box, lightInk, glyph)
    }

    private fun compactInkComponent(bitmap: Bitmap, box: Rect, white: Boolean, glyph: Float): Boolean {
        val width = box.width(); val height = box.height()
        val seen = BooleanArray(width * height)
        val queue = IntArray(seen.size)
        fun ink(at: Int): Boolean {
            val value = luma(bitmap.getPixel(box.left + at % width, box.top + at / width))
            return if (white) value > 180 else value < 100
        }
        var substantial = 0
        for (start in seen.indices) {
            if (seen[start] || !ink(start)) continue
            var head = 0; var tail = 1; queue[0] = start; seen[start] = true
            var left = start % width; var right = left; var top = start / width; var bottom = top
            while (head < tail) {
                val at = queue[head++]; val x = at % width; val y = at / width
                left = minOf(left, x); right = maxOf(right, x); top = minOf(top, y); bottom = maxOf(bottom, y)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx; val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val next = ny * width + nx
                    if (!seen[next] && ink(next)) { seen[next] = true; queue[tail++] = next }
                }
            }
            val w = right - left + 1; val h = bottom - top + 1
            if (w >= glyph * .3 && h >= glyph * .3 && tail >= w.toLong() * h * .12) {
                substantial += if (w >= glyph * .45 && h >= glyph * 2 && tail >= w.toLong() * h * .18) 2 else 1
            }
        }
        return substantial >= 2
    }

    private fun trimToInk(bitmap: Bitmap, box: Rect, white: Boolean, glyph: Float, anchor: Rect): Rect? {
        val groups = mutableListOf<Rect>()
        var top = box.bottom; var bottom = box.top
        for (y in box.top until box.bottom) {
            var count = 0
            for (x in box.left until box.right) {
                val value = luma(bitmap.getPixel(x, y))
                if (if (white) value > 180 else value < 100) count++
            }
            if (count >= maxOf(2, (glyph * .08f).toInt())) {
                if (bottom > top && y - bottom > glyph * .3f) {
                    groups += Rect(box.left, top, box.right, bottom)
                    top = box.bottom
                }
                top = minOf(top, y); bottom = y + 1
            }
        }
        if (bottom > top) groups += Rect(box.left, top, box.right, bottom)
        return groups.filter { it.height() >= glyph * 2 }.maxByOrNull {
            (minOf(it.bottom, anchor.bottom) - maxOf(it.top, anchor.top)).coerceAtLeast(0)
        }
    }

    private fun overlapFraction(first: Rect, second: Rect): Double {
        val overlap = Rect(first)
        if (!overlap.intersect(second)) return 0.0
        val smaller = minOf(first.width().toLong() * first.height(), second.width().toLong() * second.height())
        return if (smaller <= 0) 0.0 else overlap.width().toDouble() * overlap.height() / smaller
    }

    private fun symmetricOverlap(first: Rect, second: Rect): Double {
        val overlap = Rect(first)
        if (!overlap.intersect(second)) return 0.0
        val larger = maxOf(first.width().toLong() * first.height(), second.width().toLong() * second.height())
        return if (larger <= 0) 0.0 else overlap.width().toDouble() * overlap.height() / larger
    }

    private fun kanaCount(text: String) = normalize(text).codePoints().filter {
        Character.UnicodeScript.of(it) in setOf(Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)
    }.count().toInt()
    private fun cjkLetters(text: String) = normalize(text).codePoints().filter(VerticalTextRecovery::isCjk).toArray()
    private fun normalize(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).filterNot(Char::isWhitespace)
    private fun luma(color: Int) = (Color.red(color) * 77 + Color.green(color) * 150 + Color.blue(color) * 29) shr 8
    private fun longestCommonSubsequence(first: IntArray, second: IntArray): Int {
        if (first.size > 196 || second.size > 196) return 0
        val previous = IntArray(second.size + 1)
        for (a in first) {
            var diagonal = 0
            for (j in second.indices) {
                val old = previous[j + 1]
                previous[j + 1] = if (a == second[j]) diagonal + 1 else maxOf(previous[j], previous[j + 1])
                diagonal = old
            }
        }
        return previous.last()
    }
}
