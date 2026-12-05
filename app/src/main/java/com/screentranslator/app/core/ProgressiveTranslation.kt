package com.screentranslator.app.core

import java.text.Normalizer
import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Session-only memory. Neighbours distinguish ambiguous labels in different contexts. */
class TranslationMemory(private val capacity: Int = 512) {
    internal data class Key(val before: String, val text: String, val after: String)
    private val values = LinkedHashMap<Key, String>(64, .75f, true)
    private var characters = 0

    internal fun get(key: Key): String? = values[key]
    internal fun put(key: Key, value: String) {
        values.remove(key)?.let { characters -= weight(key, it) }
        values[key] = value
        characters += weight(key, value)
        while (values.size > capacity || characters > 300_000) {
            val oldest = values.entries.iterator().next()
            characters -= weight(oldest.key, oldest.value)
            values.remove(oldest.key)
        }
    }
    fun clear() { values.clear(); characters = 0 }
    private fun weight(key: Key, value: String) = key.before.length + key.text.length + key.after.length + value.length
}

data class TranslationProgress(
    val blocks: List<ScreenText>,
    val ocrComplete: Boolean,
    val complete: Boolean,
    val firstResultMs: Long?,
    val ocrMs: Long?,
    val requestWaitMs: Long,
    val elapsedMs: Long,
)

