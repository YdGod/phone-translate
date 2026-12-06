package com.screentranslator.app.voice

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpeechModelsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun resumesAcrossSplitSourceAndCommitsOnceForConcurrentRequests() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 2-3/4").setBody("cd"))
            server.enqueue(MockResponse().setBody("efgh"))
            val root = temporary.newFolder()
            val staging = File(root, ".$MODEL_ID.staging").apply { mkdir() }
            File(staging, ".$NAME.part").writeText("ab")
            val models = repository(root, "abcdefgh", listOf(listOf(
                SpeechPart(server.url("/first").toString(), 4),
                SpeechPart(server.url("/second").toString(), 4),
            )))
            val first = async { installCheckingProgress(models) }
            val second = async { installCheckingProgress(models) }
            first.await()
            second.await()

            assertEquals("abcdefgh", File(models.modelDirectory(SpeechLanguage.EN), NAME).readText())
            assertTrue(models.isInstalled(SpeechLanguage.EN))
            assertFalse(staging.exists())
            assertEquals(2, server.requestCount)
            assertEquals("bytes=2-", server.takeRequest().getHeader("Range"))
            assertNull(server.takeRequest().getHeader("Range"))
        }
    }

    @Test
    fun rejectsSameSizeCorruptionAndInstallsVerifiedMirror() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("zzzz"))
            server.enqueue(MockResponse().setBody("good"))
            val models = repository(temporary.newFolder(), "good", listOf(
                listOf(SpeechPart(server.url("/bad").toString(), 4)),
                listOf(SpeechPart(server.url("/mirror").toString(), 4)),
            ))

            installCheckingProgress(models)

            assertEquals("good", File(models.modelDirectory(SpeechLanguage.EN), NAME).readText())
            assertEquals("/bad", server.takeRequest().path)
            assertEquals("/mirror", server.takeRequest().path)
        }
    }

    @Test
    fun unfinishedInstallResumesWhenServerRequiresAFullResponse() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setHeader("Content-Range", "bytes 2-3/4")
                .setResponseCode(206).setBody("od").setHeader("Content-Length", 3))
            server.enqueue(MockResponse().setBody("good"))
            val root = temporary.newFolder()
            val staging = File(root, ".$MODEL_ID.staging").apply { mkdir() }
            File(staging, ".$NAME.part").writeText("go")
            val models = repository(root, "good", listOf(listOf(SpeechPart(server.url("/file").toString(), 4))))

            val failure = runCatching { installCheckingProgress(models) }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertFalse(models.isInstalled(SpeechLanguage.EN))
            assertEquals("go", File(staging, ".$NAME.part").readText())

            installCheckingProgress(models)
            assertEquals("good", File(models.modelDirectory(SpeechLanguage.EN), NAME).readText())
            assertEquals("bytes=2-", server.takeRequest().getHeader("Range"))
            assertEquals("bytes=2-", server.takeRequest().getHeader("Range"))
        }
    }

    @Test
    fun archiveInstallsOnlyRegisteredEntriesAndRemovesDownload() = runBlocking<Unit> {
        MockWebServer().use { server ->
            server.start()
            val packed = ByteArrayOutputStream()
            val member = "model/encoder.quant.onnx"
            val modelBytes = "official model".toByteArray()
            TarArchiveOutputStream(BZip2CompressorOutputStream(packed)).use { tar ->
                for ((name, bytes) in listOf("../unregistered" to "discard this".toByteArray(), member to modelBytes)) {
                    val entry = TarArchiveEntry(name).apply { size = bytes.size.toLong() }
                    tar.putArchiveEntry(entry)
                    tar.write(bytes)
                    tar.closeArchiveEntry()
                }
            }
            val archiveBytes = packed.toByteArray()
            server.enqueue(MockResponse().setBody(Buffer().write(archiveBytes)))
            val archiveSources = listOf(listOf(SpeechPart(server.url("/archive").toString(), archiveBytes.size.toLong())))
            val archive = SpeechArchive(asset("archive.tar.bz2", archiveBytes, archiveSources), mapOf(NAME to member))
            val model = SpeechModel(MODEL_ID, listOf(asset(NAME, modelBytes, emptyList())), archive)
            val root = temporary.newFolder()
            val models = SpeechModels(root, OkHttpClient(), mapOf(SpeechLanguage.EN to model))
            val progress = mutableListOf<SpeechModelProgress>()

            models.download(SpeechLanguage.EN) { update: SpeechModelProgress ->
                assertFalse(models.isInstalled(SpeechLanguage.EN))
                progress += update
            }

            assertEquals(SpeechModelStage.entries, progress.map { it.stage }.distinct())
            assertTrue(progress.any { it.stage == SpeechModelStage.VERIFYING && it.bytes == it.total })
            assertTrue(models.isInstalled(SpeechLanguage.EN))
            val installed = models.modelDirectory(SpeechLanguage.EN)
            assertEquals(setOf(NAME, ".verified"), installed.list().orEmpty().toSet())
            assertEquals("official model", File(installed, NAME).readText())
            assertFalse(File(root, "unregistered").exists())
            assertFalse(File(root, ".$MODEL_ID.staging").exists())
        }
    }

    private suspend fun installCheckingProgress(models: SpeechModels) {
        models.download(SpeechLanguage.EN) { downloaded, total ->
            assertEquals(downloaded == total, models.isInstalled(SpeechLanguage.EN))
        }
    }

    private fun repository(root: File, content: String, sources: List<List<SpeechPart>>): SpeechModels {
        val model = SpeechModel(MODEL_ID, listOf(asset(NAME, content.toByteArray(), sources)))
        return SpeechModels(root, OkHttpClient(), mapOf(SpeechLanguage.EN to model))
    }

    private fun asset(name: String, bytes: ByteArray, sources: List<List<SpeechPart>>): SpeechAsset {
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return SpeechAsset(name, bytes.size.toLong(), hash, sources)
    }

    private companion object {
        const val MODEL_ID = "test-model"
        const val NAME = "encoder.onnx"
    }
}
