package com.screentranslator.app.voice

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

enum class SpeechLanguage(val code: String, val label: String, val downloadBytes: Long) {
    EN("en", "英语", EN_ARCHIVE_BYTES),
    JA("ja", "日语", 32_319_961L),
    KO("ko", "韩语", 140_919_603L),
    RU("ru", "俄语", 28_572_945L);

    companion object {
        fun fromCode(code: String?): SpeechLanguage? {
            val language = code?.trim()?.substringBefore('-')?.substringBefore('_')
            return entries.firstOrNull { it.code.equals(language, ignoreCase = true) }
        }
    }
}

internal enum class SpeechModelStage { DOWNLOADING, VERIFYING, EXTRACTING, INSTALLING }

internal data class SpeechModelProgress(val stage: SpeechModelStage, val bytes: Long, val total: Long)

class SpeechModels internal constructor(
    private val root: File,
    private val http: OkHttpClient,
    private val catalog: Map<SpeechLanguage, SpeechModel>,
) {
    constructor(context: Context) : this(
        File(context.applicationContext.noBackupFilesDir, "speech-models"),
        client,
        speechCatalog,
    )

    fun modelDirectory(language: SpeechLanguage): File = File(root, catalog.getValue(language).id)

    fun isInstalled(language: SpeechLanguage): Boolean {
        val directory = modelDirectory(language)
        return File(directory, READY_MARKER).isFile && catalog.getValue(language).files.all { asset ->
            val file = File(directory, asset.name)
            file.isFile && file.length() == asset.bytes
        }
    }

    suspend fun download(language: SpeechLanguage, onProgress: (downloaded: Long, total: Long) -> Unit) {
        val model = catalog.getValue(language)
        val total = model.archive?.download?.bytes ?: model.files.sumOf { it.bytes }
        download(language) { progress: SpeechModelProgress ->
            val downloaded = if (progress.stage == SpeechModelStage.DOWNLOADING) progress.bytes.coerceAtMost(total - 1)
                else total - 1
            onProgress(downloaded, total)
        }
        onProgress(total, total)
    }

    /** Progress is reported on the IO dispatcher. Cancellation leaves staged files available to resume. */
    internal suspend fun download(language: SpeechLanguage, onProgress: (SpeechModelProgress) -> Unit) {
        withContext(Dispatchers.IO) {
            locks.getValue(language).withLock {
                val model = catalog.getValue(language)
                val total = model.archive?.download?.bytes ?: model.files.sumOf { it.bytes }
                if (isInstalled(language)) return@withLock
                createDirectory(root)
                RandomAccessFile(File(root, ".${model.id}.lock"), "rw").use { lockFile ->
                    acquireFileLock(lockFile.channel).use {
                        if (!isInstalled(language)) {
                            install(model, modelDirectory(language), total, onProgress)
                        }
                    }
                }
            }
        }
    }

    private suspend fun install(
        model: SpeechModel,
        destination: File,
        total: Long,
        onProgress: (SpeechModelProgress) -> Unit,
    ) {
        val staging = File(root, ".${model.id}.staging")
        createDirectory(staging)
        var lastStage: SpeechModelStage? = null
        var lastBytes = -1L
        var lastReport = 0L
        val report: (SpeechModelStage, Long, Long) -> Unit = { stage, bytes, stageTotal ->
            val now = System.nanoTime()
            if (stage != lastStage || (bytes != lastBytes &&
                    (bytes == stageTotal || now - lastReport >= PROGRESS_INTERVAL_NANOS))) {
                lastStage = stage
                lastBytes = bytes
                lastReport = now
                onProgress(SpeechModelProgress(stage, bytes, stageTotal))
            }
        }
        report(SpeechModelStage.DOWNLOADING, 0, total)
        val archive = model.archive
        if (archive == null) {
            installFiles(model, staging) { downloaded -> report(SpeechModelStage.DOWNLOADING, downloaded, total) }
        } else {
            val payload = File(staging, ".model.tar.bz2.part")
            val missing = mutableMapOf<String, SpeechAsset>()
            for (asset in model.files) {
                val target = File(staging, asset.name)
                if (!matches(target, asset)) {
                    deleteIfPresent(target)
                    missing[archive.entries.getValue(asset.name)] = asset
                }
            }
            if (missing.isNotEmpty()) {
                retrieve(archive.download, payload, onVerify = { checked ->
                    report(SpeechModelStage.VERIFYING, checked, total)
                }) { copied ->
                    report(SpeechModelStage.DOWNLOADING, copied.coerceAtMost(total - 1), total)
                }
                report(SpeechModelStage.EXTRACTING, 0, total)
                extractFiles(payload, staging, missing) { consumed ->
                    report(SpeechModelStage.EXTRACTING, consumed.coerceIn(0, total), total)
                }
            }
            deleteIfPresent(payload)
        }
        report(SpeechModelStage.INSTALLING, 0, 0)
        File(staging, READY_MARKER).outputStream().use { it.fd.sync() }
        currentCoroutineContext().ensureActive()
        if (destination.exists() && !destination.deleteRecursively()) {
            throw IOException("无法替换损坏的语音模型。")
        }
        Files.move(staging.toPath(), destination.toPath(), ATOMIC_MOVE)
    }

    private suspend fun installFiles(
        model: SpeechModel,
        staging: File,
        onProgress: (Long) -> Unit,
    ) {
        var completed = 0L
        for (asset in model.files) {
            val ready = File(staging, asset.name)
            val partial = File(staging, ".${asset.name}.part")
            if (!matches(ready, asset)) {
                deleteIfPresent(ready)
                retrieve(asset, partial) { copied ->
                    onProgress(completed + copied)
                }
                Files.move(partial.toPath(), ready.toPath(), ATOMIC_MOVE)
            }
            deleteIfPresent(partial)
            completed += asset.bytes
            onProgress(completed)
        }
    }

    private suspend fun extractFiles(archive: File, staging: File, missing: MutableMap<String, SpeechAsset>,
                                     onProgress: (Long) -> Unit) {
        val buffer = ByteArray(BUFFER_BYTES)
        archive.inputStream().buffered().use { input ->
            val compressed = BZip2CompressorInputStream(input)
            TarArchiveInputStream(compressed).use { tar ->
                unpackEntries(tar, staging, missing, buffer) { onProgress(compressed.compressedCount) }
            }
        }
    }

    private suspend fun unpackEntries(tar: TarArchiveInputStream, staging: File, missing: MutableMap<String, SpeechAsset>,
                                      buffer: ByteArray, onRead: () -> Unit) {
        while (missing.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val entry = tar.nextEntry ?: throw IOException("语音模型归档缺少文件。")
            if (entry.size < 0 || entry.size > MAX_UNPACKED_BYTES - tar.bytesRead) {
                throw IOException("语音模型归档体积异常。")
            }
            val asset = missing.remove(entry.name)
            if (asset == null) {
                readEntry(tar, entry.size, buffer) { onRead() }
                continue
            }
            if (!entry.isFile || entry.isLink || entry.isSymbolicLink || entry.isSparse || entry.size != asset.bytes) {
                throw IOException("语音模型归档内的文件类型或大小不符。")
            }
            // Only registry names become output paths, even when the archive contains other entries.
            val partial = File(staging, ".${asset.name}.part")
            val hash = MessageDigest.getInstance("SHA-256")
            val verified = partial.outputStream().use { output ->
                readEntry(tar, asset.bytes, buffer) { count ->
                    output.write(buffer, 0, count)
                    hash.update(buffer, 0, count)
                    onRead()
                }
                val matches = digestHex(hash) == asset.sha256
                if (matches) output.fd.sync()
                matches
            }
            if (!verified) {
                deleteIfPresent(partial)
                throw IOException("语音模型归档内的文件校验失败。")
            }
            Files.move(partial.toPath(), File(staging, asset.name).toPath(), ATOMIC_MOVE)
        }
    }

    private suspend fun readEntry(tar: TarArchiveInputStream, bytes: Long, buffer: ByteArray, onRead: (Int) -> Unit) {
        var remaining = bytes
        while (remaining > 0) {
            currentCoroutineContext().ensureActive()
            val count = tar.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count <= 0) throw IOException("语音模型归档提前结束。")
            remaining -= count
            onRead(count)
        }
    }

    private suspend fun retrieve(asset: SpeechAsset, partial: File, onVerify: (Long) -> Unit = {},
                                 progress: (Long) -> Unit) {
        if (matches(partial, asset, onVerify)) return
        if (partial.length() >= asset.bytes) deleteIfPresent(partial)
        for (source in asset.sources) {
            try {
                var start = 0L
                for (part in source) {
                    if (partial.length() < start + part.bytes) copyPart(part, partial, start, progress)
                    start += part.bytes
                }
                if (matches(partial, asset, onVerify)) return
                deleteIfPresent(partial)
            } catch (_: IOException) {
                currentCoroutineContext().ensureActive()
                if (partial.length() >= asset.bytes) deleteIfPresent(partial)
            }
        }
        throw IOException("语音模型下载失败，请稍后重试。")
    }

    private suspend fun copyPart(
        part: SpeechPart,
        partial: File,
        start: Long,
        progress: (Long) -> Unit,
    ) = coroutineScope {
        val offset = partial.length() - start
        val request = Request.Builder().url(part.url).header("Accept-Encoding", "identity").apply {
            if (offset > 0) header("Range", "bytes=$offset-")
        }.build()
        val call = http.newCall(request)
        // Cancel sockets promptly while a blocking body read is in progress on the IO dispatcher.
        val cancelCall = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                call.cancel()
            }
        }
        try {
            call.execute().use { response ->
                val from = when (response.code) {
                    200 -> 0L
                    206 -> {
                        val range = "bytes $offset-${part.bytes - 1}/${part.bytes}"
                        if (response.header("Content-Range") != range) throw IOException("模型下载范围不匹配。")
                        offset
                    }
                    else -> throw IOException("模型源返回异常状态。")
                }
                val body = response.body ?: throw IOException("模型源没有返回文件。")
                val length = body.contentLength()
                if (length >= 0 && length != part.bytes - from) throw IOException("模型文件大小不匹配。")

                currentCoroutineContext().ensureActive()
                RandomAccessFile(partial, "rw").use { output ->
                    var position = start + from
                    output.setLength(position)
                    output.seek(position)
                    val end = start + part.bytes
                    val input = body.byteStream()
                    val buffer = ByteArray(BUFFER_BYTES)
                    while (position < end) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer, 0, minOf(buffer.size.toLong(), end - position).toInt())
                        if (count < 0) throw IOException("语音模型下载中断。")
                        output.write(buffer, 0, count)
                        position += count
                        progress(position)
                    }
                    if (input.read() != -1) {
                        // Keep the preceding pieces but discard this response, which exceeded its declared range.
                        output.setLength(start + from)
                        throw IOException("模型源返回的数据超过预期大小。")
                    }
                    output.fd.sync()
                }
            }
        } finally {
            cancelCall.cancel()
        }
    }

    private suspend fun matches(file: File, asset: SpeechAsset, onRead: (Long) -> Unit = {}): Boolean {
        if (!file.isFile || file.length() != asset.bytes) return false
        val hash = MessageDigest.getInstance("SHA-256")
        onRead(0)
        file.inputStream().use { input ->
            val buffer = ByteArray(BUFFER_BYTES)
            var checked = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
                checked += count
                onRead(checked)
            }
        }
        return digestHex(hash) == asset.sha256
    }

    private fun digestHex(digest: MessageDigest): String = digest.digest().joinToString("") { "%02x".format(it) }

    private suspend fun acquireFileLock(channel: FileChannel): FileLock {
        while (true) {
            currentCoroutineContext().ensureActive()
            channel.tryLock()?.let { return it }
            delay(100)
        }
    }

    private fun createDirectory(directory: File) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("无法创建语音模型目录。")
        }
    }

    private fun deleteIfPresent(file: File) {
        if (file.exists() && !file.delete()) throw IOException("无法移除损坏的语音模型文件。")
    }

    private companion object {
        const val BUFFER_BYTES = 128 * 1024
        const val PROGRESS_INTERVAL_NANOS = 100_000_000L
        const val READY_MARKER = ".verified"
        const val MAX_UNPACKED_BYTES = 512L * 1024 * 1024
        val locks = SpeechLanguage.entries.associateWith { Mutex() }
        val client = OkHttpClient.Builder()
            .followSslRedirects(false)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}

