package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.screentranslator.app.core.MangaOcrRecognizer
import com.screentranslator.app.core.OcrEngine
import com.screentranslator.app.core.OcrVariantInput
import com.screentranslator.app.core.OutlinedTextRegions
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.VerticalTextStrip
import com.screentranslator.app.overlay.CapturePlacement
import com.screentranslator.app.overlay.TranslatedTextBlock
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Ground-truth rectangle is a test annotation only; production detection never receives it. */
object MissedOutlineChecks {
    fun run(runner: Instrumentation, verify: Boolean) {
        val result = Bundle()
        try {
            runBlocking {
                val bitmap = runner.context.assets.open("missed-outlined-dialogue.png").use(BitmapFactory::decodeStream)
                val output = File(runner.targetContext.getExternalFilesDir(null), "missed-outline").apply { mkdirs() }
                val report = JSONObject().put("width", bitmap.width).put("height", bitmap.height)
                val traces = JSONArray()
                val proposals = JSONArray()
                val engine = OcrEngine(mangaOcr = MangaOcrRecognizer(runner.targetContext))
                engine.enhancementTrace = { view, candidates ->
                    traces.put(JSONObject().put("view", view).put("candidates", JSONArray().apply {
                        candidates.forEach { (block, confidence) -> put(encode(block).put("confidence", confidence)) }
                    }))
                }
                engine.mangaTrace = { proposal, recognized, accepted ->
                    proposals.put(JSONObject().put("bounds", proposal.textBounds.toShortString()).put("seed", proposal.seedText)
                        .put("text", recognized?.text).put("confidence", recognized?.meanTokenConfidence).put("accepted", accepted))
                }
                try {
                    val blocks = engine.recognize(bitmap, "auto", "full")
                    report.put("auto", JSONArray().apply { blocks.forEach { put(encode(it)) } })
                    report.put("pixelRegions", JSONArray().apply { OutlinedTextRegions.propose(bitmap).forEach {
                        put(JSONObject().put("bounds", it.bounds.toShortString()).put("textBounds", it.textBounds.toShortString())
                            .put("glyph", it.glyphHeight).put("evidence", it.evidence).put("score", it.score))
                    } })
                    report.put("trace", traces).put("manga", proposals).put("supplement", engine.lastEnhancementSummary)
                    val target = Rect(268, 452, 353, 562)
                    val targetBlocks = blocks.filter { Rect.intersects(it.bounds, target) }
                    val targetText = targetBlocks.sortedByDescending { it.bounds.right }.joinToString("") { it.text }
                    report.put("targetText", targetText)
                    report.put("annotation", target.toShortString())
                    val expected = "告白したの私じゃないのに"
                    val normalized = normalize(targetText)
                    report.put("expected", expected).put("targetFound", normalized.contains(expected))
                    val progressiveCases = JSONArray()
                    // Same source pixels in a larger capture must not lose a small text region.
                    // These offsets are test annotations, not detector inputs.
                    val padded = Bitmap.createBitmap(803, 1256, Bitmap.Config.ARGB_8888)
                    padded.eraseColor(Color.WHITE)
                    Canvas(padded).drawBitmap(bitmap, 100f, 300f, null)
                    val paddedTarget = Rect(target).apply { offset(100, 300) }
                    try {
                        for ((name, frame, annotation) in listOf(Triple("original", bitmap, target), Triple("padded-capture", padded, paddedTarget))) {
                            val snapshots = JSONArray()
                            val final = engine.recognizeProgressively(frame, "full") { partial ->
                                val text = partial.filter { Rect.intersects(it.bounds, annotation) }.sortedByDescending { it.bounds.right }.joinToString("") { it.text }
                                snapshots.put(JSONObject().put("blocks", partial.size).put("target", text))
                            }
                            val text = final.filter { Rect.intersects(it.bounds, annotation) }.sortedByDescending { it.bounds.right }.joinToString("") { it.text }
                            progressiveCases.put(JSONObject().put("case", name).put("targetText", text)
                                .put("found", normalize(text).contains(expected)).put("order", JSONArray(engine.lastScriptOrder)).put("snapshots", snapshots)
                                .put("pixelRegions", JSONArray().apply { OutlinedTextRegions.propose(frame).forEach { put(it.bounds.toShortString()) } }))
                            if (verify && normalize(text).contains(expected)) {
                                val recognized = final.first { Rect.intersects(it.bounds, annotation) && normalize(it.text).contains(expected) }
                                // A stated fixture translation tests routing and rendering without an API call.
                                val chinese = recognized.copy(translated = "明明告白的又不是我！", targetLanguageTag = "zh-CN")
                                val decision = TranslatedTextBlock.prepareWithStatus(chinese,
                                    CapturePlacement(1f, 0f, 0f, minOf(frame.width, frame.height).toFloat(),
                                        RectF(0f, 0f, frame.width.toFloat(), frame.height.toFloat())))
                                check(decision.status.isDisplayed && decision.prepared != null) { "Recovered text not displayed: ${decision.status}" }
                                val rendered = frame.copy(Bitmap.Config.ARGB_8888, true)
                                try {
                                    decision.prepared!!.draw(Canvas(rendered), Paint(Paint.ANTI_ALIAS_FLAG))
                                    File(output, "$name-local-translation.png").outputStream().use { rendered.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                } finally { rendered.recycle() }
                                progressiveCases.getJSONObject(progressiveCases.length() - 1)
                                    .put("rendering", decision.status.name).put("translationMode", "fixed_local_fixture_no_API")
                            }
                        }
                    } finally { padded.recycle() }
                    report.put("progressiveCases", progressiveCases)
                    if (!verify) {
                        val probe = Rect(258, 440, 362, 575)
                        val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                        val probes = JSONArray()
                        try {
                            for (mode in OcrVariantInput.Mode.entries) {
                                val variant = OcrVariantInput.prepare(bitmap, probe, mode, 4f)
                                try {
                                    val raw = recognizer.process(InputImage.fromBitmap(variant.bitmap, 0)).await()
                                    probes.put(JSONObject().put("mode", mode.name).put("text", raw.text)
                                        .put("confidence", JSONArray(raw.textBlocks.flatMap { it.lines }.map { it.confidence })))
                                    File(output, "probe-${mode.name}.png").outputStream().use { variant.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                } finally { variant.close() }
                            }
                            val strip = VerticalTextStrip.createColumns(bitmap, listOf(target), true)
                            if (strip != null) try {
                                val raw = recognizer.process(InputImage.fromBitmap(strip.bitmap, 0)).await()
                                probes.put(JSONObject().put("mode", "original-upright-strip").put("text", raw.text)
                                    .put("glyphs", strip.glyphCount))
                                File(output, "probe-strip.png").outputStream().use { strip.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            } finally { strip.bitmap.recycle() }
                            val manga = MangaOcrRecognizer(runner.targetContext)
                            try {
                                val read = manga.recognize(bitmap, probe)
                                probes.put(JSONObject().put("mode", "manual-test-manga-crop").put("text", read?.text)
                                    .put("confidence", read?.meanTokenConfidence))
                            } finally { manga.close() }
                        } finally { recognizer.close() }
                        report.put("testOnlyCrops", probes)
                    }
                    File(output, if (verify) "verified.json" else "baseline.json").writeText(report.toString(2))
                    if (verify) check(normalized.contains(expected)) { "Target dialogue missing: $targetText" }
                    if (verify) repeat(progressiveCases.length()) { index ->
                        val case = progressiveCases.getJSONObject(index)
                        check(case.getBoolean("found")) { "Progressive case missing text: $case" }
                    }
                    result.putString("report", output.absolutePath)
                    result.putString("targetText", targetText)
                    result.putBoolean("targetFound", normalized.contains(expected))
                } finally { engine.close(); bitmap.recycle() }
            }
            runner.finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("error", error.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, result)
        }
    }
    private fun encode(block: ScreenText) = JSONObject().put("text", block.text).put("bounds", block.bounds.toShortString())
        .put("lineHeight", block.lineHeight).put("direction", block.writingDirection.name)
    private fun normalize(text: String) = text.codePoints().filter { Character.isLetterOrDigit(it) }
        .toArray().let { String(it, 0, it.size) }
}