/** All page state lives in this event loop. Producers never mutate it from an IO thread. */
class ProgressiveTranslation(
    private val memory: TranslationMemory,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private data class Entry(val id: Int, var block: ScreenText, var translation: String? = null,
        var cachedContext: TranslationMemory.Key? = null, var translatedContext: TranslationMemory.Key? = null)
    private data class Work(val ids: List<Int>, val source: String, val key: TranslationMemory.Key)
    private sealed interface Event {
        data class Ocr(val blocks: List<ScreenText>, val complete: Boolean) : Event
        data class Batch(val request: Int, val work: List<Work>, val values: Map<Int, String>) : Event
        data class Translated(val request: Int, val work: List<Work>, val values: List<String>, val duration: Long) : Event
        data class Failed(val error: Exception, val request: Int? = null) : Event
    }

    suspend fun run(
        recognize: suspend (suspend (List<ScreenText>) -> Unit) -> List<ScreenText>,
        translate: suspend (List<String>, suspend (Map<Int, String>) -> Unit) -> List<String>,
        onProgress: (TranslationProgress) -> Unit,
    ): TranslationProgress = coroutineScope {
        val started = nowMs()
        val events = Channel<Event>(Channel.BUFFERED)
        val history = mutableListOf<Entry>()
        var current = emptyList<Entry>()
        val attempted = mutableSetOf<Int>()
        var ocrDone = false
        var ocrDuration: Long? = null
        var firstResult: Long? = null
        var requestWait = 0L
        var working = false
        var requestSequence = 0
        var activeRequest: Int? = null
        var activeIds = emptySet<Int>()
        var activeStarted = 0L
        var worker: Job? = null
        val producer = launch {
            try {
                val final = recognize { events.send(Event.Ocr(it.toList(), false)) }
                events.send(Event.Ocr(final.toList(), true))
            } catch (cancelled: CancellationException) {
                // A recognizer may cancel its own Task without cancelling this scope.
                // Wake the event loop in that case rather than leaving it waiting forever.
                if (currentCoroutineContext().isActive) events.send(Event.Failed(cancelled))
                throw cancelled
            }
            catch (error: Exception) { events.send(Event.Failed(error)) }
        }

        fun keyAt(index: Int): TranslationMemory.Key = TranslationMemory.Key(
            current.getOrNull(index - 1)?.block?.text?.let(::normalize).orEmpty(),
            normalize(current[index].block.text),
            current.getOrNull(index + 1)?.block?.text?.let(::normalize).orEmpty(),
        )

        fun update(blocks: List<ScreenText>) {
            require(blocks.size <= 200 && blocks.sumOf { it.text.length.toLong() } <= 40_000 &&
                blocks.none { it.text.length > 6000 }) { "当前画面文字过多，请缩小翻译区域后重试。" }
            val used = mutableSetOf<Int>()
            current = blocks.map { block ->
                // A more complete paragraph gets a new identity. A repeated model reading
                // of the same text/region reuses its in-flight or completed translation.
                val entry = history.firstOrNull { it.id !in used &&
                    normalize(it.block.text) == normalize(block.text) && OcrSelection.overlaps(it.block, block) }
                    ?: Entry(history.size, block).also { history += it }
                used += entry.id
                entry.block = block
                entry
            }
            current.forEachIndexed { index, entry ->
                val context = keyAt(index)
                if (entry.cachedContext != null && entry.cachedContext != context) {
                    // A temporary first-pass cache hit is provisional. New neighbouring
                    // source text must not lock an ambiguous word to the previous page.
                    entry.translation = null
                    entry.cachedContext = null
                    entry.translatedContext = null
                }
                if (entry.translation == null && entry.id !in attempted) {
                    memory.get(context)?.let {
                        entry.translation = it; entry.cachedContext = context; entry.translatedContext = context
                    }
                }
            }
        }

        fun apply(work: List<Work>, values: Map<Int, String>) {
            values.forEach { (index, value) ->
                require(index in work.indices && value.isNotBlank()) { "翻译结果格式不完整，请重试" }
                val item = work[index]
                // Retain results for this page's identities. Retired guesses stay hidden,
                // and provisional OCR context is never written to cross-page memory.
                item.ids.forEach { history[it].translation = value; history[it].translatedContext = item.key }
            }
        }

        fun startWork() {
            if (working) return
            val pending = current.withIndex().filter { it.value.translation == null && it.value.id !in attempted }
            if (pending.isEmpty()) return
            val work = pending.groupBy { keyAt(it.index) }.map { (key, entries) ->
                Work(entries.map { it.value.id }, entries.first().value.block.text, key)
            }
            work.flatMap { it.ids }.forEach { attempted += it }
            working = true
            val requestId = ++requestSequence
            activeRequest = requestId
            activeIds = work.flatMap { it.ids }.toSet()
            activeStarted = nowMs()
            val requestStarted = activeStarted
            worker = launch {
                try {
                    val output = translate(work.map { it.source }) { values ->
                        events.send(Event.Batch(requestId, work, values.toMap()))
                    }
                    check(output.size == work.size) { "译文数量与原文不一致，请重试" }
                    events.send(Event.Translated(requestId, work, output, nowMs() - requestStarted))
                } catch (cancelled: CancellationException) {
                    if (currentCoroutineContext().isActive) events.send(Event.Failed(cancelled, requestId))
                    throw cancelled
                }
                catch (error: Exception) { events.send(Event.Failed(error, requestId)) }
            }
        }

        fun progress(): TranslationProgress {
            val blocks = current.map { it.block.copy(translated = it.translation.orEmpty()) }
            val elapsed = nowMs() - started
            if (firstResult == null && blocks.any { it.translated.isNotBlank() }) firstResult = elapsed
            return TranslationProgress(blocks, ocrDone, ocrDone && !working && blocks.all { it.translated.isNotBlank() },
                firstResult, ocrDuration, requestWait + (if (working) nowMs() - activeStarted else 0L), elapsed)
        }

        try {
            while (true) {
                ensureActive()
                when (val event = events.receive()) {
                    is Event.Ocr -> {
                        update(event.blocks)
                        if (event.complete) { ocrDone = true; ocrDuration = nowMs() - started }
                        if (working && current.none { it.id in activeIds }) {
                            // If every requested guess was superseded, let the corrected
                            // text start immediately instead of waiting for an obsolete API call.
                            worker?.cancel()
                            requestWait += nowMs() - activeStarted
                            attempted.removeAll(activeIds)
                            activeRequest = null
                            activeIds = emptySet()
                            working = false
                        }
                    }
                    is Event.Batch -> {
                        if (event.request != activeRequest) continue
                        apply(event.work, event.values)
                    }
                    is Event.Translated -> {
                        if (event.request != activeRequest) continue
                        apply(event.work, event.values.withIndex().associate { it.index to it.value })
                        requestWait += event.duration
                        working = false
                        activeRequest = null
                        activeIds = emptySet()
                    }
                    is Event.Failed -> {
                        if (event.request != null && event.request != activeRequest) continue
                        throw event.error
                    }
                }
                startWork()
                ensureActive()
                val state = progress()
                onProgress(state)
                if (state.complete) {
                    current.forEachIndexed { index, entry ->
                        val finalContext = keyAt(index)
                        // Do not label an early translation with neighbours not yet recognized.
                        if (entry.translatedContext == finalContext) memory.put(finalContext, entry.translation!!)
                    }
                    return@coroutineScope state
                }
            }
            @Suppress("UNREACHABLE_CODE") error("Unreachable")
        } finally {
            producer.cancel()
            worker?.cancel()
            events.cancel()
        }
    }

    companion object {
        private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFC).trim()
    }
}
