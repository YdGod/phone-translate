package com.screentranslator.app.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

internal class HunyuanModel(context: Context) {
    private val app = context.applicationContext
    val file = File(app.filesDir, "hy-mt2-1.8b-stq.gguf")
    val installed: Boolean get() = file.isFile && file.length() == SIZE

    suspend fun download() = withContext(Dispatchers.IO) {
        installation.withLock {
            if (installed) return@withLock
            val request = Request.Builder().url(DOWNLOAD_URL).build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw TranslationApiException("魔搭下载失败（${response.code}），请重试或从本地导入。")
                val body = response.body ?: throw TranslationApiException("魔搭未返回模型文件。")
                install(body.byteStream())
            }
        }
    }

    suspend fun importFile(uri: Uri) = withContext(Dispatchers.IO) {
        installation.withLock {
            val source = app.contentResolver.openInputStream(uri)
                ?: throw TranslationApiException("无法打开模型文件。")
            source.use { install(it) }
        }
    }

    private suspend fun install(input: InputStream) {
        val temporary = File.createTempFile("hy-mt2-", ".tmp", file.parentFile)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            val buffer = ByteArray(512 * 1024)
            temporary.outputStream().use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    written += count
                    if (written > SIZE) throw wrongModel()
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            val tag = if (written == SIZE) modelTags[hash] else null
            if (tag == null) throw wrongModel()
            rewriteTypeTags(temporary, tag)
            currentCoroutineContext().ensureActive()
            Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            app.sendBroadcast(Intent(SettingsRepository.ACTION_SETTINGS_CHANGED).setPackage(app.packageName))
        } finally {
            temporary.delete()
        }
    }

    private fun rewriteTypeTags(model: File, oldTag: Int) {
        // Verified original GGUF variants use different enum numbers for the same STQ1_0 tensors.
        // The runner's tag is 43. Read and rewrite exactly the header, before the first payload byte.
        RandomAccessFile(model, "rw").use { io ->
            val header = ByteArray(5_090_208)
            io.readFully(header)
            val reader = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            reader.position(8)
            val tensors = reader.long.toInt()
            val keys = reader.long.toInt()
            fun shift(bytes: Int) { reader.position(reader.position() + bytes) }
            fun skipString() = shift(reader.long.toInt())
            val sizes = intArrayOf(1, 1, 2, 2, 4, 4, 4, 1, 0, 0, 8, 8, 8)
            fun skipValue(type: Int) {
                when (type) {
                    8 -> skipString()
                    9 -> {
                        val item = reader.int
                        val count = reader.long.toInt()
                        if (sizes[item] > 0) shift(sizes[item] * count)
                        else repeat(count) { skipValue(item) }
                    }
                    else -> shift(sizes[type])
                }
            }
            repeat(keys) { skipString(); skipValue(reader.int) }
            var changed = 0
            repeat(tensors) {
                skipString()
                val dimensions = reader.int
                shift(dimensions * Long.SIZE_BYTES)
                val tagPosition = reader.position()
                if (reader.int == oldTag) {
                    reader.putInt(tagPosition, 43)
                    changed++
                }
                shift(Long.SIZE_BYTES)
            }
            if (changed != 224) throw wrongModel()
            io.seek(0)
            io.write(header)
        }
    }

    private fun wrongModel() = TranslationApiException("模型文件不完整或版本不符，请下载或导入官方 Hy-MT2 1.8B 1.25-bit GGUF。")

    companion object {
        private const val SIZE = 461_860_800L
        const val DOWNLOAD_URL = "https://modelscope.cn/api/v1/models/AngelSlim/Hy-MT2-1.8B-1.25Bit-GGUF/repo?Revision=master&FilePath=Hy-MT2-1.8B-1.25Bit.gguf"
        val supportedDevice: Boolean get() = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" }
        private val modelTags = mapOf(
            "cc497fe8f033b52b3b8b00a7669e9661435432f9d4cd43f7ed24400c01507a93" to 42,
            "13a33fc4f72d5c92c439a65fd343696de4ccd0485bca84de2712bc0d8cc4e773" to 40,
        )
        private val installation = Mutex()
        private val http = OkHttpClient.Builder().followSslRedirects(false).connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS).build()
    }
}
