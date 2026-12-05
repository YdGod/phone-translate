package com.screentranslator.app.overlay

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.icu.text.BreakIterator
import android.os.LocaleList
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/** Upright grapheme cells: top to bottom, with successive columns to the left.
 * No letter or ideograph is rotated or stretched. Metadata keeps the original text,
 * while punctuation may use a font-supported vertical presentation form.
 */
internal class VerticalTextLayout private constructor(
    val text: String,
    val glyphs: List<Glyph>,
    val columnCount: Int,
    val inkBounds: RectF,
    val layout: StaticLayout,
) {
    data class Glyph(
        val source: String,
        val displayed: String,
        val column: Int,
        val row: Int,
        val x: Float,
        val y: Float,
        val inkBounds: RectF,
        val layout: StaticLayout,
    )

    fun draw(canvas: Canvas) {
        glyphs.forEach { glyph ->
            val checkpoint = canvas.save()
            canvas.translate(glyph.x, glyph.y)
            glyph.layout.draw(canvas)
            canvas.restoreToCount(checkpoint)
        }
    }

    companion object {
        private data class Token(val source: String, val newline: Boolean = false)
        private data class Measured(val source: String, val display: String, val layout: StaticLayout, val ink: RectF)
        private data class Attempt(val glyphs: List<Glyph>, val columns: Int, val ink: RectF, val fits: Boolean, val paint: TextPaint)
        private const val DEFAULT_MIN_GLYPH_HEIGHT = 9f
        private const val PIXEL_PADDING = 1f
        private val upperRightPunctuation = setOf("。", "、", "，", ",", ".", "｡", "､")
        private val opening = setOf("（", "(", "「", "『", "【", "〔", "［", "[", "｛", "{")
        private val closing = setOf("）", ")", "」", "』", "】", "〕", "］", "]", "｝", "}", "。", "、", "，", ",", ".", "!", "！", "?", "？", "!!", "！！", "!?", "！？")
        private val verticalForms = mapOf(
            "（" to "︵", "(" to "︵", "）" to "︶", ")" to "︶",
            "「" to "﹁", "」" to "﹂", "『" to "﹃", "』" to "﹄",
            "【" to "︻", "】" to "︼", "〔" to "︹", "〕" to "︺",
            "［" to "﹇", "[" to "﹇", "］" to "﹈", "]" to "﹈",
            "｛" to "︷", "{" to "︷", "｝" to "︸", "}" to "︸",
            "—" to "︱", "―" to "︱", "ー" to "︱", "…" to "︙", "..." to "︙"
        )

        fun supports(text: String, targetLanguageTag: String): Boolean {
            val language = Locale.forLanguageTag(targetLanguageTag).language
            if (language.isNotEmpty() && language !in setOf("zh", "ja", "ko")) return false
            return text.codePoints().anyMatch { codePoint ->
                Character.UnicodeScript.of(codePoint) in setOf(Character.UnicodeScript.HAN,
                    Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA, Character.UnicodeScript.HANGUL)
            }
        }

        fun fit(text: String, width: Float, height: Float, color: Int,
            sourceGlyphHeight: Float, targetLanguageTag: String,
            minimumGlyphHeightPx: Float = maxOf(DEFAULT_MIN_GLYPH_HEIGHT, sourceGlyphHeight.takeIf { it.isFinite() && it > 0f }?.times(.75f) ?: 0f)): VerticalTextLayout? {
            require(width >= 1f && height >= 1f && width.isFinite() && height.isFinite())
            require(minimumGlyphHeightPx.isFinite() && minimumGlyphHeightPx > 0f)
            val tokens = tokenize(text)
            val profile = TextLayoutPolicy.profile(text, targetLanguageTag)
            val probe = paint(64f, color, profile)
            val reference = Rect()
            probe.getTextBounds(profile.calibrationText, 0, profile.calibrationText.length, reference)
            val referenceHeight = reference.height().takeIf { it > 0 }?.toFloat()
                ?: (probe.fontMetrics.descent - probe.fontMetrics.ascent).coerceAtLeast(1f)
            val desired = sourceGlyphHeight.takeIf { it.isFinite() && it > 0f } ?: minOf(width, height)
            val minimumSize = 64f * minimumGlyphHeightPx / referenceHeight
            val naturalSize = maxOf(64f * desired / referenceHeight, minimumSize)
            fun attempt(size: Float): Attempt = place(tokens, width, height, size, minimumSize, color, profile)
            var selected = attempt(naturalSize)
            if (!selected.fits) {
                // Raster bounds change by whole pixels, so feasibility is not perfectly
                // monotonic in font size. First find an actually visible fitting sample;
                // never treat an unchecked .05px layout as a successful fallback.
                var size = naturalSize
                var upper = naturalSize
                var feasible: Attempt? = null
                while (size > minimumSize && feasible == null) {
                    upper = size
                    size = maxOf(minimumSize, size * .82f)
                    attempt(size).takeIf { it.fits }?.let { feasible = it }
                }
                selected = feasible ?: return null
                val lower = size
                // Sample the narrow interval instead of a bisection that can eliminate
                // all useful sizes after one pixel-rounding fluctuation.
                for (step in 1..8) {
                    val candidate = attempt(lower + (upper - lower) * step / 9f)
                    if (candidate.fits && candidate.paint.textSize > selected.paint.textSize) selected = candidate
                }
            }
            if (!selected.fits || selected.glyphs.isEmpty() || selected.ink.isEmpty) return null
            // This compatibility layout exposes original Unicode content and base paint
            // to existing diagnostics. Rendering uses the upright glyph placements below.
            val metadata = StaticLayout.Builder.obtain(text, 0, text.length, selected.paint, width.toInt().coerceAtLeast(1))
                .setIncludePad(false).setUseLineSpacingFromFallbacks(true).build()
            return VerticalTextLayout(text, selected.glyphs, selected.columns, selected.ink, metadata)
        }

        private fun place(tokens: List<Token>, width: Float, height: Float, size: Float,
            minimumSize: Float, color: Int, profile: TextLayoutProfile): Attempt {
            val base = paint(size, color, profile)
            val nominalCell = maxOf(base.measureText("国"), size)
            fun displayed(source: String): String = verticalForms[source]?.takeIf(base::hasGlyph) ?: source
            fun compactGroup(display: String): Boolean = display.length > 1 &&
                display.all { it.code in 33..126 || it == '！' || it == '？' }
            val readableTokens = tokens.flatMap { token ->
                val display = displayed(token.source)
                val advance = if (compactGroup(display)) base.measureText(display) else 0f
                if (!token.newline && advance > nominalCell && size * nominalCell / advance < minimumSize) {
                    // A four-digit/Latin group must not silently bypass the paragraph's
                    // reading floor. Split eligible ASCII/full-width punctuation tokens
                    // into upright cells instead of drawing them at a hidden 2px size.
                    token.source.map { Token(it.toString()) }
                } else listOf(token)
            }
            val measured = mutableMapOf<String, Measured>()
            fun measure(token: Token): Measured = measured.getOrPut(token.source) {
                val display = displayed(token.source)
                val glyphPaint = paint(size, color, profile)
                if (compactGroup(display)) {
                    // Short Latin/digit/exclamation groups use genuine smaller glyphs in
                    // one upright cell (tate-chu-yoko), never horizontal scale distortion.
                    val advance = glyphPaint.measureText(display)
                    if (advance > nominalCell) glyphPaint.textSize =
                        (glyphPaint.textSize * nominalCell / advance).coerceAtLeast(minimumSize)
                }
                val layoutWidth = ceil(glyphPaint.measureText(display) + glyphPaint.textSize * 2).toInt().coerceAtLeast(1)
                val layout = StaticLayout.Builder.obtain(display, 0, display.length, glyphPaint, layoutWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false)
                    .setUseLineSpacingFromFallbacks(true).build()
                Measured(token.source, display, layout, TranslationTextFitter.measureInk(layout, fallbackToLayout = false))
            }
            // Font advances do not bound rendered CJK ink. Measure all distinct glyphs
            // first, then choose a cell that includes actual overhangs, vertical forms,
            // fallback fonts and a pixel of rasterization clearance on every side.
            readableTokens.filterNot { it.newline || it.source.isBlank() }.forEach { measure(it) }
            val measuredWidth = measured.values.maxOfOrNull { it.ink.width() } ?: 0f
            val measuredHeight = measured.values.maxOfOrNull { it.ink.height() } ?: 0f
            val cell = ceil(maxOf(nominalCell, measuredWidth, measuredHeight) + PIXEL_PADDING * 2)
            val rowPitch = cell * 1.06f
            val columnPitch = cell * 1.16f
            val rows = floor((height + rowPitch - cell) / rowPitch).toInt().coerceAtLeast(1)
            val glyphs = mutableListOf<Glyph>()
            var column = 0
            var row = 0
            var fits = cell <= width + .01f && cell <= height + .01f && measured.values.none { it.ink.isEmpty }
            val ink = RectF()
            readableTokens.forEachIndexed { index, token ->
                if (token.newline) { column++; row = 0; return@forEachIndexed }
                val next = readableTokens.getOrNull(index + 1)?.source
                if (row >= rows || (rows > 1 && row == rows - 1 &&
                        (token.source in opening || next in closing))) { column++; row = 0 }
                val cellLeft = width - cell - column * columnPitch
                val cellTop = row * rowPitch
                fits = fits && cellLeft >= -.01f && cellTop + cell <= height + .01f
                if (token.source.isNotBlank()) {
                    val glyph = measure(token)
                    val topRight = token.source in upperRightPunctuation
                    val x = if (topRight) cellLeft + cell - PIXEL_PADDING - glyph.ink.right
                        else cellLeft + (cell - glyph.ink.width()) / 2f - glyph.ink.left
                    val y = if (topRight) cellTop + PIXEL_PADDING - glyph.ink.top
                        else cellTop + (cell - glyph.ink.height()) / 2f - glyph.ink.top
                    val placedInk = RectF(glyph.ink).apply { offset(x, y) }
                    fits = fits && placedInk.left >= -.01f && placedInk.top >= -.01f &&
                        placedInk.right <= width + .01f && placedInk.bottom <= height + .01f
                    if (glyphs.isEmpty()) ink.set(placedInk) else ink.union(placedInk)
                    glyphs += Glyph(token.source, glyph.display, column, row, x, y, placedInk, glyph.layout)
                }
                row++
            }
            return Attempt(glyphs, if (readableTokens.isEmpty()) 0 else column + 1, ink, fits, base)
        }

        private fun paint(size: Float, color: Int, profile: TextLayoutProfile) =
            TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                this.color = color; textSize = size
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                textScaleX = 1f; letterSpacing = 0f
                textLocales = LocaleList(profile.locale)
            }

        private fun tokenize(text: String): List<Token> {
            val clusters = mutableListOf<String>()
            val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
            iterator.setText(text)
            var start = iterator.first()
            var end = iterator.next()
            while (end != BreakIterator.DONE) {
                clusters += text.substring(start, end); start = end; end = iterator.next()
            }
            val tokens = mutableListOf<Token>()
            var index = 0
            while (index < clusters.size) {
                val cluster = clusters[index]
                if (cluster == "\r\n" || cluster == "\n" || cluster == "\r") {
                    tokens += Token(cluster, newline = true); index++; continue
                }
                if (cluster == "." && clusters.getOrNull(index + 1) == "." && clusters.getOrNull(index + 2) == ".") {
                    tokens += Token("..."); index += 3; continue
                }
                val isLatin = cluster.length == 1 && (cluster[0] in 'A'..'Z' || cluster[0] in 'a'..'z' || cluster[0] in '0'..'9')
                if (isLatin) {
                    var next = index + 1
                    while (next < clusters.size && clusters[next].length == 1 && clusters[next][0].let {
                        it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' }) next++
                    if (next - index in 2..4) tokens += Token(clusters.subList(index, next).joinToString(""))
                    else for (at in index until next) tokens += Token(clusters[at])
                    index = next; continue
                }
                if (cluster in setOf("!", "?", "！", "？") && clusters.getOrNull(index + 1) in setOf("!", "?", "！", "？")) {
                    tokens += Token(cluster + clusters[index + 1]); index += 2; continue
                }
                tokens += Token(cluster); index++
            }
            return tokens
        }
    }
}
