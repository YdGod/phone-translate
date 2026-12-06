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
                val segments = transcribe(language, directory, File(directory, "sample.pcm"))
                val text = segments.joinToString(" ") { it.text }
                result.putString(language.code, text)
                val keywords = File(directory, "keywords.txt").readLines().filter(String::isNotBlank)
                check(text.isNotBlank() && keywords.isNotEmpty() && keywords.any { normalized(it) in normalized(text) }) {
                    "${language.label} transcription missed all expected words"
                }
                val continuous = File(directory, "continuous.pcm")
                if (continuous.isFile) verifyContinuousSpeech(language, directory, continuous, result)
            }
            instrumentation.finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("error", failure.stackTraceToString())
            instrumentation.finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun verifyContinuousSpeech(language: SpeechLanguage, directory: File, pcm: File, result: Bundle) {
        val segments = transcribe(language, directory, pcm)
        check(segments.size >= 2) { "${language.label} continuous speech did not produce multiple final segments" }
        val first = segments.first()
        val begin = normalized(File(directory, "continuous-first.txt").readText())
        val end = normalized(File(directory, "continuous-last.txt").readText())
        check(begin.isNotEmpty() && end.isNotEmpty()) { "${language.label} continuous fixture is missing keywords" }
        check(first.audioSamples <= SPEECH_SAMPLE_RATE * 19 / 2 && begin in normalized(first.text)) {
            "${language.label} did not finalize the first long segment within 9.5 seconds of audio"
        }
        val rest = segments.drop(1).joinToString(" ") { it.text }
        check(end in normalized(rest)) { "${language.label} missed expected speech after finalizing" }
        result.putDouble("${language.code}_continuous_first_seconds", first.audioSamples.toDouble() / SPEECH_SAMPLE_RATE)
        result.putInt("${language.code}_continuous_segments", segments.size)
    }

    private fun transcribe(language: SpeechLanguage, directory: File, pcm: File): List<FinalSegment> = buildList {
        val bytes = pcm.readBytes()
        check(bytes.isNotEmpty() && bytes.size % 2 == 0)
        val input = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = ShortArray(SPEECH_SAMPLE_RATE / 10)
        var audioSamples = 0
        SpeechRecognizerSession.open(language, File(directory, "model")).use { session ->
            while (input.hasRemaining()) {
                val count = minOf(samples.size, input.remaining())
                input.get(samples, 0, count)
                audioSamples += count
                session.accept(samples, count).forEach { add(FinalSegment(audioSamples, it)) }
            }
            samples.fill(0)
            repeat(22) {
                audioSamples += samples.size
                session.accept(samples, samples.size).forEach { add(FinalSegment(audioSamples, it)) }
            }
        }
    }

    private data class FinalSegment(val audioSamples: Int, val text: String)

    private fun normalized(text: String): String = text.lowercase(Locale.ROOT).filter(Char::isLetterOrDigit)
}
