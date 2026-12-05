package com.screentranslator.app.overlay

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import com.screentranslator.app.core.OcrEngine
import com.screentranslator.app.core.MangaOcrRecognizer
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextContrast
import com.screentranslator.app.core.TranslationTextPolicy
import com.screentranslator.app.core.WritingDirection
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.VerticalTextRecovery
import com.screentranslator.app.data.DeepSeekClient
import com.screentranslator.app.data.SettingsRepository
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.text.Normalizer
import kotlin.math.abs

/** An authorized, finite image set. Production OCR, API adapter and renderer are used unchanged. */
object ComicBenchmarkChecks {
    private data class Sample(val id: String, val asset: String, val language: String, val snippets: List<String>, val source: String)

    fun run(runner: Instrumentation, useDeepSeek: Boolean, only: String?, fullColor: Boolean = false) {
        val status = Bundle()
        try {
            runBlocking {
                val settings = SettingsRepository(runner.targetContext).load()
                if (useDeepSeek) {
                    val uri = URI(settings.baseUrl)
                    check(uri.scheme == "https" && uri.host == "api.deepseek.com") { "Endpoint differs from the approved DeepSeek service" }
                    check(settings.apiKey.isNotBlank() && settings.model.isNotBlank()) { "Translation configuration missing" }
                }
                val output = File(runner.targetContext.getExternalFilesDir(null), if(fullColor) "fullcolor-benchmark" else "comic-benchmark").apply { mkdirs() }
                val cacheFile = File(runner.targetContext.filesDir, "comic-benchmark-translations.json")
                val cache = if (cacheFile.exists()) JSONObject(cacheFile.readText()) else JSONObject()
                val samples = samples(runner, fullColor).filter { only.isNullOrBlank() || it.id == only }
                check(samples.isNotEmpty())
                val results = JSONArray()
                val report = JSONObject().put("mode", if (useDeepSeek) "real_app_OCR_DeepSeek_rendering" else "local_OCR_only")
                    .put("sampleCount", samples.size).put("results", results)
                var failures = 0
                for (sample in samples) {
                    val result = JSONObject().put("id", sample.id).put("language", sample.language).put("source", sample.source)
                    val bitmap = runner.context.assets.open(sample.asset).use(BitmapFactory::decodeStream)
                    val engine = OcrEngine(mangaOcr = MangaOcrRecognizer(runner.targetContext))
                    val mangaViews = JSONArray()
                    engine.mangaTrace = { proposal, recognized, accepted ->
                        mangaViews.put(JSONObject().put("crop", proposal.cropBounds.toShortString())
                            .put("textBounds", proposal.textBounds.toShortString()).put("seed", proposal.seedText)
                            .put("text", recognized?.text).put("meanTokenConfidence", recognized?.meanTokenConfidence)
                            .put("modelMs", recognized?.elapsedMillis).put("accepted", accepted))
                    }
                    var stage="ocr"
                    val recoveryViews=JSONArray()
                    val reflowPreviews=JSONArray()
                    if(fullColor) VerticalTextRecovery.diagnosticObserver={ columns,dark,text,confidence,glyphs ->
                        recoveryViews.put(JSONObject().put("stage",stage).put("allowDark",dark).put("columns",JSONArray(columns.map { it.toShortString() }))
                            .put("text",text).put("confidence",confidence).put("glyphCount",glyphs))
                    }
                    if(fullColor) VerticalTextRecovery.diagnosticBitmapObserver={ image ->
                        val name="${sample.id}-reflow-${reflowPreviews.length()}.png"
                        File(output,name).outputStream().use { image.compress(Bitmap.CompressFormat.PNG,100,it) }
                        reflowPreviews.put(name)
                    }
                    val enhancementViews=JSONArray()
                    if(fullColor) engine.enhancementTrace={ view, candidates ->
                        enhancementViews.put(JSONObject().put("view",view).put("candidates",JSONArray().apply {
                            candidates.forEach { (block,confidence) -> put(JSONObject().put("text",block.text).put("confidence",confidence).put("bounds",block.bounds.toShortString())) }
                        }))
                    }
                    try {
                        if(fullColor) {
                            stage="baseline_ocr"
                            val baselineEngine=OcrEngine(enhanceOcr=false)
                            try {
                                val baselineAt=SystemClock.elapsedRealtime()
                                val baseline=baselineEngine.recognize(bitmap,"auto","full")
                                result.put("baselineOcrMs",SystemClock.elapsedRealtime()-baselineAt).put("baselineOcrBlocks",baseline.size)
                                    .put("baselineText",baseline.joinToString("\n"){it.text})
                                val baselineText=normalize(baseline.joinToString(""){it.text})
                                result.put("baselineSpotChecks",JSONArray().apply { sample.snippets.forEach { put(JSONObject().put("expected",it).put("found",baselineText.contains(normalize(it)))) } })
                            } finally { baselineEngine.close() }
                        }
                        val ocrStart = SystemClock.elapsedRealtime()
                        stage="ocr"
                        val blocks = engine.recognize(bitmap, "auto", "full")
                        result.put("width", bitmap.width).put("height", bitmap.height).put("ocrMs", SystemClock.elapsedRealtime() - ocrStart)
                            .put("enhancements",engine.lastEnhancementSummary)
                            .put("mangaViews",mangaViews)
                            .put("enhancementViews",enhancementViews)
                            .put("recoveryViews",recoveryViews)
                            .put("reflowPreviews",reflowPreviews)
                            .put("ocrBlocks",blocks.size).put("ocrText",blocks.joinToString("\n"){it.text})
                        val key = hash(sample.id + "|" + settings.model + "|zh-CN|" + blocks.joinToString("\u0000") { it.text })
                        val translatedAt = SystemClock.elapsedRealtime()
                        val cached = useDeepSeek && cache.has(key)
                        stage="translation"
                        val translations = when {
                            cached -> cache.getJSONArray(key).let { array -> List(array.length()) { array.getString(it) } }
                            useDeepSeek -> DeepSeekClient().translate(settings.copy(targetLanguage = "简体中文"), blocks.map { it.text }).also {
                                cache.put(key, JSONArray(it)); cacheFile.writeText(cache.toString())
                            }
                            else -> blocks.map { it.text }
                        }
                        check(translations.size == blocks.size)
                        result.put("translationMs", SystemClock.elapsedRealtime() - translatedAt).put("translationCached", cached)
                        stage="layout"
                        val items = blocks.mapIndexed { index, block -> block.copy(translated = translations[index], targetLanguageTag = "zh-CN") }
                        val placement=CapturePlacement(1f,0f,0f,minOf(bitmap.width,bitmap.height).toFloat(),
                            viewport=android.graphics.RectF(0f,0f,bitmap.width.toFloat(),bitmap.height.toFloat()))
                        val decisions=items.map { block -> TranslatedTextBlock.prepareWithStatus(block,placement) }
                        val layouts = decisions.map { it.prepared }
                        val prepared = items.indices.mapNotNull { index -> layouts[index]?.let { items[index] to it } }
                        val adapted = decisions.count { it.status==RenderingStatus.DISPLAYED_ADAPTED }
                        val invalidGeometry = decisions.count { it.status==RenderingStatus.INVALID_GEOMETRY }
                        var sidewaysCjk = 0
                        var lowContrast = 0
                        var overflow = 0
                        val metrics = JSONArray()
                        prepared.forEach { (block, layout) ->
                            val contrast = TextContrast.ratio(layout.layout.paint.color, block.background)
                            val cjk = block.translated.codePoints().anyMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }
                            if (cjk && abs(layout.rotationDegrees) in 65f..115f) sidewaysCjk++
                            if (contrast + .001 < TextContrast.MINIMUM_RATIO) lowContrast++
                            if (layout.inkBounds.left < -.1f || layout.inkBounds.top < -.1f || layout.inkBounds.right > layout.width + .1f || layout.inkBounds.bottom > layout.height + .1f) {
                                // Horizontal ink bounds are before paragraph offsets.
                                val placed = android.graphics.RectF(layout.inkBounds).apply { offset(layout.textOffsetX, layout.textOffsetY) }
                                if (placed.left < -.1f || placed.top < -.1f || placed.right > layout.width + .1f || placed.bottom > layout.height + .1f) overflow++
                            }
                            metrics.put(JSONObject().put("sourceText", block.text).put("translation", block.translated)
                                .put("writingDirection", block.writingDirection.name).put("rotation", layout.rotationDegrees)
                                .put("columns", layout.verticalLayout?.columnCount ?: 0).put("contrast", contrast)
                                .put("textSize", layout.layout.paint.textSize).put("preciseMask", layout.preciseMask != null))
                        }
                        result.put("ocrBlocks", blocks.size).put("verticalSourceBlocks", blocks.count { it.writingDirection == WritingDirection.VERTICAL })
                            .put("renderedBlocks", prepared.size).put("verticalRenderedBlocks", prepared.count { it.second.verticalLayout != null })
                            .put("sidewaysCjk", sidewaysCjk).put("lowContrast", lowContrast).put("overflow", overflow)
                            .put("adaptedLayouts", adapted)
                            .put("suppressedInvalidGeometry", invalidGeometry).put("rendering", metrics)
                            .put("expandedLayouts",items.count { it.surface?.layoutExpanded==true })
                            .put("displayDecisions",JSONArray().apply { decisions.forEachIndexed { index,decision -> put(JSONObject()
                                .put("id",index).put("status",decision.status.name).put("minimumGlyphHeightPx",decision.minimumGlyphHeightPx)
                                .put("actualTextSizePx",decision.actualTextSizePx).put("horizontalFallback",decision.usedHorizontalFallback)
                                .put("softLineReflow",decision.usedSoftLineReflow)
                                .put("expandedBounds",decision.usedExpandedBounds).put("opaqueBacking",decision.usedOpaqueBacking)) } })
                        val ocrText = normalize(blocks.joinToString("") { it.text })
                        val spotChecks = JSONArray()
                        sample.snippets.forEach { snippet -> spotChecks.put(JSONObject().put("expected", snippet).put("found", ocrText.contains(normalize(snippet)))) }
                        result.put("ocrSpotChecks", spotChecks).put("spotCheckNote", "Partial manually selected snippets; Unicode width, case and whitespace normalized. Not full-page OCR accuracy")
                        val renderStart = SystemClock.elapsedRealtime()
                        stage="render"
                        val preview = bitmap.copy(Bitmap.Config.ARGB_8888, true)
                        val detection=bitmap.copy(Bitmap.Config.ARGB_8888,true)
                        try {
                            val canvas = Canvas(preview)
                            val detectionCanvas=Canvas(detection)
                            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                            prepared.forEach { it.second.drawBackground(canvas, paint) }
                            prepared.forEach { it.second.drawInk(canvas) }
                            items.forEachIndexed { index,block ->
                                paint.color=when(decisions[index].status){RenderingStatus.DISPLAYED->Color.rgb(0,160,60);RenderingStatus.DISPLAYED_ADAPTED->Color.rgb(0,110,220);RenderingStatus.INVALID_GEOMETRY->Color.RED;else->Color.MAGENTA}
                                paint.style=Paint.Style.STROKE;paint.strokeWidth=2f;detectionCanvas.drawRect(block.bounds,paint)
                                paint.style=Paint.Style.FILL;paint.textSize=16f;detectionCanvas.drawText("$index",block.bounds.left.toFloat(),maxOf(16,block.bounds.top).toFloat(),paint)
                            }
                            File(output, "${sample.id}-translated.png").outputStream().use { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            File(output, "${sample.id}-status.png").outputStream().use { detection.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        } finally { preview.recycle();detection.recycle() }
                        result.put("renderMs", SystemClock.elapsedRealtime() - renderStart)
                        result.put("blocks", JSONArray().apply { items.forEach { block -> put(JSONObject().put("text", block.text)
                            .put("translation", block.translated).put("bounds", block.bounds.toShortString()).put("direction", block.writingDirection.name)
                            .put("sourceLineHeight",block.lineHeight).put("layoutBounds",block.surface?.layoutBounds?.toShortString())
                            .put("cleanupMode",block.surface?.cleanupMode)) } })
                        result.put("status", if (sidewaysCjk+lowContrast+overflow+invalidGeometry>0) "typography_checks_failed" else if(adapted>0) "typography_checks_pass_with_adapted_display" else "typography_checks_pass")
                        if (sidewaysCjk + lowContrast + overflow + invalidGeometry > 0) failures++
                    } catch (error: Exception) {
                        failures++; result.put("status", "failed").put("failureStage",stage).put("error", error.message?.take(400))
                    } finally { VerticalTextRecovery.diagnosticObserver=null;VerticalTextRecovery.diagnosticBitmapObserver=null;engine.close(); bitmap.recycle() }
                    results.put(result)
                    File(output, "report.json").writeText(report.toString(2))
                    runner.sendStatus(0, Bundle().apply { putString("progress", "${sample.id}: ${result.optString("status")} (${result.optInt("ocrBlocks")} OCR blocks)") })
                }
                status.putString("directory", output.absolutePath)
                status.putInt("samples", samples.size)
                status.putInt("failures", failures)
            }
            runner.finish(Activity.RESULT_OK, status)
        } catch (error: Throwable) {
            status.putString("error", error.message?.take(400))
            runner.finish(Activity.RESULT_CANCELED, status)
        }
    }

    private fun samples(runner: Instrumentation, fullColor: Boolean): List<Sample> {
        val prefix=if(fullColor) "fullcolor-benchmark" else "comic-benchmark"
        val manifest = runner.context.assets.open("$prefix/manifest.json").bufferedReader().use { JSONObject(it.readText()) }
        val publicSamples = manifest.getJSONArray("samples")
        val regressions=if(fullColor) listOf(
            Sample("feedback-outline-1","feedback-outline-1.png","ja",listOf("気まずっ","帰りたい","告白したの","私じゃないのに"),"User feedback screenshot; only still-original outlined text is scored"),
            Sample("feedback-outline-2","feedback-outline-2.png","ja",listOf("気まずっ","帰りたい","告白したの","私じゃないのに"),"User feedback screenshot; contains already translated regions"),
            Sample("user-colored","colored-manga.jpg","ja",listOf("聞いてくれよ","さぐりさん"),"Previously authorized user original color manga")
        ) else listOf(
            Sample("user-colored", "colored-manga.jpg", "ja", listOf("聞いてくれよ", "さぐりさん"), "User-provided image"),
            Sample("user-lion", "japanese-manga.png", "ja", listOf("余はライオンを捨てた"), "User-provided image"),
        )
        val packagedAssets = runner.context.assets.list("").orEmpty()
        return regressions.filter { it.asset in packagedAssets } + (0 until publicSamples.length()).map { index ->
            val item = publicSamples.getJSONObject(index)
            val id = item.getString("id")
            val filename = item.getString("filename")
            check(id.matches(Regex("[a-zA-Z0-9_-]+")) && !filename.contains('/') && !filename.contains('\\'))
            val snippets = item.getJSONArray("groundTruthSnippets")
            Sample(id, "$prefix/$filename", item.getString("language"), List(snippets.length()) { snippets.getString(it) }, item.getString("sourcePage"))
        }
    }

    private fun normalize(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(java.util.Locale.ROOT).filter { it.isLetterOrDigit() }
    private fun hash(text: String) = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
