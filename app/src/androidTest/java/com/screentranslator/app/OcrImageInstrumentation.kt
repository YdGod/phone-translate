package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.SystemClock
import com.screentranslator.app.core.OcrEngine
import com.screentranslator.app.core.MangaOcrRecognizer
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.data.OfflineTranslationClient
import com.screentranslator.app.data.HunyuanModel
import com.screentranslator.app.data.TranslationMode
import android.net.Uri
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Runs the bundled, native OCR models on the image regression fixture; no API requests. */
class OcrImageInstrumentation : Instrumentation() {
    private var multilingual = false
    private var manga = false
    private var mangaModel = false
    private var appearance = false
    private var ghibli = false
    private var corporate = false
    private var progressive = false
    private var coloredManga = false
    private var translatedOcr: String? = null
    private var approvedDeepSeek = false
    private var comicBenchmark = false
    private var fullColorBenchmark = false
    private var alwaysDisplay = false
    private var missedOutline = false
    private var verifyOutline = false
    private var benchmarkSample: String? = null
    private var offlinePhase: String? = null
    override fun onCreate(arguments: Bundle?) {
        multilingual = arguments?.getString("suite") == "multilingual"
        manga = arguments?.getString("suite") == "manga"
        mangaModel = arguments?.getString("suite") == "manga_model"
        appearance = arguments?.getString("suite") == "appearance"
        ghibli = arguments?.getString("suite") == "ghibli"
        corporate = arguments?.getString("suite") == "corporate"
        progressive = arguments?.getString("suite") == "progressive"
        coloredManga = arguments?.getString("suite") == "color_manga"
        translatedOcr = arguments?.getString("translations64")
        approvedDeepSeek = arguments?.getString("use_api") == "deepseek"
        comicBenchmark = arguments?.getString("suite") == "comic_benchmark"
        fullColorBenchmark = arguments?.getString("suite") == "fullcolor_benchmark"
        alwaysDisplay = arguments?.getString("suite") == "always_display"
        missedOutline = arguments?.getString("suite") == "missed_outline"
        verifyOutline = arguments?.getString("verify_outline") == "1"
        benchmarkSample = arguments?.getString("sample")
        offlinePhase = arguments?.getString("offline_phase")
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        offlinePhase?.let { phase ->
            val result = Bundle()
            try {
                runBlocking {
                    val mode = when (phase) {
                        "firefox" -> TranslationMode.FIREFOX
                        "hunyuan" -> {
                            val model = HunyuanModel(targetContext)
                            val fixture = File(targetContext.cacheDir, "hunyuan-test.gguf")
                            check(fixture.isFile) { "Supply the official GGUF in the target app cache before running this phase." }
                            model.importFile(Uri.fromFile(fixture))
                            check(model.installed)
                            TranslationMode.HUNYUAN
                        }
                        else -> error("Unknown offline phase: $phase")
                    }
                    val client = OfflineTranslationClient(targetContext)
                    try {
                        val texts = listOf("これはペンです。", "Please close the door quietly.", "123")
                        val batches = linkedMapOf<Int, String>()
                        val translated = client.translate(mode, "zh-Hans", texts) { batches.putAll(it) }
                        check(translated[0].contains("笔") && translated[1].contains("门")) { "Expected Japanese and English translations into Chinese: $translated" }
                        check(translated[2] == "123" && batches.values.toList() == translated)
                        result.putString("translated", translated.joinToString(" | "))
                        if (mode == TranslationMode.FIREFOX) {
                            val fixedSource = client.translate(mode, "zh-Hans", listOf("郵便局"), sourceScript = "japanese") { }
                            check(fixedSource.single().contains("邮局")) { "Fixed Japanese mode must translate a kanji-only label: $fixedSource" }
                            result.putString("fixed_japanese", fixedSource.single())
                        }
                    } finally {
                        client.close()
                    }
                }
                result.putString("offline_phase", phase)
                finish(Activity.RESULT_OK, result)
            } catch (error: Exception) {
                result.putString("offline_error", error.stackTraceToString())
                finish(Activity.RESULT_CANCELED, result)
            }
            return
        }
        if (missedOutline) {
            MissedOutlineChecks.run(this, verifyOutline)
            return
        }
        if (alwaysDisplay) {
            com.screentranslator.app.overlay.AlwaysDisplayChecks.run(this)
            return
        }
        if (mangaModel) {
            MangaModelChecks.run(this)
            return
        }
        if(fullColorBenchmark) {
            com.screentranslator.app.overlay.ComicBenchmarkChecks.run(this,approvedDeepSeek,benchmarkSample,fullColor=true)
            return
        }
        if (comicBenchmark) {
            com.screentranslator.app.overlay.ComicBenchmarkChecks.run(this, approvedDeepSeek, benchmarkSample)
            return
        }
        if (corporate) {
            AppearanceGalleryChecks.run(this, onlyCorporate = true)
            return
        }
        if (coloredManga) {
            com.screentranslator.app.overlay.ColoredMangaChecks.run(this, translatedOcr, approvedDeepSeek)
            return
        }
        if (ghibli) {
            AppearanceGalleryChecks.run(this, onlyGhibli = true)
            return
        }
        if (progressive) {
            ProgressiveOcrChecks.run(this)
            return
        }
        if (appearance) {
            AppearanceGalleryChecks.run(this)
            return
        }
        if (manga) {
            MangaOcrChecks.run(this)
            return
        }
        if (multilingual) {
            com.screentranslator.app.overlay.MultilingualLayoutChecks.run(this)
            return
        }
        if ("japanese-image-search.png" !in context.assets.list("").orEmpty()) {
            com.screentranslator.app.overlay.ComicBenchmarkChecks.run(this, false, "ja-pepper-e03-p05", fullColor = true)
            return
        }
        val result = Bundle()
        try {
            runBlocking {
                val engine = OcrEngine(mangaOcr = MangaOcrRecognizer(targetContext))
                val bitmap = context.assets.open("japanese-image-search.png").use(BitmapFactory::decodeStream)
                val report = JSONObject().put("width", bitmap.width).put("height", bitmap.height)
                try {
                    for (script in listOf("latin", "chinese", "japanese", "korean", "auto")) {
                        val started = SystemClock.elapsedRealtime()
                        val blocks = engine.recognize(bitmap, script, "full")
                        report.put(script, encode(blocks)).put("${script}Ms", SystemClock.elapsedRealtime() - started)
                        if (script == "auto") {
                            check(blocks.size > 60) { "Dense image is still losing text regions" }
                            check(blocks.any { it.text.contains("See more images") && it.bounds.top > 650 }) {
                                "Bottom-of-image text is missing or its coordinates were not restored"
                            }
                            check(blocks.any { it.text.filterNot(Char::isWhitespace).contains("はるはあけぼの") && it.bounds.top < 170 }) {
                                "Readable vertical Japanese text is missing"
                            }
                            check(blocks.all { it.bounds.left >= 0 && it.bounds.top >= 0 &&
                                it.bounds.right <= bitmap.width && it.bounds.bottom <= bitmap.height }) {
                                "OCR bounds escaped the source image"
                            }
                        }
                    }
                    val enlarged = Bitmap.createScaledBitmap(bitmap, bitmap.width * 2, bitmap.height * 2, true)
                    try {
                        report.put("auto2x", encode(engine.recognize(enlarged, "auto", "full")))
                    } finally { enlarged.recycle() }
                    File(targetContext.filesDir, "image-ocr-report.json").writeText(report.toString(2))
                    result.putString("report", "image-ocr-report.json")
                    result.putString("counts", listOf("latin", "chinese", "japanese", "korean", "auto", "auto2x")
                        .joinToString { "$it=${report.getJSONArray(it).length()}" })
                    result.putString("checks", "dense image, vertical Japanese, bottom text, source coordinates")
                } finally {
                    engine.close()
                    bitmap.recycle()
                }
            }
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("error", error.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun encode(blocks: List<ScreenText>) = JSONArray().apply {
        blocks.forEach { block ->
            put(JSONObject().put("text", block.text)
                .put("bounds", JSONArray(listOf(block.bounds.left, block.bounds.top, block.bounds.right, block.bounds.bottom)))
                .put("lineHeight", block.lineHeight).put("lineCount", block.lineCount))
        }
    }
}
