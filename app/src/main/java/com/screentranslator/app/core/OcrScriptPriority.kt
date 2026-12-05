package com.screentranslator.app.core

import java.text.Normalizer

/** Session-only ordering based on the latest reliable page, not a language declaration.
 * Every order retains every recognizer. Only complete pages of deduplicated source text
 * should be observed; translated text and cancelled/partially failed pages are not evidence.
 */
internal class OcrScriptPriority {
    data class Evidence(val sourceText: String, val confidence: Float)

    private val scores = SCRIPTS.associateWith { 0.0 }.toMutableMap()
    private var preferred = "latin"
    private var emptyPages = 0

    fun orderedScripts(): List<String> = listOf(preferred) + SCRIPTS.filter { it != preferred }
        .sortedByDescending { scores.getValue(it) }

    fun observe(evidence: List<Evidence>) {
        val reliable = evidence.filter { it.confidence.isFinite() && it.confidence >= MIN_CONFIDENCE }
            .map { Counts.from(it) }
        val kana = reliable.sumOf { it.kana }
        val han = reliable.sumOf { it.han }
        // Han alone cannot distinguish Chinese from Japanese. Enough kana in the page
        // supplies context for Han-only dialogue, without one tiny label taking over.
        val japaneseContext = kana >= 3 && kana.toDouble() / (kana + han).coerceAtLeast(1) >= .08
        val page = SCRIPTS.associateWith { 0.0 }.toMutableMap()
        for (block in reliable) {
            val total = block.latin + block.han + block.kana + block.hangul
            if (total < 3) continue
            // Weight readable body text, rather than counting blocks/menu buttons equally.
            // A single enormous OCR region cannot dominate all subsequent pages.
            val scale = minOf(160.0, total.toDouble()) / total * block.confidence *
                (if (total < 5) .25 else 1.0)
            page["latin"] = page.getValue("latin") + block.latin * scale
            page["korean"] = page.getValue("korean") + block.hangul * scale
            page["japanese"] = page.getValue("japanese") +
                (block.kana + if (japaneseContext || block.kana >= 2) block.han else 0) * scale
            page["chinese"] = page.getValue("chinese") +
                (if (!japaneseContext && block.kana < 2) block.han else 0) * scale
        }
        val total = page.values.sum()
        // A ten-character dialogue at .65 confidence is already useful evidence.
        // Several tiny buttons must not add up to a fabricated body-language signal.
        val hasBodyText = reliable.any { it.latin + it.han + it.kana + it.hangul >= 8 }
        if (total < 6.0 || !hasBodyText) {
            emptyPages++
            if (emptyPages >= 3) {
                preferred = "latin"
                for (script in SCRIPTS) scores[script] = 0.0
            }
            return
        }
        emptyPages = 0
        // Replace history rather than accumulating it: switching to a clearly different
        // article or app must take one completed page, regardless of prior reading time.
        for (script in SCRIPTS) scores[script] = page.getValue(script) / total
        val challenger = SCRIPTS.maxBy { scores.getValue(it) }
        val leader = scores.getValue(challenger)
        val runnerUp = SCRIPTS.filter { it != challenger }.maxOf { scores.getValue(it) }
        val clearlyDominant = leader >= .60 && leader - runnerUp >= .20 - 1e-9
        // Keep an incumbent on ambiguous mixed pages only while it is still relevant.
        // If English disappears on a mixed Japanese/Korean page, do not keep English first.
        val previousNoLongerRelevant = scores.getValue(preferred) < .15 && leader >= .35
        if (clearlyDominant || previousNoLongerRelevant) preferred = challenger
    }

    private data class Counts(val latin: Int, val han: Int, val kana: Int, val hangul: Int, val confidence: Float) {
        companion object {
            fun from(evidence: Evidence): Counts {
                var latin = 0
                var han = 0
                var kana = 0
                var hangul = 0
                val text = stripAddresses(Normalizer.normalize(evidence.sourceText, Normalizer.Form.NFC))
                text.codePoints().forEach { point ->
                    if (Character.isLetter(point)) when (Character.UnicodeScript.of(point)) {
                        Character.UnicodeScript.LATIN -> latin++
                        Character.UnicodeScript.HAN -> han++
                        Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
                        Character.UnicodeScript.HANGUL -> hangul++
                        else -> Unit
                    }
                }
                return Counts(latin, han, kana, hangul, evidence.confidence.coerceIn(0f, 1f))
            }
        }
    }

    companion object {
        val SCRIPTS = listOf("latin", "chinese", "japanese", "korean")
        const val MIN_CONFIDENCE = .65f

        // Addresses describe browser chrome and contact details, not the writing system
        // of the article. Remove only address spans, retaining prose in the same OCR block.
        private val schemeAddress = Regex("""(?i)\b(?:https?|ftp)://[^\s<>「」『』“”\"（）()，。！？、]+""")
        private val emailAddress = Regex("""(?i)[a-z0-9._%+\-]+@[a-z0-9.-]+\.[a-z]{2,63}""")
        private val domainAddress = Regex(
            """(?i)(?<![a-z0-9_\-])(?:[a-z0-9](?:[a-z0-9\-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}(?::\d{1,5})?(?:[/#?][^\s<>「」『』“”\"（）()，。！？、]*)?""")

        private fun stripAddresses(text: String): String = domainAddress.replace(
            emailAddress.replace(schemeAddress.replace(text, " "), " "), " ")
    }
}