internal data class SpeechPart(val url: String, val bytes: Long)

internal data class SpeechAsset(
    val name: String,
    val bytes: Long,
    val sha256: String,
    val sources: List<List<SpeechPart>>,
)

internal data class SpeechArchive(val download: SpeechAsset, val entries: Map<String, String>)

internal data class SpeechModel(val id: String, val files: List<SpeechAsset>, val archive: SpeechArchive? = null)

private const val EN_ARCHIVE_BYTES = 310_414_022L
private const val EN_PACKAGE = "sherpa-onnx-streaming-zipformer-en-2023-06-26"
private const val KO_REPO = "k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16"
private const val RU_REPO = "csukuangfj/sherpa-onnx-streaming-zipformer-small-ru-vosk-int8-2025-08-16"
private const val KO_MIRROR = "https://nokdupark.github.io/sherpa-ko-assets/model"
private const val JA_CDN = "https://download.moonshine.ai/model/tiny-streaming-ja/quantized_26_08_23"

private fun sherpa(
    repo: String,
    filename: String,
    publishedName: String,
    bytes: Long,
    sha256: String,
    mirrorParts: List<SpeechPart> = emptyList(),
) = SpeechAsset(
    filename,
    bytes,
    sha256,
    buildList {
        add(listOf(SpeechPart("https://huggingface.co/$repo/resolve/main/$publishedName", bytes)))
        add(listOf(SpeechPart("https://hf-mirror.com/$repo/resolve/main/$publishedName", bytes)))
        if (mirrorParts.isNotEmpty()) add(mirrorParts)
    },
)

