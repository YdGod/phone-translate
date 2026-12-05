package com.screentranslator.app.core

import java.text.Normalizer

/** Keep status counts and overlay suppression on the same definition of changed text. */
object TranslationTextPolicy {
    private val whitespace = Regex("\\s+")

    fun isUnchanged(block: ScreenText): Boolean = block.translated.isNotBlank() &&
        normalize(block.translated) == normalize(block.text)

    fun needsOverlay(block: ScreenText): Boolean =
        block.translated.isNotBlank() && !isUnchanged(block)

    // Canonically equivalent accents/Jamo are the same visible text. Do not use NFKC:
    // it would also erase meaningful full-width, circled and other compatibility forms.
    private fun normalize(text: String) = Normalizer.normalize(text, Normalizer.Form.NFC)
        .trim().replace(whitespace, " ")
}

data class TranslationResultSummary(
    val recognized: Int,
    val changed: Int,
    val unchanged: Int,
    val missing: Int,
) {
    fun status(): String = when {
        recognized == 0 -> "未识别到文字"
        unchanged == recognized -> "识别 $recognized 个区域 · 译文与原文相同，已保留原文 · 点小球查看全文"
        else -> "识别 $recognized 个区域 · 译文有变化 $changed · 原样保留 $unchanged" +
            (if (missing > 0) " · 未返回译文 $missing" else "") + " · 点小球查看全文"
    }

    companion object {
        fun from(blocks: List<ScreenText>) = TranslationResultSummary(
            recognized = blocks.size,
            changed = blocks.count(TranslationTextPolicy::needsOverlay),
            unchanged = blocks.count(TranslationTextPolicy::isUnchanged),
            missing = blocks.count { it.translated.isBlank() },
        )
    }
}
