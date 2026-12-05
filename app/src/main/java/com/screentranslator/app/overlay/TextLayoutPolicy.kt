package com.screentranslator.app.overlay

import android.graphics.text.LineBreakConfig
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.TextDirectionHeuristic
import android.text.TextDirectionHeuristics
import android.text.style.AlignmentSpan
import com.screentranslator.app.core.TextAlignment
import java.text.Normalizer
import java.util.Locale

/** Language metadata controls shaping; it never rewrites the translated Unicode text. */
internal data class TextLayoutProfile(
    val locale: Locale,
    val direction: TextDirectionHeuristic,
    val calibrationText: String,
    val lineBreakConfig: LineBreakConfig,
    val hyphenation: Int
) {
    /** START/END are physical OCR sides, independent of the target paragraph direction. */
    fun alignmentFor(text: CharSequence, start: Int, end: Int, alignment: TextAlignment): Layout.Alignment {
        val rtl = direction.isRtl(text, start, end - start)
        return when (alignment) {
            TextAlignment.CENTER -> Layout.Alignment.ALIGN_CENTER
            TextAlignment.START -> if (rtl) Layout.Alignment.ALIGN_OPPOSITE else Layout.Alignment.ALIGN_NORMAL
            TextAlignment.END -> if (rtl) Layout.Alignment.ALIGN_NORMAL else Layout.Alignment.ALIGN_OPPOSITE
        }
    }

    fun alignedText(text: String, alignment: TextAlignment): CharSequence {
        if (!text.contains('\n')) return text
        // With an unknown target locale, each hard paragraph can have its own base direction.
        // A paragraph span keeps a later Arabic/English paragraph on the same physical side.
        val styled = SpannableString(text)
        var start = 0
        while (start < text.length) {
            val newline = text.indexOf('\n', start)
            val end = if (newline < 0) text.length else newline + 1
            styled.setSpan(AlignmentSpan.Standard(alignmentFor(text, start, end, alignment)),
                start, end, Spanned.SPAN_PARAGRAPH)
            start = end
        }
        return styled
    }
}

internal object TextLayoutPolicy {
    private val scriptByLanguage = mapOf(
        "zh" to Character.UnicodeScript.HAN, "ja" to Character.UnicodeScript.HIRAGANA,
        "ko" to Character.UnicodeScript.HANGUL, "th" to Character.UnicodeScript.THAI,
        "hi" to Character.UnicodeScript.DEVANAGARI, "ar" to Character.UnicodeScript.ARABIC,
        "fa" to Character.UnicodeScript.ARABIC, "he" to Character.UnicodeScript.HEBREW,
        "iw" to Character.UnicodeScript.HEBREW, "ru" to Character.UnicodeScript.CYRILLIC,
        "uk" to Character.UnicodeScript.CYRILLIC, "el" to Character.UnicodeScript.GREEK,
        "en" to Character.UnicodeScript.LATIN, "fr" to Character.UnicodeScript.LATIN,
        "de" to Character.UnicodeScript.LATIN, "es" to Character.UnicodeScript.LATIN,
        "it" to Character.UnicodeScript.LATIN, "pt" to Character.UnicodeScript.LATIN,
        "nl" to Character.UnicodeScript.LATIN, "sv" to Character.UnicodeScript.LATIN,
        "pl" to Character.UnicodeScript.LATIN, "tr" to Character.UnicodeScript.LATIN,
        "vi" to Character.UnicodeScript.LATIN, "id" to Character.UnicodeScript.LATIN
    )
    private val rtlLanguages = setOf("ar", "fa", "he", "iw")
    private val wordHyphenationLanguages = setOf("en", "fr", "de", "es", "it", "pt", "nl", "sv", "pl", "ru", "uk", "el")
    private val identifier = Regex("(?:https?://|www\\.|\\S+@\\S+|\\b[A-Za-z][A-Za-z0-9]*[_/][A-Za-z0-9_/]+)")

