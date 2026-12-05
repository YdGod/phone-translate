package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import com.screentranslator.app.core.OcrEngine
import com.screentranslator.app.core.MangaOcrRecognizer
import com.screentranslator.app.core.OcrScriptPriority
import com.screentranslator.app.core.ProgressiveTranslation
import com.screentranslator.app.core.TranslationMemory
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Real bundled OCR with an explicitly fake, local translation; never calls a paid API. */
object ProgressiveOcrChecks {
    fun run(instrumentation: Instrumentation) {
        val status = Bundle()
        try {
            runBlocking {
                val report = JSONObject().put("translation", "local stub, not real API latency")
                val cases = JSONArray()
                val privateAssets = listOf("japanese-manga.png", "japanese-image-search.png")
                val packagedAssets = instrumentation.context.assets.list("").orEmpty()
                val samples = privateAssets.filter { it in packagedAssets }.ifEmpty {
                    listOf("fullcolor-benchmark/ja-pepper-e03-p05.jpg")
                }
                for (asset in samples) {
                    val bitmap = instrumentation.context.assets.open(asset).use(BitmapFactory::decodeStream)
                    val engine = OcrEngine(mangaOcr = MangaOcrRecognizer(instrumentation.targetContext))
                    try {
                        val baseline = engine.recognize(bitmap, "auto", "full")
                        check(baseline.isNotEmpty())
                        repeat(2) { round ->
                            var callbacks = 0
                            var earlyResult = false
                            val states = JSONArray()
                            val result = ProgressiveTranslation(TranslationMemory(), SystemClock::elapsedRealtime).run(
                                recognize = { emit -> engine.recognizeProgressively(bitmap, "full", onProgress = emit) },
                                translate = { texts, emit ->
                                    delay(20) // Yield to native OCR; this is not a network benchmark.
                                    val output = texts.map { "测试译文：$it" }
                                    emit(output.withIndex().associate { it.index to it.value })
                                    output
                                },
                            ) { progress ->
                                callbacks++
                                if (!progress.ocrComplete && progress.blocks.any { it.translated.isNotBlank() }) earlyResult = true
                                states.put(JSONObject().put("elapsedMs", progress.elapsedMs)
                                    .put("ocrComplete", progress.ocrComplete).put("blocks", progress.blocks.size)
                                    .put("translated", progress.blocks.count { it.translated.isNotBlank() }))
                            }
                            check(result.blocks.map { it.copy(translated = "") } == baseline) {
                                "Progressive final OCR differs from full merge for $asset round $round"
                            }
                            check(result.complete && result.blocks.all { it.translated.isNotBlank() })
                            cases.put(JSONObject().put("asset", asset).put("round", round)
                                .put("order", JSONArray(engine.lastScriptOrder)).put("callbacks", callbacks)
                                .put("earlyResult", earlyResult).put("firstResultMs", result.firstResultMs)
                                .put("ocrMs", result.ocrMs).put("totalMs", result.elapsedMs).put("states", states))
                            instrumentation.sendStatus(0, Bundle().apply {
                                putString("progress", "$asset round $round: ${result.blocks.size} blocks, early=$earlyResult")
                            })
                        }
                        val autoOrder = engine.lastScriptOrder
                        for (script in OcrScriptPriority.SCRIPTS) {
                            val passes = mutableListOf<String>()
                            var mangaAttempts = 0
                            engine.enhancementTrace = { pass, _ -> passes += pass }
                            engine.mangaTrace = { _, _, _ -> mangaAttempts++ }
                            val fixed = engine.recognizeProgressively(bitmap, "full", script) {}
                            check(engine.lastScriptOrder == listOf(script))
                            check(passes.filter { it.startsWith("base/") } == listOf("base/$script"))
                            check(passes.all { it.removePrefix("base/").removePrefix("discovery/").substringBefore('/') == script }) {
                                "$script used unexpected OCR passes: $passes"
                            }
                            check(script == "japanese" || mangaAttempts == 0)
                            if (script == "japanese") check(fixed.isNotEmpty())
                        }
                        engine.enhancementTrace = null
                        engine.mangaTrace = null
                        check(engine.recognizeProgressively(bitmap, "full") {} == baseline)
                        check(engine.lastScriptOrder == autoOrder) { "Fixed scripts changed the automatic order" }
                    } finally { engine.close(); bitmap.recycle() }
                }
                report.put("cases", cases)
                File(instrumentation.targetContext.filesDir, "progressive-ocr-report.json").writeText(report.toString(2))
                status.putString("report", "progressive-ocr-report.json")
                status.putString("checks", "native OCR final parity, adaptive order, fixed-script passes, incremental pipeline; translation stub only")
            }
            finish(instrumentation, Activity.RESULT_OK, status)
        } catch (error: Throwable) {
            status.putString("error", error.stackTraceToString())
            finish(instrumentation, Activity.RESULT_CANCELED, status)
        }
    }

    private fun finish(instrumentation: Instrumentation, code: Int, result: Bundle) = instrumentation.finish(code, result)
}
