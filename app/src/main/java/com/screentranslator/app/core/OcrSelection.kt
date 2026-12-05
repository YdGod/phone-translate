package com.screentranslator.app.core

import java.util.Locale
import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin

internal data class OcrCandidate(val block: ScreenText, val script: String, val confidence: Float)

/** Different script models also recognize Latin characters, so overlapping results are alternatives. */
internal object OcrSelection {
    private val isolatedS = Regex("(?<![\\p{sc=Latin}\\p{Nd}_./@'’-])[sｓ](?![\\p{sc=Latin}\\p{Nd}_./@'’-])")

    fun merge(candidates: List<OcrCandidate>): List<ScreenText> {
        val chosen = mutableListOf<ScreenText>()
        // Supplementary Han characters are surrogate pairs in UTF-16, not two letters.
        val usable = candidates.filter { candidate ->
            candidate.block.text.codePoints().anyMatch { Character.isLetterOrDigit(it) }
        }
        val normalized = usable.associateWith { normalize(it.block.text) }
        val comparable = usable.filterNot { hasCleanerJapaneseReading(it, usable, normalized) }
        val ranked = comparable.sortedByDescending { candidate ->
            val agreeingScripts = comparable.asSequence().filter { other ->
                other.script != candidate.script && normalized[other] == normalized[candidate] && overlaps(other.block, candidate.block)
            }.map { it.script }.distinct().count()
            quality(candidate) + agreeingScripts * .45
        }
        ranked.forEach { candidate ->
            val conflicts = chosen.filter { overlaps(it, candidate.block) }
            if (conflicts.isEmpty()) {
                chosen += candidate.block
            } else if (conflicts.all { containsAdditionalText(candidate.block, it) }) {
                // A confident shared label must not erase the rest of a paragraph seen by
                // another model. Replace its fragments only when their text and actual
                // geometry are both contained in the more complete result.
                chosen.removeAll(conflicts.toSet())
                chosen += candidate.block
            }
        }
        // The translation client reports its own explicit screen-size limit. Silently
        // truncating dense charts here made successfully recognized text disappear.
        return chosen.sortedWith(compareBy<ScreenText> { it.bounds.top }.thenBy { it.bounds.left })
    }

