package com.screentranslator.app.data

import android.content.Context
import android.icu.text.Transliterator
import com.google.mlkit.nl.languageid.LanguageIdentification
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

internal class OfflineTranslationClient(context: Context) {
    private val firefox = FirefoxTranslator(context)
    private val model = HunyuanModel(context)
    private val nativeSession = Mutex()

    fun close() = firefox.close()

    suspend fun translate(mode: TranslationMode, target: String, texts: List<String>, sourceScript: String = "auto",
                          onBatch: suspend (Map<Int, String>) -> Unit): List<String> {
        return when (mode) {
            TranslationMode.FIREFOX -> translateFirefox(target, texts, sourceScript, onBatch)
            TranslationMode.HUNYUAN -> translateHunyuan(target, texts, onBatch)
            TranslationMode.AI -> error("AI translation uses its own client.")
        }
    }

    private suspend fun translateFirefox(target: String, texts: List<String>, sourceScript: String,
                                        onBatch: suspend (Map<Int, String>) -> Unit): List<String> {
        if (!TranslationMode.FIREFOX.supportsTarget(target)) throw TranslationApiException("轻量离线支持译为中文，请切换目标语言。")
        val traditional = target == "zh-Hant"
        val converter = if (traditional) Transliterator.getInstance("Simplified-Traditional")
            else Transliterator.getInstance("Traditional-Simplified")
        if (sourceScript == "english" || sourceScript == "japanese") {
            val source = if (sourceScript == "english") "en" else "ja"
            return translateBlocks(texts, onBatch) { converter.transliterate(firefox.translate(source, it)) }
        }
        val identifier = LanguageIdentification.getClient()
        val japaneseContext = texts.any(::hasKana)
        try {
            return translateBlocks(texts, onBatch) { text ->
                val hasHan = text.codePoints().anyMatch { script(it) == Character.UnicodeScript.HAN }
                when {
                    sourceScript == "chinese" -> converter.transliterate(text)
                    sourceScript == "korean" -> text
                    hasKana(text) || (japaneseContext && hasHan && text.codePoints().filter(Character::isLetter)
                        .allMatch { script(it) == Character.UnicodeScript.HAN }) ->
                        converter.transliterate(firefox.translate("ja", text))
                    hasHan -> converter.transliterate(text)
                    text.codePoints().anyMatch { script(it) == Character.UnicodeScript.LATIN } -> {
                        val language = identifier.identifyLanguage(text).await()
                        if (language == "en" || language == "und") converter.transliterate(firefox.translate("en", text))
                        else text
                    }
                    else -> text
                }
            }
        } finally { identifier.close() }
    }

    private suspend fun translateHunyuan(target: String, texts: List<String>, onBatch: suspend (Map<Int, String>) -> Unit): List<String> =
        withHunyuanTranslator(target) { translateBlocks(texts, onBatch, it) }

    /** Keeps the mapped model alive for the caller's translation session. */
    suspend fun <T> withHunyuanTranslator(target: String, use: suspend (suspend (String) -> String) -> T): T =
        withContext(Dispatchers.Default) {
            if (!TranslationMode.HUNYUAN.supportsTarget(target)) throw TranslationApiException("混元离线暂不支持该目标语言。")
            if (!model.installed) throw TranslationApiException("请在「服务」下载或导入混元模型。")
            if (!HunyuanModel.supportedDevice || !HunyuanNative.available) {
                throw TranslationApiException("此设备无法启动混元离线，请使用轻量离线。")
            }
            val language = when (target) {
                "zh-Hans" -> "中文"
                "zh-Hant" -> "繁体中文"
                else -> Locale.forLanguageTag(target).getDisplayLanguage(Locale.SIMPLIFIED_CHINESE)
            }
            nativeSession.withLock {
                val handle = HunyuanNative.open(model.file.absolutePath, Runtime.getRuntime().availableProcessors())
                check(handle != 0L)
                try {
                    use { text ->
                        val chunks = textChunks(text)
                        chunks.map { chunk ->
                            currentCoroutineContext().ensureActive()
                            val instruction = "将以下文本翻译成${language}，只输出纯文本译文。需要换行时直接换行，不使用 HTML 标签或实体。\n\n$chunk"
                            val output = HunyuanNative.translate(handle, instruction.toByteArray()).toString(Charsets.UTF_8)
                            AiTranslationText.plainText(output).trim()
                                .ifBlank { throw TranslationApiException("混元未返回译文，请重试。") }
                        }.joinToString("\n")
                    }
                } finally { HunyuanNative.close(handle) }
            }
        }

    private suspend fun translateBlocks(texts: List<String>, onBatch: suspend (Map<Int, String>) -> Unit,
                                        translate: suspend (String) -> String): List<String> = texts.mapIndexed { index, text ->
        currentCoroutineContext().ensureActive()
        if (text.isBlank()) return@mapIndexed text
        val result = if (text.codePoints().noneMatch(Character::isLetter)) text else translate(text)
        onBatch(mapOf(index to result))
        result
    }

    private fun textChunks(text: String): List<String> {
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            var end = minOf(start + 480, text.length)
            if (end < text.length) {
                val breakAt = text.lastIndexOfAny(charArrayOf('\n', '。', '！', '？', '.', '!', '?'), end - 1)
                if (breakAt >= start + 240) end = breakAt + 1
                else if (text[end - 1].isHighSurrogate()) end--
            }
            chunks += text.substring(start, end)
            start = end
        }
        return chunks.filter(String::isNotBlank)
    }

    private fun hasKana(text: String): Boolean = text.codePoints().anyMatch {
        script(it) == Character.UnicodeScript.HIRAGANA || script(it) == Character.UnicodeScript.KATAKANA
    }

    private fun script(codePoint: Int) = Character.UnicodeScript.of(codePoint)
}
