package com.screentranslator.app.voice

import ai.moonshine.voice.JNI
import ai.moonshine.voice.TranscriberOption
import android.os.Process
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File

/** Feed 16 kHz mono PCM from one worker, which also owns the session's lifetime. */
internal interface SpeechRecognizerSession : AutoCloseable {
    fun accept(samples: ShortArray, count: Int): List<String>

    companion object {
        fun open(language: SpeechLanguage, modelDirectory: File): SpeechRecognizerSession {
            check(Process.is64Bit()) { "语音识别需要 64 位运行环境。" }
            return when (language) {
                SpeechLanguage.JA -> MoonshineSession.open(modelDirectory)
                SpeechLanguage.EN, SpeechLanguage.RU -> SherpaSession.open(modelDirectory, "zipformer2")
                SpeechLanguage.KO -> SherpaSession.open(modelDirectory, "zipformer")
            }
        }
    }
}

private const val SampleRate = 16_000
private const val FrameSamples = SampleRate / 10
private const val SherpaMaximumSegmentSeconds = 8f
// Moonshine 0.1.6 starts fading its VAD score at two thirds of this limit, around seven seconds.
private const val MoonshineVadMaximumSegmentSeconds = 10.5f

private inline fun ShortArray.forEachFrame(count: Int, consume: (FloatArray) -> Unit) {
    require(count in 0..size)
    var offset = 0
    while (offset < count) {
        val frame = FloatArray(minOf(FrameSamples, count - offset)) { index ->
            this[offset + index] / 32_768f
        }
        consume(frame)
        offset += frame.size
    }
}

private fun File.requiredModelPath(name: String): String {
    val modelFile = resolve(name)
    check(modelFile.isFile && modelFile.canRead() && modelFile.length() > 0) { "语音识别模型文件不完整：$name" }
    return modelFile.absolutePath
}

private class SherpaSession private constructor(
    private val recognizer: OnlineRecognizer,
    private val stream: OnlineStream,
) : SpeechRecognizerSession {
    private var closed = false

    override fun accept(samples: ShortArray, count: Int): List<String> = buildList {
        check(!closed)
        samples.forEachFrame(count) { frame ->
            stream.acceptWaveform(frame, SampleRate)
            while (recognizer.isReady(stream)) recognizer.decode(stream)
            if (recognizer.isEndpoint(stream)) {
                val text = recognizer.getResult(stream).text.trim()
                if (text.isNotEmpty()) add(text)
                recognizer.reset(stream)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            stream.release()
        } finally {
            recognizer.release()
        }
    }

    companion object {
        fun open(directory: File, modelType: String): SherpaSession {
            val config = OnlineRecognizerConfig(
                featConfig = FeatureConfig(sampleRate = SampleRate, featureDim = 80),
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = directory.requiredModelPath("encoder.onnx"),
                        decoder = directory.requiredModelPath("decoder.onnx"),
                        joiner = directory.requiredModelPath("joiner.onnx"),
                    ),
                    tokens = directory.requiredModelPath("tokens.txt"),
                    numThreads = 2,
                    provider = "cpu",
                    modelType = modelType,
                ),
                endpointConfig = EndpointConfig(
                    rule1 = EndpointRule(false, 3f, 0f),
                    rule2 = EndpointRule(true, 0.6f, 0f),
                    rule3 = EndpointRule(true, 0f, SherpaMaximumSegmentSeconds),
                ),
                enableEndpoint = true,
                decodingMethod = "greedy_search",
            )
            val recognizer = OnlineRecognizer(config = config)
            try {
                return SherpaSession(recognizer, recognizer.createStream())
            } catch (failure: Throwable) {
                recognizer.release()
                throw failure
            }
        }
    }
}

private class MoonshineSession private constructor(
    private val recognizer: Int,
    private val stream: Int,
) : SpeechRecognizerSession {
    private val emittedLines = mutableSetOf<Long>()
    private var pendingSamples = 0
    private var closed = false

    override fun accept(samples: ShortArray, count: Int): List<String> = buildList {
        check(!closed)
        samples.forEachFrame(count) { frame ->
            checkMoonshine(JNI.moonshineAddAudioToStream(recognizer, stream, frame, SampleRate, 0))
            pendingSamples += frame.size
            if (pendingSamples >= SampleRate / 2) {
                pendingSamples -= SampleRate / 2
                val transcript = checkNotNull(JNI.moonshineTranscribeStream(recognizer, stream, 0)) {
                    "日语识别未能返回转写结果。"
                }
                for (line in transcript.lines) {
                    if (!line.isComplete) continue
                    val text = line.text.orEmpty().trim()
                    if (text.isNotEmpty() && emittedLines.add(line.id)) add(text)
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            JNI.moonshineStopStream(recognizer, stream)
        } finally {
            try {
                JNI.moonshineFreeStream(recognizer, stream)
            } finally {
                JNI.moonshineFreeTranscriber(recognizer)
            }
        }
    }

    companion object {
        fun open(directory: File): MoonshineSession {
            for (name in listOf(
                "adapter.ort", "cross_kv.ort", "decoder_kv.ort", "encoder.ort", "frontend.model.ort",
                "frontend.weights.ort", "streaming_config.json", "tokenizer.bin",
            )) directory.requiredModelPath(name)
            JNI.ensureLibraryLoaded()
            val options = arrayOf(
                TranscriberOption("max_tokens_per_second", "13.0"),
                TranscriberOption("ort_providers", "CPU"),
                TranscriberOption("return_audio_data", "false"),
                TranscriberOption("vad_max_segment_duration", MoonshineVadMaximumSegmentSeconds.toString()),
            )
            val recognizer = checkMoonshine(JNI.moonshineLoadTranscriberFromFiles(
                directory.absolutePath, JNI.MOONSHINE_MODEL_ARCH_TINY_STREAMING, options,
            ))
            try {
                val stream = checkMoonshine(JNI.moonshineCreateStream(recognizer, 0))
                try {
                    checkMoonshine(JNI.moonshineStartStream(recognizer, stream))
                    return MoonshineSession(recognizer, stream)
                } catch (failure: Throwable) {
                    JNI.moonshineFreeStream(recognizer, stream)
                    throw failure
                }
            } catch (failure: Throwable) {
                JNI.moonshineFreeTranscriber(recognizer)
                throw failure
            }
        }

        private fun checkMoonshine(result: Int): Int {
            check(result >= 0) { "日语识别引擎错误：${JNI.moonshineErrorToString(result)}" }
            return result
        }
    }
}