    private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC)
        .filterNot(Char::isWhitespace).lowercase(Locale.ROOT)

    private fun hasCleanerJapaneseReading(candidate: OcrCandidate, candidates: List<OcrCandidate>,
                                          normalized: Map<OcrCandidate, String>): Boolean {
        if (candidate.block.verifiedMangaText) return false
        val text = candidate.block.text
        val letter = isolatedS.find(text) ?: return false
        val before = text.substring(0, letter.range.first).trimEnd()
        val after = text.substring(letter.range.last + 1).trimStart()
        if (before.isEmpty() || !VerticalTextRecovery.isCjk(before.codePointBefore(before.length))) return false
        if (after.isNotEmpty() && !VerticalTextRecovery.isCjk(after.codePointAt(0)) && after.first() !in "。、！？｣」") return false
        if (isolatedS.find(text, letter.range.last + 1) != null || text.codePoints().filter { codePoint ->
                val script = Character.UnicodeScript.of(codePoint)
                script == Character.UnicodeScript.HIRAGANA || script == Character.UnicodeScript.KATAKANA
            }.limit(2).count() < 2) return false

        // Require a second, similarly sized OCR reading with identical surrounding text.
        // Otherwise the extra-character rule would reward the longer, noisier candidate.
        val cleanText = normalize(text.removeRange(letter.range))
        val source = candidate.block
        return candidates.any { alternative ->
            val block = alternative.block
            val reliable = alternative.confidence >= maxOf(OcrScriptPriority.MIN_CONFIDENCE, candidate.confidence - .06f)
            alternative.script == "japanese" && (reliable || block.verifiedMangaText) &&
                normalized[alternative] == cleanText && overlaps(source, block) &&
                intersectionArea(source, block) >= maxOf(source.geometry.width * source.geometry.height,
                    block.geometry.width * block.geometry.height) * .85
        }
    }

    private fun containsAdditionalText(container: ScreenText, fragment: ScreenText): Boolean {
        val completeText = normalize(container.text)
        val fragmentText = normalize(fragment.text)
        if (completeText.length <= fragmentText.length || !completeText.contains(fragmentText)) return false
        val fragmentArea = fragment.geometry.width * fragment.geometry.height
        return fragmentArea > 0f && intersectionArea(container, fragment) >= fragmentArea * .9
    }

    private fun quality(candidate: OcrCandidate): Double {
        val letters = Normalizer.normalize(candidate.block.text, Normalizer.Form.NFC)
            .codePoints().filter { Character.isLetterOrDigit(it) }.toArray()
        if (letters.isEmpty()) return -1.0
        val nativeCount = letters.count { codePoint ->
            val unicodeScript = Character.UnicodeScript.of(codePoint)
            when (candidate.script) {
                "chinese" -> unicodeScript == Character.UnicodeScript.HAN
                "japanese" -> unicodeScript == Character.UnicodeScript.HIRAGANA ||
                    unicodeScript == Character.UnicodeScript.KATAKANA
                "korean" -> unicodeScript == Character.UnicodeScript.HANGUL
                else -> false
            }
        }
        // Prefer confident, complete blocks. Positive script evidence rescues CJK from a
        // Latin model's plausible-looking ASCII substitutions; a tie favors the Latin pass.
        // A stray Hangul/kana substitution inside a long Latin paragraph is weak
        // script evidence. Do not award it the same fixed bonus as a native label.
        // Short CJK labels and genuinely mixed labels retain their existing support.
        val nativeRatio = nativeCount.toDouble() / letters.size
        val support = (nativeRatio / .2).coerceAtMost(1.0)
        val nativeEvidence = if (nativeCount == 0) 0.0 else
            (.7 + .5 * nativeRatio) * support * support
        return candidate.confidence.coerceIn(0f, 1f) * 4.0 + ln(letters.size + 1.0) * .32 + nativeEvidence
    }

    internal fun overlaps(first: ScreenText, second: ScreenText): Boolean {
        val smallerArea = minOf(first.geometry.width * first.geometry.height, second.geometry.width * second.geometry.height)
        return smallerArea > 0f && intersectionArea(first, second) > smallerArea * .62
    }

    private fun intersectionArea(first: ScreenText, second: ScreenText): Double {
        val a = first.bounds
        val b = second.bounds
        val width = (minOf(a.right, b.right) - maxOf(a.left, b.left)).coerceAtLeast(0)
        val height = (minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)).coerceAtLeast(0)
        if (width == 0 || height == 0) return 0.0
        // Adjacent tilted lines can have almost identical axis-aligned envelopes. Intersect
        // their actual rotated rectangles so automatic script deduplication keeps both lines.
        var intersection = polygon(first.geometry)
        val clip = polygon(second.geometry)
        for (edge in clip.indices) {
            if (intersection.isEmpty()) return 0.0
            val start = clip[edge]
            val end = clip[(edge + 1) % clip.size]
            val output = mutableListOf<Vertex>()
            var previous = intersection.last()
            var previousSide = cross(start, end, previous)
            for (current in intersection) {
                val currentSide = cross(start, end, current)
                if ((currentSide >= 0) != (previousSide >= 0)) {
                    val fraction = previousSide / (previousSide - currentSide)
                    output += Vertex(previous.x + fraction * (current.x - previous.x), previous.y + fraction * (current.y - previous.y))
                }
                if (currentSide >= 0) output += current
                previous = current
                previousSide = currentSide
            }
            intersection = output
        }
        return abs(intersection.indices.sumOf { index ->
            val next = intersection[(index + 1) % intersection.size]
            intersection[index].x * next.y - next.x * intersection[index].y
        }) / 2
    }

    private data class Vertex(val x: Double, val y: Double)

    private fun polygon(box: TextGeometry): List<Vertex> {
        val radians = Math.toRadians(box.rotationDegrees.toDouble())
        val cosine = cos(radians)
        val sine = sin(radians)
        return listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1).map { (horizontal, vertical) ->
            val x = horizontal * box.width / 2
            val y = vertical * box.height / 2
            Vertex(box.centerX + x * cosine - y * sine, box.centerY + x * sine + y * cosine)
        }
    }

    private fun cross(start: Vertex, end: Vertex, point: Vertex): Double =
        (end.x - start.x) * (point.y - start.y) - (end.y - start.y) * (point.x - start.x)

    fun alignment(block: TextGeometry, lines: List<TextGeometry>): TextAlignment {
        if (lines.size < 2) return TextAlignment.START
        val angle = Math.toRadians(block.rotationDegrees.toDouble())
        val centers = lines.map { (it.centerX - block.centerX) * cos(angle) + (it.centerY - block.centerY) * sin(angle) }
        val left = lines.indices.map { centers[it] - lines[it].width / 2 }
        val right = lines.indices.map { centers[it] + lines[it].width / 2 }
        fun deviation(values: List<Double>): Double {
            val average = values.average()
            return values.sumOf { abs(it - average) } / values.size
        }
        val leftError = deviation(left)
        val rightError = deviation(right)
        val centerError = deviation(centers)
        // Equal-width lines are ambiguous. Keep the ordinary physical left alignment.
        if (leftError < 1.5 || lines.maxOf { it.width } - lines.minOf { it.width } < block.width * .08f) return TextAlignment.START
        return when {
            centerError < leftError * .6 && centerError < rightError * .6 -> TextAlignment.CENTER
            rightError < leftError * .6 && rightError < centerError * .9 -> TextAlignment.END
            else -> TextAlignment.START
        }
    }
}
