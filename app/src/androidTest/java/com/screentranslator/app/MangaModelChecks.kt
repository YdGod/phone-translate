package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.screentranslator.app.core.MangaOcrRecognizer
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Native ONNX recognition only, with original source crops. No translation or network API. */
object MangaModelChecks {
    private const val SOURCE = "feedback-outline-1.png"
    private const val REPORT = "manga-model-report.json"

    fun run(instrumentation: Instrumentation) {
        val status = Bundle().apply { putString("report", REPORT) }
        val cases = JSONArray()
        val report = JSONObject()
            .put("suite", "manga_model")
            .put("translationApiUsed", false)
            .put("testScope", "Native recognizer on manually chosen source ROIs; does not test automatic region detection")
            .put("timingScope", "Measured on this Android device; first call has cold model sessions, subsequent calls reuse sessions")
            .put("runtime", "onnxruntime-android 1.31.1")
            .put("deviceModel", Build.MODEL)
            .put("deviceHardware", Build.HARDWARE)
            .put("sdk", Build.VERSION.SDK_INT)
            .put("supportedAbis", JSONArray(Build.SUPPORTED_ABIS.toList()))
            .put("cases", cases)
        var passed = false
        try {
            runBlocking {
                val sourceBytes = instrumentation.context.assets.open(SOURCE).use { it.readBytes() }
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size))
                val recognizer = MangaOcrRecognizer(instrumentation.targetContext)
                report.put("source", SOURCE)
                    .put("sourceSha256", hex(MessageDigest.getInstance("SHA-256").digest(sourceBytes)))
                    .put("sourceWidth", bitmap.width).put("sourceHeight", bitmap.height)
                    .put("modelFileCachePresentBefore", File(instrumentation.targetContext.cacheDir, "manga-ocr-models")
                        .listFiles()?.any { it.extension == "onnx" } == true)
                val regions = listOf(
                    Region("upper", Rect(288, 58, 369, 151), listOf("気まずっ", "帰りたい")),
                    Region("lower", Rect(270, 450, 346, 558), listOf("告白したの", "私じゃないのに"))
                )
                val crops = File(instrumentation.targetContext.filesDir, "manga-model-crops")
                var failures = 0
                try {
                    check(crops.isDirectory || crops.mkdirs()) { "Cannot prepare source crop output" }
                    regions.forEach { region ->
                        val crop = Bitmap.createBitmap(bitmap, region.bounds.left, region.bounds.top,
                            region.bounds.width(), region.bounds.height())
                        try {
                            File(crops, "${region.id}.png").outputStream().use {
                                check(crop.compress(Bitmap.CompressFormat.PNG, 100, it))
                            }
                        } finally { crop.recycle() }
                    }
                    repeat(2) { round ->
                        for ((index, region) in regions.withIndex()) {
                            val wallStart = SystemClock.elapsedRealtime()
                            val recognized = recognizer.recognize(bitmap, region.bounds)
                            val wallMs = SystemClock.elapsedRealtime() - wallStart
                            val text = recognized?.text?.filterNot(Char::isWhitespace).orEmpty()
                            val matches = region.expected.map { text.contains(it) }
                            val casePassed = recognized != null && matches.all { it }
                            if (!casePassed) failures++
                            val item = JSONObject()
                                .put("region", region.id)
                                .put("round", round)
                                .put("phase", if (round == 0 && index == 0) "cold_model_session" else "warm_model_session")
                                .put("bounds", JSONArray(listOf(region.bounds.left, region.bounds.top, region.bounds.right, region.bounds.bottom)))
                                .put("sourceCrop", "manga-model-crops/${region.id}.png")
                                .put("expectedSnippets", JSONArray(region.expected))
                                .put("snippetMatches", JSONArray(matches))
                                .put("text", recognized?.text ?: JSONObject.NULL)
                                .put("nativeElapsedMillis", recognized?.elapsedMillis ?: JSONObject.NULL)
                                .put("callWallMillis", wallMs)
                                .put("meanTokenConfidence", recognized?.meanTokenConfidence ?: JSONObject.NULL)
                                .put("meanTokenLogProbability", recognized?.meanTokenLogProbability ?: JSONObject.NULL)
                                .put("tokenIds", recognized?.let { JSONArray(it.tokenIds) } ?: JSONObject.NULL)
                                .put("unavailableReason", recognizer.unavailableReason ?: JSONObject.NULL)
                                .put("passed", casePassed)
                            cases.put(item)
                            // Preserve a usable report even if a later call fails or the suite is stopped.
                            writeReport(instrumentation, report)
                            instrumentation.sendStatus(0, Bundle().apply {
                                putString("progress", "${region.id} round=$round passed=$casePassed wallMs=$wallMs")
                            })
                        }
                    }
                    report.put("unavailableReason", recognizer.unavailableReason ?: JSONObject.NULL)
                    report.put("failedCases", failures)
                    check(failures == 0) { "Native manga model failed one or more source-region checks" }
                    passed = true
                    status.putString("checks", "2 original outlined Japanese ROIs, 4 native cold/warm calls, 8 exact snippet checks; no API")
                } finally {
                    recognizer.close()
                    bitmap.recycle()
                }
            }
        } catch (failure: Throwable) {
            // Keep failure type and adapter safe reason; never emit a native exception payload.
            report.put("failureCode", failure.javaClass.simpleName)
            status.putString("error", failure.javaClass.simpleName)
        } finally {
            report.put("passed", passed)
            try {
                writeReport(instrumentation, report)
            } catch (failure: Exception) {
                passed = false
                status.putString("reportWriteFailure", failure.javaClass.simpleName)
            }
            instrumentation.finish(if (passed) Activity.RESULT_OK else Activity.RESULT_CANCELED, status)
        }
    }

    private data class Region(val id: String, val bounds: Rect, val expected: List<String>)
    private fun writeReport(instrumentation: Instrumentation, report: JSONObject) =
        File(instrumentation.targetContext.filesDir, REPORT).writeText(report.toString(2))
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