    fun profile(text: String, targetLanguageTag: String): TextLayoutProfile {
        val specified = runCatching { Locale.Builder().setLanguageTag(targetLanguageTag).build() }.getOrNull()
        val knownLocale = specified?.takeIf { it.language in scriptByLanguage }
        val letters = text.codePoints().toArray().filter(Character::isLetter)
        val counts = letters.groupingBy { Character.UnicodeScript.of(it) }.eachCount()
        val preferred = knownLocale?.let { scriptByLanguage[it.language] }
        val primary = when {
            preferred != null && counts.containsKey(preferred) -> preferred
            knownLocale?.language == "ja" && counts.keys.any(::isCjk) -> Character.UnicodeScript.HIRAGANA
            else -> counts.maxByOrNull { it.value }?.key ?: preferred ?: Character.UnicodeScript.LATIN
        }
        val locale = knownLocale ?: localeFor(primary)
        val direction = when {
            knownLocale == null -> TextDirectionHeuristics.FIRSTSTRONG_LTR
            knownLocale.language in rtlLanguages -> TextDirectionHeuristics.RTL
            else -> TextDirectionHeuristics.LTR
        }
        val cjk = locale.language in setOf("zh", "ja", "ko")
        val breakConfig = LineBreakConfig.Builder()
            .setLineBreakStyle(if (cjk) LineBreakConfig.LINE_BREAK_STYLE_STRICT else LineBreakConfig.LINE_BREAK_STYLE_NORMAL)
            .setLineBreakWordStyle(if (locale.language in setOf("ja", "ko"))
                LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE else LineBreakConfig.LINE_BREAK_WORD_STYLE_NONE)
            .build()
        val hyphenation = if (locale.language in wordHyphenationLanguages && !identifier.containsMatchIn(text))
            Layout.HYPHENATION_FREQUENCY_NORMAL else Layout.HYPHENATION_FREQUENCY_NONE
        return TextLayoutProfile(locale, direction, referenceText(text, primary), breakConfig, hyphenation)
    }

    private fun isCjk(script: Character.UnicodeScript) = script in setOf(
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA)

    private fun referenceText(text: String, script: Character.UnicodeScript): String = when (script) {
        // Stable cap/x-height/descender samples prevent two labels in the same script
        // changing font size just because one happens to contain a descender or accent.
        Character.UnicodeScript.LATIN -> "Hxgp"
        Character.UnicodeScript.CYRILLIC -> "Ндру"
        Character.UnicodeScript.GREEK -> "Ηφρ"
        // A sparse glyph such as 一 must not make an entire Chinese label use a giant font.
        Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> "国田あ"
        Character.UnicodeScript.HANGUL -> "한글국"
        // A common upper vowel provides normal Thai headroom. Combining both the
        // tallest upper and lower marks here made every ordinary Thai label too small.
        Character.UnicodeScript.THAI -> "กขิ"
        Character.UnicodeScript.DEVANAGARI -> "हिन्दी"
        Character.UnicodeScript.ARABIC -> "العربية"
        Character.UnicodeScript.HEBREW -> "אבגמך"
        else -> {
            // Decomposition is only for calibration: the actual text keeps every combining
            // mark, joiner and emoji. One accent/emoji must not shrink the surrounding body.
            val decomposed = Normalizer.normalize(text, Normalizer.Form.NFD)
            buildString {
                decomposed.codePoints().forEach { codePoint ->
                    if (Character.isLetter(codePoint) && Character.UnicodeScript.of(codePoint) == script) appendCodePoint(codePoint)
                }
            }.ifBlank { "0" }
        }
    }

    private fun localeFor(script: Character.UnicodeScript): Locale = Locale.forLanguageTag(when (script) {
        Character.UnicodeScript.HAN -> "zh-Hans"
        Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> "ja"
        Character.UnicodeScript.HANGUL -> "ko"
        Character.UnicodeScript.THAI -> "th"
        Character.UnicodeScript.DEVANAGARI -> "hi"
        Character.UnicodeScript.ARABIC -> "ar"
        Character.UnicodeScript.HEBREW -> "he"
        Character.UnicodeScript.CYRILLIC -> "ru"
        Character.UnicodeScript.GREEK -> "el"
        else -> "en"
    })
}
