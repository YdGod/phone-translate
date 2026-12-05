package com.screentranslator.app

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.screentranslator.app.voice.SPEECH_SAMPLE_RATE
import com.screentranslator.app.voice.SpeechLanguage
import com.screentranslator.app.voice.SpeechRecognizerSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

/** Optional device smoke test with downloaded weights and public PCM fixtures staged under filesDir. */
internal object VoiceRuntimeChecks {
    fun run(instrumentation: Instrumentation) {
        val result = Bundle()
        try {
            val fixtures = File(instrumentation.targetContext.filesDir, "voice-production-smoke")
            // Loading Moonshine before Sherpa also exercises sharing a single ONNX Runtime.
            for (language in listOf(SpeechLanguage.JA, SpeechLanguage.EN, SpeechLanguage.KO, SpeechLanguage.RU)) {
                val directory = File(fixtures, language.code)
                val bytes = File(directory, "sample.pcm").readBytes()
                check(bytes.isNotEmpty() && bytes.size % 2 == 0)
                val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                val samples = ShortArray(SPEECH_SAMPLE_RATE / 10)
                val segments = mutableListOf<String>()
                SpeechRecognizerSession.open(language, File(directory, "model")).use { session ->
                    while (input.hasRemaining()) {
                        val count = minOf(samples.size, input.remaining())
                        input.get(samples, 0, count)
                        segments += session.accept(samples, count)
                    }
                    samples.fill(0)
                    repeat(22) { segments += session.accept(samples, samples.size) }
                }
                val text = segments.joinToString(" ").trim()
                result.putString(language.code, text)
                val keywords = File(directory, "keywords.txt").readLines().filter(String::isNotBlank)
                check(text.isNotBlank() && keywords.isNotEmpty() && keywords.any { normalized(it) in normalized(text) }) {
                    "${language.label} transcription missed all expected words"
                }
            }
            instrumentation.finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("error", failure.stackTraceToString())
            instrumentation.finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun normalized(text: String): String = text.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
}
