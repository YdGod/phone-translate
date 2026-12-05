package com.screentranslator.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import android.util.Log
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.io.IOException
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Local Japanese manga recognizer for an already detected text region.
 * This model can hallucinate on artwork: region selection and acceptance belong to the caller.
 * Owns sessions, never the caller's bitmap or the process-wide OrtEnvironment.
 */
class MangaOcrRecognizer(context: Context) {
    data class Result(
        val text: String,
        /** Arithmetic mean of model probabilities for displayed tokens, not calibrated OCR accuracy. */
        val meanTokenConfidence: Float,
        val meanTokenLogProbability: Double,
        /** Includes model loading on a cold call; excludes waiting for this recognizer's mutex. */
        val elapsedMillis: Long,
        /** Includes initial BOS, any generated special tokens, and terminating EOS. */
        val tokenIds: List<Int>
    )

    private val appContext = context.applicationContext
    private val mutex = Mutex()
    private var loaded: Models? = null
    private var unavailable = false
    @Volatile private var closed = false
    /** Safe diagnostic code only: never a native exception message or recognized content. */
    @Volatile var unavailableReason: String? = null
        private set

    suspend fun recognize(bitmap: Bitmap, region: Rect): Result? = withContext(Dispatchers.Default) {
        mutex.withLock {
            currentCoroutineContext().ensureActive()
            if (closed || unavailable || bitmap.isRecycled) return@withLock null
            val area = Rect(region)
            if (!area.intersect(0, 0, bitmap.width, bitmap.height) || area.isEmpty) return@withLock null
            val started = SystemClock.elapsedRealtime()
            try {
                val models = loaded ?: loadModels().also { loaded = it }
                currentCoroutineContext().ensureActive()
                if (closed) return@withLock null
                val pixels = prepare(bitmap, area)
                val encoded = OnnxTensor.createTensor(models.environment, FloatBuffer.wrap(pixels),
                    longArrayOf(1, 3, IMAGE_SIZE.toLong(), IMAGE_SIZE.toLong())).use { input ->
                    models.encoder.run(mapOf("pixel_values" to input))
                }
                // The encoder Result owns hidden states; keep it alive throughout decoder use.
                encoded.use { result ->
                    currentCoroutineContext().ensureActive()
                    val hidden = result[0] as? OnnxTensor ?: throw ModelOutputException("invalid_encoder_type")
                    if (!hidden.info.shape.contentEquals(longArrayOf(1, 197, 768)))
                        throw ModelOutputException("invalid_encoder_shape")
                    decode(models, hidden, started)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                disable(failure)
                null
            } catch (failure: LinkageError) {
                // A missing/unsupported native library must not disable the main ML Kit path.
                disable(failure)
                null
            } catch (failure: OutOfMemoryError) {
                disable(failure)
                null
            }
        }
    }

    /** Stop accepting calls immediately, then release native resources off the UI thread. */
    suspend fun close() {
        closed = true
        withContext(NonCancellable + Dispatchers.Default) {
            mutex.withLock { loaded?.close(); loaded = null }
        }
    }

    private suspend fun decode(models: Models, hidden: OnnxTensor, started: Long): Result? {
        val ids = mutableListOf(BOS)
        var confidenceSum = 0.0
        var logProbabilitySum = 0.0
        var textTokenCount = 0
        repeat(MAX_TOKENS) {
            currentCoroutineContext().ensureActive()
            if (closed) return null
            val choice = OnnxTensor.createTensor(models.environment,
                LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() }), longArrayOf(1, ids.size.toLong())).use { input ->
                models.decoder.run(mapOf("input_ids" to input, "encoder_hidden_states" to hidden)).use { result ->
                    currentCoroutineContext().ensureActive()
                    val logits = result[0] as? OnnxTensor ?: throw ModelOutputException("invalid_decoder_type")
                    val shape = logits.info.shape
                    if (!shape.contentEquals(longArrayOf(1, ids.size.toLong(), VOCAB_SIZE.toLong())))
                        throw ModelOutputException("invalid_decoder_shape")
                    val values = logits.floatBuffer ?: throw ModelOutputException("invalid_decoder_buffer")
                    MangaOcrDecoding.choose(values, (ids.size - 1) * VOCAB_SIZE, VOCAB_SIZE)
                        ?: throw ModelOutputException("invalid_decoder_logits")
                }
            }
            ids += choice.tokenId
            if (choice.tokenId == EOS) {
                val text = MangaOcrDecoding.text(ids, models.vocabulary)
                if (text.isBlank() || textTokenCount == 0) return null
                return Result(text, (confidenceSum / textTokenCount).toFloat(), logProbabilitySum / textTokenCount,
                    SystemClock.elapsedRealtime() - started, ids.toList())
            }
            if (MangaOcrDecoding.isTextToken(choice.tokenId, models.vocabulary)) {
                confidenceSum += choice.probability
                logProbabilitySum += choice.logProbability
                textTokenCount++
            }
        }
        // An unterminated sequence is not silently presented as complete text.
        return null
    }

    private suspend fun prepare(bitmap: Bitmap, area: Rect): FloatArray {
        val coroutine = currentCoroutineContext()
        val pixels = IntArray(Math.multiplyExact(area.width(), area.height()))
        bitmap.getPixels(pixels, 0, area.width(), area.left, area.top, area.width(), area.height())
        for (i in pixels.indices) {
            if (i % 4096 == 0) coroutine.ensureActive()
            pixels[i] = MangaOcrDecoding.gray(pixels[i])
        }
        val gray = MangaOcrDecoding.resizeGray(pixels, area.width(), area.height(), IMAGE_SIZE) { coroutine.ensureActive() }
        return FloatArray(IMAGE_SIZE * IMAGE_SIZE * 3).also { output ->
            for (i in gray.indices) {
                val value = (gray[i] / 255f - .5f) / .5f
                output[i] = value
                output[i + gray.size] = value
                output[i + gray.size * 2] = value
            }
        }
    }

    private suspend fun loadModels(): Models {
        val vocabulary = appContext.assets.open("$ASSET_DIR/vocab.txt").bufferedReader(Charsets.UTF_8).use { it.readLines() }
        require(vocabulary.size == VOCAB_SIZE && vocabulary[BOS] == "[CLS]" && vocabulary[EOS] == "[SEP]")
        // Streaming cache copies avoid an 87 MB Java byte[] allocation for a compressed APK asset.
        val encoderFile = modelFile(ENCODER)
        val decoderFile = modelFile(DECODER)
        currentCoroutineContext().ensureActive()
        val environment = OrtEnvironment.getEnvironment()
        var options: OrtSession.SessionOptions? = null
        var encoder: OrtSession? = null
        var decoder: OrtSession? = null
        var committed = false
        try {
            val settings = OrtSession.SessionOptions().also { options = it }
            settings.setIntraOpNumThreads(2)
            settings.setInterOpNumThreads(1)
            settings.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            // CPU EP is enabled by default. Do not request a remote or hardware execution provider.
            val encoderSession = environment.createSession(encoderFile.absolutePath, settings).also { encoder = it }
            currentCoroutineContext().ensureActive()
            val decoderSession = environment.createSession(decoderFile.absolutePath, settings).also { decoder = it }
            currentCoroutineContext().ensureActive()
            return Models(environment, encoderSession, decoderSession, settings, vocabulary).also { committed = true }
        } finally {
            if (!committed) { quietClose(decoder); quietClose(encoder); quietClose(options) }
        }
    }

    private suspend fun modelFile(asset: ModelAsset): File {
        val directory = File(appContext.cacheDir, "manga-ocr-models")
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot prepare local OCR cache")
        val target = File(directory, "${asset.sha256}.onnx")
        if (target.isFile && target.length() == asset.bytes && sha256(target) == asset.sha256) return target
        val temporary = File.createTempFile("manga-ocr-", ".tmp", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var copied = 0L
            appContext.assets.open("$ASSET_DIR/${asset.filename}").use { input ->
                temporary.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        copied += count
                        if (copied > asset.bytes) throw IOException("Local OCR asset size mismatch")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                }
            }
            check(copied == asset.bytes && hex(digest.digest()) == asset.sha256) { "Local OCR asset checksum mismatch" }
            currentCoroutineContext().ensureActive()
            if (!temporary.renameTo(target)) throw IOException("Cannot finalize local OCR cache")
            return target
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private suspend fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return hex(digest.digest())
    }

    private fun disable(failure: Throwable) {
        unavailable = true
        unavailableReason = if (failure is ModelOutputException) failure.code else "runtime_failure:${failure.javaClass.simpleName}"
        loaded?.close()
        loaded = null
        // Never log the screenshot, recognized text, or native exception payload.
        Log.w(TAG, "Local manga OCR unavailable (${failure.javaClass.simpleName})")
    }

    private class Models(val environment: OrtEnvironment, val encoder: OrtSession, val decoder: OrtSession,
                         val options: OrtSession.SessionOptions, val vocabulary: List<String>) {
        fun close() {
            quietClose(decoder)
            quietClose(encoder)
            // SessionOptions may own resources used by both sessions and must be closed last.
            quietClose(options)
        }
    }

    private data class ModelAsset(val filename: String, val bytes: Long, val sha256: String)
    private class ModelOutputException(val code: String) : Exception()
    private companion object {
        const val TAG = "MangaOcrRecognizer"
        const val ASSET_DIR = "manga-ocr"
        const val IMAGE_SIZE = 224
        const val VOCAB_SIZE = 6144
        const val BOS = 2
        const val EOS = 3
        const val MAX_TOKENS = 96
        val ENCODER = ModelAsset("encoder_model_quantized.onnx", 86_967_767,
            "ddd1af56963093795705fa38da6ce7e6567d1658e7c7359db7e13fcd37dbf279")
        val DECODER = ModelAsset("decoder_model_quantized.onnx", 29_627_936,
            "2e7177d2b0a59f1c612b694ed70c13971bee765cc2b2bc7bc9376e4753652f27")
        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
        fun quietClose(resource: AutoCloseable?) {
            try { resource?.close() } catch (_: Exception) { Log.w(TAG, "Could not fully release local OCR resource") }
        }
    }
}
