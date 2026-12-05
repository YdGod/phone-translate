package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.graphics.BitmapFactory
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import com.screentranslator.app.core.OcrEngine
import com.screentranslator.app.core.MangaOcrRecognizer
import com.screentranslator.app.core.OcrInput
import com.screentranslator.app.core.VerticalTextStrip
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Native OCR probe for the supplied comic. Never sends source content to an API. */
object MangaOcrChecks {
    fun run(instrumentation: Instrumentation) {
        val status = Bundle()
        try {
            runBlocking {
                val bitmap = instrumentation.context.assets.open("japanese-manga.png").use(BitmapFactory::decodeStream)
                val report = JSONObject().put("width", bitmap.width).put("height", bitmap.height)
                val engine = OcrEngine(mangaOcr = MangaOcrRecognizer(instrumentation.targetContext))
                try {
                    for (script in listOf("latin", "chinese", "japanese", "korean", "auto")) {
                        val started = SystemClock.elapsedRealtime()
                        val blocks = engine.recognize(bitmap, script, "full")
                        report.put(script, JSONArray().apply {
                            blocks.forEach { block -> put(JSONObject().put("text", block.text)
                                .put("bounds", JSONArray(listOf(block.bounds.left, block.bounds.top, block.bounds.right, block.bounds.bottom)))
                                .put("angle", block.geometry.rotationDegrees).put("lineHeight", block.lineHeight)
                                .put("lineCount", block.lineCount)) }
                        })
                        report.put("${script}Ms", SystemClock.elapsedRealtime() - started)
                        if (script == "auto") {
                            val dialogue = checkNotNull(blocks.singleOrNull {
                                it.text.filterNot(Char::isWhitespace).trimEnd('!', '！') == "余はライオンを捨てた"
                            }) { "The comic's complete dialogue was not recovered as one block: ${blocks.map { it.text }}" }
                            check(dialogue.bounds.left > 300 && dialogue.bounds.top in 180..210 && dialogue.bounds.bottom in 330..350)
                            report.put("rendering", com.screentranslator.app.overlay.MangaLayoutChecks
                                .validateAndRender(instrumentation, bitmap, dialogue))
                        }
                        instrumentation.sendStatus(0, Bundle().apply { putString("progress", "$script: ${blocks.size} blocks") })
                    }
                    val input = OcrInput.prepare(bitmap)
                    val recognizer = TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                    try {
                        val raw = recognizer.process(InputImage.fromBitmap(input.bitmap, 0)).await()
                        report.put("japaneseRaw", JSONArray().apply {
                            raw.textBlocks.forEach { block -> put(JSONObject().put("text", block.text)
                                .put("bounds", block.boundingBox.toString())
                                .put("lines", JSONArray().apply {
                                    block.lines.forEach { line -> put(JSONObject().put("text", line.text)
                                        .put("bounds", line.boundingBox.toString()).put("angle", line.angle)
                                        .put("confidence", line.confidence)
                                        .put("elements", JSONArray().apply { line.elements.forEach { element ->
                                            put(JSONObject().put("text", element.text).put("bounds", element.boundingBox.toString())
                                                .put("symbols", JSONArray().apply { element.symbols.forEach { symbol ->
                                                    put(JSONObject().put("text", symbol.text).put("bounds", symbol.boundingBox.toString()))
                                                } }))
                                        } })) }
                                })) }
                        })
                        val variants = JSONArray()
                        for (line in raw.textBlocks.flatMap { it.lines }.filter { kotlin.math.abs(it.angle) in 75f..105f }) {
                            val bounds = line.boundingBox ?: continue
                            val strip = VerticalTextStrip.create(input.bitmap, bounds)
                            if (strip != null) {
                                try {
                                    val detected = recognizer.process(InputImage.fromBitmap(strip.bitmap, 0)).await()
                                    variants.put(JSONObject().put("source", line.text).put("mode", "uprightStrip")
                                        .put("glyphCount", strip.glyphCount).put("text", detected.text)
                                        .put("confidence", JSONArray(detected.textBlocks.flatMap { it.lines }.map { it.confidence })))
                                    File(instrumentation.targetContext.filesDir, "manga-strip-${bounds.left}.png").outputStream()
                                        .use { strip.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                } finally { strip.bitmap.recycle() }
                            } else variants.put(JSONObject().put("source", line.text).put("mode", "stripRejected"))
                            for (padding in listOf(0, 8, 16)) {
                                val crop = Bitmap.createBitmap(bounds.width() + padding * 2, bounds.height() + padding * 2, Bitmap.Config.ARGB_8888)
                                try {
                                    crop.eraseColor(Color.WHITE)
                                    Canvas(crop).drawBitmap(input.bitmap, bounds, Rect(padding, padding, padding + bounds.width(), padding + bounds.height()), null)
                                    val detected = recognizer.process(InputImage.fromBitmap(crop, 0)).await()
                                    variants.put(JSONObject().put("source", line.text).put("padding", padding).put("text", detected.text))
                                } finally { crop.recycle() }
                            }
                        }
                        report.put("crops", variants)
                    } finally { recognizer.close(); input.close() }
                    File(instrumentation.targetContext.filesDir, "manga-ocr-report.json").writeText(report.toString(2))
                    status.putString("report", "manga-ocr-report.json")
                    status.putString("autoTexts", report.getJSONArray("auto").toString())
                    status.putString("checks", "complete dialogue in right-to-left order, upright geometry, visible Chinese fixture inside speech area")
                } finally { engine.close(); bitmap.recycle() }
            }
            instrumentation.finish(Activity.RESULT_OK, status)
        } catch (error: Throwable) {
            status.putString("error", error.stackTraceToString())
            instrumentation.finish(Activity.RESULT_CANCELED, status)
        }
    }
}
