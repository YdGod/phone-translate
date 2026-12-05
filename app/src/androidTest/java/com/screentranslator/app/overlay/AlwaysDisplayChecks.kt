package com.screentranslator.app.overlay

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Bundle
import com.screentranslator.app.core.FrameAnalysis
import com.screentranslator.app.core.RenderingSummary
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextSurface
import com.screentranslator.app.core.TextSurfaceAnalyzer
import com.screentranslator.app.core.TranslationTextPolicy
import com.screentranslator.app.core.WritingDirection
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Replay stored OCR/translation records locally. No OCR/model/API invocation or new API charge. */
object AlwaysDisplayChecks {
    fun run(runner: Instrumentation) {
        val output = Bundle()
        try {
            val assetPaths = mutableMapOf("feedback-outline-1" to "feedback-outline-1.png",
                "feedback-outline-2" to "feedback-outline-2.png", "user-colored" to "colored-manga.jpg")
            val manifest = runner.context.assets.open("fullcolor-benchmark/manifest.json").bufferedReader()
                .use { JSONObject(it.readText()) }.getJSONArray("samples")
            repeat(manifest.length()) { index ->
                val row = manifest.getJSONObject(index)
                assetPaths[row.getString("id")] = "fullcolor-benchmark/" + row.getString("filename")
            }
            val previous = runner.context.assets.open("display-replay-v046.json").bufferedReader()
                .use { JSONObject(it.readText()) }.getJSONArray("results")
            val directory = File(runner.targetContext.getExternalFilesDir(null), "always-display-replay").apply { mkdirs() }
            val results = JSONArray()
            var changedTotal = 0
            var displayedTotal = 0
            var formerlySuppressed = 0
            repeat(previous.length()) { sampleIndex ->
                val old = previous.getJSONObject(sampleIndex)
                val id = old.getString("id")
                val source = runner.context.assets.open(assetPaths.getValue(id)).use(BitmapFactory::decodeStream)
                try {
                    val rows = old.getJSONArray("blocks")
                    val base = (0 until rows.length()).map { index ->
                        val row = rows.getJSONObject(index)
                        val bounds = rectangle(row.getString("bounds"))
                        val colors = FrameAnalysis.colors(source, bounds)
                        ScreenText(row.getString("text"), bounds, colors.first, colors.second,
                            row.optDouble("sourceLineHeight", 16.0).toFloat(), row.getString("translation"),
                            lineCount = row.getString("text").lines().size.coerceAtLeast(1), targetLanguageTag = "zh-CN",
                            writingDirection = WritingDirection.valueOf(row.optString("direction", "HORIZONTAL")))
                    }
                    val items = base.mapIndexed { index, block ->
                        // Preserve historical layout rectangles so previously hidden regions are exercised.
                        // Cleanup spans/colors are re-derived from the source image, not historical API data.
                        val analyzed = TextSurfaceAnalyzer.analyze(source, block, base.filterIndexed { i, _ -> i != index }.map { it.bounds })
                        val row = rows.getJSONObject(index)
                        val oldBounds = row.optString("layoutBounds", "null")
                        val surface = if (oldBounds != "null" && oldBounds.isNotBlank()) TextSurface(
                            rectangle(oldBounds), analyzed?.eraseSpans.orEmpty(),
                            layoutExpanded = analyzed?.layoutExpanded == true,
                            cleanupMode = row.optString("cleanupMode", "replay")) else analyzed
                        block.copy(surface = surface)
                    }
                    val viewport = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
                    val placement = CapturePlacement(1f, 0f, 0f, minOf(source.width, source.height).toFloat(), viewport)
                    val decisions = items.map { TranslatedTextBlock.prepareWithStatus(it, placement) }
                    val oldDecisions = old.getJSONArray("displayDecisions")
                    val reportRows = JSONArray()
                    items.forEachIndexed { index, block ->
                        val decision = decisions[index]
                        val oldStatus = oldDecisions.getJSONObject(index).getString("status")
                        val shouldDisplay = TranslationTextPolicy.needsOverlay(block)
                        if (shouldDisplay) {
                            changedTotal++
                            check(decision.status.isDisplayed && decision.prepared != null) { "$id/$index hidden: ${decision.status}" }
                            val layout = decision.prepared!!
                            check(!layout.inkBounds.isEmpty && layout.layout.paint.textSize > 0f) { "$id/$index has no visible ink" }
                            check(layout.layout.paint.textScaleX == 1f) { "$id/$index distorted" }
                            displayedTotal++
                            if (oldStatus in setOf("BELOW_READABLE_SIZE", "NO_SAFE_REGION")) formerlySuppressed++
                        }
                        reportRows.put(JSONObject().put("id", index).put("oldStatus", oldStatus)
                            .put("status", decision.status.name).put("textSize", decision.actualTextSizePx)
                            .put("expanded", decision.usedExpandedBounds).put("solidBacking", decision.usedOpaqueBacking))
                    }
                    val preview = source.copy(Bitmap.Config.ARGB_8888, true)
                    try {
                        val canvas = Canvas(preview)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                        val layouts = decisions.mapNotNull { it.prepared }
                        layouts.forEach { it.drawBackground(canvas, paint) }
                        layouts.forEach { it.drawInk(canvas) }
                        File(directory, "$id-translated.png").outputStream().use { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    } finally { preview.recycle() }
                    val summary = RenderingSummary.from(decisions.map { it.status })
                    check(summary.unshown == 0) { "$id still has hidden layouts" }
                    results.put(JSONObject().put("id", id).put("sourceWidth", source.width).put("sourceHeight", source.height)
                        .put("displayed", summary.displayed).put("adapted", summary.adapted).put("unchanged", summary.unchanged)
                        .put("decisions", reportRows))
                } finally { source.recycle() }
            }
            val report = JSONObject().put("mode", "offline_replay_of_v046_records_no_network")
                .put("note", "Saved OCR text, translations and layout boxes; local colors/cleanup re-derived. Not a new OCR/API accuracy evaluation.")
                .put("changedTranslations", changedTotal).put("displayed", displayedTotal)
                .put("formerlySuppressedNowDisplayed", formerlySuppressed).put("samples", results)
            File(directory, "report.json").writeText(report.toString(2))
            output.putInt("samples", results.length())
            output.putInt("displayed", displayedTotal)
            output.putInt("formerlySuppressedNowDisplayed", formerlySuppressed)
            runner.finish(Activity.RESULT_OK, output)
        } catch (error: Throwable) {
            output.putString("error", error.stackTraceToString())
            runner.finish(Activity.RESULT_CANCELED, output)
        }
    }

    private fun rectangle(value: String): Rect {
        val numbers = Regex("-?\\d+").findAll(value).map { it.value.toInt() }.toList()
        return if (numbers.size >= 4) Rect(numbers[0], numbers[1], numbers[2], numbers[3]) else Rect()
    }
}
