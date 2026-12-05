package com.screentranslator.app.overlay

import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import com.screentranslator.app.core.ScreenText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** Validates production rendering after OCR has confirmed and grouped upright vertical columns. */
object MangaLayoutChecks {
    private const val FIXED_TRANSLATION = "我不做狮子了！！"

    fun validateAndRender(instrumentation: Instrumentation, source: Bitmap, dialogue: ScreenText): JSONObject {
        check(abs(dialogue.geometry.rotationDegrees) < .01f) {
            "Confirmed vertical dialogue must have upright geometry, not a rotated horizontal line"
        }
        val translated = dialogue.copy(translated = FIXED_TRANSLATION, targetLanguageTag = "zh-CN")
        val decision = TranslatedTextBlock.prepareWithStatus(translated, CapturePlacement(1f, 0f, 0f, minOf(source.width, source.height).toFloat()))
        val prepared = checkNotNull(decision.prepared) {
            "Translated manga dialogue was filtered out: status=${decision.status}, min=${decision.minimumGlyphHeightPx}, sourceGlyph=${dialogue.lineHeight}, bounds=${dialogue.bounds}, surface=${dialogue.surface?.layoutBounds}, mode=${dialogue.surface?.cleanupMode}, direction=${dialogue.writingDirection}, verified=${dialogue.verifiedMangaText}"
        }
        check(prepared.rotationDegrees == 0f)
        check(prepared.layout.paint.textScaleX == 1f && prepared.layout.paint.letterSpacing == 0f) {
            "Manga glyphs must use native font proportions and spacing"
        }
        check(prepared.layout.text.toString() == FIXED_TRANSLATION)
        check(prepared.layout.getLineEnd(prepared.layout.lineCount - 1) == FIXED_TRANSLATION.length)
        check((0 until prepared.layout.lineCount).all { prepared.layout.getEllipsisCount(it) == 0 })

        val ink = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val preview = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        try {
            // The same production draw method, with only its opaque mask made transparent,
            // isolates glyph pixels without reproducing layout/rotation/clip calculations.
            prepared.copy(background = Color.TRANSPARENT).draw(Canvas(ink), Paint(Paint.ANTI_ALIAS_FLAG))
            val measurement = measureInk(ink)
            check(measurement.second > 20 && measurement.first.height() >= 8) {
                "The fixed translation did not produce visible glyph pixels: $measurement"
            }
            val safeLayout = dialogue.surface?.layoutBounds ?: dialogue.bounds
            check(safeLayout.contains(measurement.first)) {
                "Translated glyphs escaped the safe dialogue region: ${measurement.first} outside $safeLayout"
            }
            val canvas = Canvas(preview)
            canvas.drawBitmap(source, 0f, 0f, null)
            val precise = checkNotNull(prepared.preciseMask) { "This regression requires source-pixel cleanup, not a rectangular backing" }
            precise.draw(canvas, Paint())
            val cleanup = verifySourceCleanup(source, preview)
            File(instrumentation.targetContext.filesDir, "manga-cleanup-preview.png").outputStream()
                .use { check(preview.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            prepared.draw(canvas, Paint(Paint.ANTI_ALIAS_FLAG))
            val output = File(instrumentation.targetContext.filesDir, "manga-layout-preview.png")
            output.outputStream().use { check(preview.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            return JSONObject()
                .put("preview", output.name)
                .put("translation", FIXED_TRANSLATION)
                .put("translationSource", "Fixed local rendering fixture; not a translation API result")
                .put("sourceText", dialogue.text)
                .put("dialogueBounds", rect(dialogue.bounds))
                .put("safeLayoutBounds", rect(safeLayout))
                .put("eraseSpans", dialogue.surface?.eraseSpans?.size)
                .put("cleanupChecks", cleanup)
                .put("inkBounds", rect(measurement.first))
                .put("inkPixels", measurement.second)
                .put("textSize", prepared.layout.paint.textSize)
                .put("textScaleX", prepared.layout.paint.textScaleX)
                .put("letterSpacing", prepared.layout.paint.letterSpacing)
                .put("rotation", prepared.rotationDegrees)
                .put("lineCount", prepared.layout.lineCount)
                .put("checks", "visible glyph pixels, source bounds, complete text, upright geometry, natural font proportions")
        } finally {
            ink.recycle()
            preview.recycle()
        }
    }

    /** Independently labeled regions from this test fixture; production code has no page coordinates. */
    private fun verifySourceCleanup(source: Bitmap, cleaned: Bitmap): JSONObject {
        check(source.width == 389 && source.height == 585)
        var rubyBefore = 0
        var rubyAfter = 0
        for (y in 199..210) for (x in 380..387) {
            if (Color.red(source.getPixel(x, y)) < 210) rubyBefore++
            if (Color.red(cleaned.getPixel(x, y)) < 210) rubyAfter++
        }
        check(rubyBefore > 5 && rubyAfter == 0) { "Small original ruby remains: before=$rubyBefore after=$rubyAfter" }
        val area = Rect(320, 170, 341, 361)
        val visited = BooleanArray(area.width() * area.height())
        val queue = IntArray(visited.size)
        var contour = emptyList<Int>()
        for (start in visited.indices) {
            val sx = area.left + start % area.width()
            val sy = area.top + start / area.width()
            if (visited[start] || Color.red(source.getPixel(sx, sy)) > 180) continue
            var head = 0; var tail = 1
            queue[0] = start; visited[start] = true
            var minY = sy; var maxY = sy
            while (head < tail) {
                val at = queue[head++]
                val x = at % area.width(); val y = at / area.width()
                minY = minOf(minY, area.top + y); maxY = maxOf(maxY, area.top + y)
                for (dy in -1..1) for (dx in -1..1) {
                    val nx = x + dx; val ny = y + dy
                    if (nx !in 0 until area.width() || ny !in 0 until area.height()) continue
                    val next = ny * area.width() + nx
                    if (!visited[next] && Color.red(source.getPixel(area.left + nx, area.top + ny)) <= 180) {
                        visited[next] = true; queue[tail++] = next
                    }
                }
            }
            if (maxY - minY > 120 && tail > contour.size) contour = queue.take(tail)
        }
        check(contour.size > 100) { "Expected speech contour is absent from the fixture" }
        val changed = contour.count { index ->
            val x = area.left + index % area.width(); val y = area.top + index / area.width()
            source.getPixel(x, y) != cleaned.getPixel(x, y)
        }
        check(changed == 0) { "Source cleanup erased $changed speech-contour pixels" }
        return JSONObject().put("rubyInkBefore", rubyBefore).put("rubyInkAfter", rubyAfter)
            .put("protectedContourPixels", contour.size).put("changedContourPixels", changed)
    }

    private fun rect(bounds: Rect) = JSONArray(listOf(bounds.left, bounds.top, bounds.right, bounds.bottom))

    private fun measureInk(bitmap: Bitmap): Pair<Rect, Int> {
        var left = bitmap.width
        var top = bitmap.height
        var right = -1
        var bottom = -1
        var count = 0
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in row.indices) if (Color.alpha(row[x]) > 32) {
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x)
                bottom = maxOf(bottom, y)
                count++
            }
        }
        return (if (count == 0) Rect() else Rect(left, top, right + 1, bottom + 1)) to count
    }
}
