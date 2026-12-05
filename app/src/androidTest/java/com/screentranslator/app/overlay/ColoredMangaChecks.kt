package com.screentranslator.app.overlay

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import android.util.Base64
import com.screentranslator.app.core.OcrEngine
import com.screentranslator.app.core.MangaOcrRecognizer
import com.screentranslator.app.core.ScreenText
import android.content.Context
import java.net.URI
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.DeepSeekClient
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Shows the current app's real result on a new image, including omissions and bad geometry. */
object ColoredMangaChecks {
    fun run(runner: Instrumentation, translatedOcr64: String?, approvedDeepSeek: Boolean = false) {
        val status = Bundle()
        try {
            runBlocking {
                val source = runner.context.assets.open("colored-manga.jpg").use(BitmapFactory::decodeStream)
                val engine = OcrEngine(mangaOcr = MangaOcrRecognizer(runner.targetContext))
                val report = JSONObject().put("width", source.width).put("height", source.height)
                try {
                    val started = SystemClock.elapsedRealtime()
                    val blocks = engine.recognize(source, "auto", "full")
                    report.put("ocrMs", SystemClock.elapsedRealtime() - started)
                    // Local metadata only: do not decrypt credentials or make network calls.
                    val preferences = runner.targetContext.getSharedPreferences("screen_translation_settings", Context.MODE_PRIVATE)
                    report.put("apiConfigured", !preferences.getString("api_key_encrypted", "").isNullOrBlank() &&
                        !preferences.getString("model", "").isNullOrBlank())
                    report.put("apiHost", runCatching { URI(preferences.getString("base_url", "https://api.deepseek.com")).host }.getOrNull())
                    val translations: List<String> = when {
                        !translatedOcr64.isNullOrBlank() -> {
                            val data = JSONArray(String(Base64.decode(translatedOcr64, Base64.DEFAULT), Charsets.UTF_8))
                            check(data.length() == blocks.size) { "OCR block count changed" }
                            report.put("translationMode", "assistant_translation_of_actual_ocr; not API output")
                            blocks.mapIndexed { index, block ->
                                val item = data.getJSONObject(index)
                                check(item.getString("source") == block.text) { "OCR changed at block $index; refusing to remap text" }
                                item.getString("translation")
                            }
                        }
                        approvedDeepSeek -> {
                            // This path is opt-in after explicit approval for this image's
                            // OCR text and this particular host. The image is never uploaded.
                            val settings = SettingsRepository(runner.targetContext).load()
                            val endpoint = URI(settings.baseUrl)
                            check(endpoint.scheme == "https" && endpoint.host == "api.deepseek.com") {
                                "Configured service is outside the approved DeepSeek endpoint"
                            }
                            check(settings.apiKey.isNotBlank() && settings.model.isNotBlank()) { "App API configuration is incomplete" }
                            report.put("translationMode", "actual_app_DeepSeek_API_explicitly_authorized")
                            runner.sendStatus(0, Bundle().apply { putString("progress", "Sending only the 20 recognized text blocks to approved DeepSeek API") })
                            val requestAt = SystemClock.elapsedRealtime()
                            DeepSeekClient().translate(settings.copy(targetLanguage = "简体中文"), blocks.map { it.text })
                                .also { report.put("translationMs", SystemClock.elapsedRealtime() - requestAt) }
                        }
                        else -> {
                            report.put("translationMode", "local_OCR_only_no_network")
                            List(blocks.size) { "" }
                        }
                    }
                    val translated = blocks.mapIndexed { index, block -> block.copy(translated = translations[index], targetLanguageTag = "zh-CN") }
                    report.put("blocks", encode(translated))
                    val preview = source.copy(Bitmap.Config.ARGB_8888, true)
                    val detection = source.copy(Bitmap.Config.ARGB_8888, true)
                    try {
                        val canvas = Canvas(preview)
                        val detectionCanvas = Canvas(detection)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                        var drawn = 0
                        translated.forEachIndexed { index, block ->
                            TranslatedTextBlock.prepare(block, CapturePlacement(1f, 0f, 0f))?.let { it.draw(canvas, paint); drawn++ }
                            paint.style = Paint.Style.STROKE; paint.strokeWidth = 2f; paint.color = Color.MAGENTA
                            detectionCanvas.drawRect(block.bounds, paint)
                            paint.style = Paint.Style.FILL; paint.textSize = 18f
                            detectionCanvas.drawText(index.toString(), block.bounds.left.toFloat(), maxOf(18, block.bounds.top).toFloat(), paint)
                        }
                        report.put("renderedBlocks", drawn)
                        val output = runner.targetContext.filesDir
                        File(output, "colored-manga-preview.png").outputStream().use { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        File(output, "colored-manga-detection.png").outputStream().use { detection.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        File(output, "colored-manga-report.json").writeText(report.toString(2))
                        status.putString("mode", report.getString("translationMode"))
                        status.putInt("ocrBlocks", blocks.size)
                        status.putInt("renderedBlocks", drawn)
                        status.putString("report", "colored-manga-report.json")
                    } finally { preview.recycle(); detection.recycle() }
                } finally { engine.close(); source.recycle() }
            }
            runner.finish(Activity.RESULT_OK, status)
        } catch (error: Throwable) {
            // Never dump settings or credential material.
            status.putString("error", error.message?.take(500))
            runner.finish(Activity.RESULT_CANCELED, status)
        }
    }

    private fun encode(blocks: List<ScreenText>) = JSONArray().apply {
        blocks.forEachIndexed { index, block -> put(JSONObject().put("id", index).put("text", block.text)
            .put("translation", block.translated)
            .put("bounds", JSONArray(listOf(block.bounds.left, block.bounds.top, block.bounds.right, block.bounds.bottom)))
            .put("angle", block.geometry.rotationDegrees).put("lineHeight", block.lineHeight)
            .put("preciseMask", block.surface != null).put("eraseSpans", block.surface?.eraseSpans?.size ?: 0)
            .put("layout", block.surface?.layoutBounds?.toShortString())) }
    }
}