private fun moonshine(filename: String, bytes: Long, sha256: String) =
    SpeechAsset(filename, bytes, sha256, listOf(listOf(SpeechPart("$JA_CDN/$filename", bytes))))

private val speechCatalog = mapOf(
    SpeechLanguage.EN to SpeechModel(
        "en-zipformer2-2023-06-26",
        listOf(
            SpeechAsset("encoder.onnx", 70_108_816, "5022b2eca5b19d1bc104fcf33e26bc32604b7df553cd2e1f62e31dc7b05e9c87", emptyList()),
            SpeechAsset("decoder.onnx", 2_093_080, "85914f840b71110487ece7a30ebd0bd4b8fb5c2623215bba3aa5ab4c138fc591", emptyList()),
            SpeechAsset("joiner.onnx", 259_416, "abd5e30f3f16fc510605c6029dba33f10e4386bd75c5bdc30cf94076864db10d", emptyList()),
            SpeechAsset("tokens.txt", 5_048, "49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb", emptyList()),
        ),
        // The release archive contains the benchmarked export. The same names on Hugging Face have different weights.
        SpeechArchive(
            SpeechAsset(
                "$EN_PACKAGE.tar.bz2",
                EN_ARCHIVE_BYTES,
                "639e25b578e9e997131402199419c13a941f8e4e198e2da1ce57dbf5cf401282",
                listOf(
                    listOf(SpeechPart(
                        "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$EN_PACKAGE.tar.bz2",
                        EN_ARCHIVE_BYTES,
                    )),
                    listOf(SpeechPart(
                        "https://hf-mirror.com/xumo/onnx_models/resolve/main/$EN_PACKAGE.tar.bz2",
                        EN_ARCHIVE_BYTES,
                    )),
                ),
            ),
            mapOf(
                "encoder.onnx" to "$EN_PACKAGE/encoder-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                "decoder.onnx" to "$EN_PACKAGE/decoder-epoch-99-avg-1-chunk-16-left-128.onnx",
                "joiner.onnx" to "$EN_PACKAGE/joiner-epoch-99-avg-1-chunk-16-left-128.int8.onnx",
                "tokens.txt" to "$EN_PACKAGE/tokens.txt",
            ),
        ),
    ),
    SpeechLanguage.JA to SpeechModel("ja-moonshine-tiny-streaming-2026-08-23", listOf(
        moonshine("adapter.ort", 1_318_472, "25f302e6203028e487d1b1f93db6fe5baf587373498062190160de70e0c4ae58"),
        moonshine("cross_kv.ort", 1_288_120, "170ee70aeb3c82fd067193add0d1a8619cd16d4de80a5e0239dac12d956e8575"),
        moonshine("decoder_kv.ort", 19_717_336, "ccc047610727f9fe039212a0b2370a7f970e80776376a229181a76998ff5af20"),
        moonshine("encoder.ort", 7_772_792, "6420c180be55732d10db7a85f8966237bbbeee3b47addab4790ed81c22dde2cf"),
        moonshine("frontend.model.ort", 27_608, "c6fdee4c81d421617b9571e43cf952dc1e7e4f45d0cb1dbf13104ee8af4ffd45"),
        moonshine("frontend.weights.ort", 2_093_288, "673a7177f030da9ce948daa1af44ec5425b6f0825348aacb80f6a01c18e42a07"),
        moonshine("streaming_config.json", 509, "d31afd7c2dd5ee9ae3fa232312c5b42cb3e4fe1c6e9c53d885f2bea63023790a"),
        moonshine("tokenizer.bin", 101_836, "9f2599f20c3a9b03d79dbe122e443647c6589ce8e5c73e65e5c5d6f73485d5de"),
    )),
    SpeechLanguage.KO to SpeechModel("ko-zipformer-2024-06-16", listOf(
        sherpa(KO_REPO, "encoder.onnx", "encoder-epoch-99-avg-1.int8.onnx", 126_968_852,
            "8d0b1aa24fbedd4e3948564ab7facd151b8ce9b0c48fc987c541de2de3af5697", listOf(
                SpeechPart("$KO_MIRROR/encoder.int8.onnx.part-aa", 83_886_080),
                SpeechPart("$KO_MIRROR/encoder.int8.onnx.part-ab", 43_082_772),
            )),
        sherpa(KO_REPO, "decoder.onnx", "decoder-epoch-99-avg-1.onnx", 11_309_084,
            "b29cfb4575141e50a30a22b2c4579934f3d4f45b83c9c8c08c3aef5a3fa7abfc",
            listOf(SpeechPart("$KO_MIRROR/decoder.onnx", 11_309_084))),
        sherpa(KO_REPO, "joiner.onnx", "joiner-epoch-99-avg-1.int8.onnx", 2_581_421,
            "128b80a66a1f718488af8560f9d15895109b99ff3e573f0a0130e03774ef1ced",
            listOf(SpeechPart("$KO_MIRROR/joiner.int8.onnx", 2_581_421))),
        sherpa(KO_REPO, "tokens.txt", "tokens.txt", 60_246,
            "016bdf0965029263b7ad01b742366ee542ef0bef38261510e8176ff6f2e9e668",
            listOf(SpeechPart("$KO_MIRROR/tokens.txt", 60_246))),
    )),
    SpeechLanguage.RU to SpeechModel("ru-zipformer2-2025-08-16", listOf(
        sherpa(RU_REPO, "encoder.onnx", "encoder.int8.onnx", 26_214_060,
            "e0db705e94ec35d803b1df4f40cda23d064e1142977c80ab288430b109777a9d"),
        sherpa(RU_REPO, "decoder.onnx", "decoder.onnx", 2_093_080,
            "89b3088a9e20e1ef7f2e85ce1a3478afe6a9c4ac57369cabcc4beb8e95328ea0"),
        sherpa(RU_REPO, "joiner.onnx", "joiner.int8.onnx", 259_417,
            "b55784b071ab7512eab4c7c44e4f5478284ef33c83562cc6a249b972515a31e5"),
        sherpa(RU_REPO, "tokens.txt", "tokens.txt", 6_388,
            "93bbbc0bae6b78c0bbb743d4aa9fded3bb5ff3aac5f0200e3a769a5a05e0fdf6"),
    )),
)
