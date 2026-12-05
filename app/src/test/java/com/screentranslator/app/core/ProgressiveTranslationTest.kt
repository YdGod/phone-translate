package com.screentranslator.app.core

import android.graphics.Rect
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProgressiveTranslationTest {
    @Test fun showsFirstTranslationWhileOtherScriptRecognitionIsStillRunning() = runTest {
        val finishOcr = CompletableDeferred<Unit>()
        val first = block("Hello", 0)
        val second = block("こんにちは", 60)
        val states = mutableListOf<TranslationProgress>()
        val calls = mutableListOf<List<String>>()
        val pipeline = ProgressiveTranslation(TranslationMemory()) { testScheduler.currentTime }
        val result = async {
            pipeline.run(
                recognize = { emit ->
                    emit(listOf(first))
                    finishOcr.await()
                    emit(listOf(first, second))
                    listOf(first, second)
                },
                translate = { texts, emit ->
                    calls += texts
                    translated(texts, emit)
                },
                onProgress = { states += it },
            )
        }
        runCurrent()

        assertFalse("OCR is blocked, so the whole page must still be pending", result.isCompleted)
        val early = states.last()
        assertEquals("译:Hello", early.blocks.single().translated)
        assertFalse(early.ocrComplete)
        assertFalse(early.complete)
        assertNotNull(early.firstResultMs)

        advanceTimeBy(400)
        finishOcr.complete(Unit)
        advanceUntilIdle()
        val final = result.await()
        assertTrue(final.complete)
        assertEquals(listOf(listOf("Hello"), listOf("こんにちは")), calls)
        assertEquals(listOf("译:Hello", "译:こんにちは"), final.blocks.map { it.translated })
        assertEquals(400L, final.ocrMs)
    }

    @Test fun continuesOcrWhileFirstNetworkRequestIsBlocked() = runTest {
        val networkStarted = CompletableDeferred<Unit>()
        val finishNetwork = CompletableDeferred<Unit>()
        val supplementSeen = CompletableDeferred<Unit>()
        val first = block("Open", 0)
        val second = block("日本語", 60)
        val states = mutableListOf<TranslationProgress>()
        val calls = mutableListOf<List<String>>()
        val result = async {
            ProgressiveTranslation(TranslationMemory()) { testScheduler.currentTime }.run(
                recognize = { emit ->
                    emit(listOf(first))
                    networkStarted.await()
                    emit(listOf(first, second))
                    supplementSeen.complete(Unit)
                    listOf(first, second)
                },
                translate = { texts, emit ->
                    calls += texts
                    if (texts == listOf("Open")) {
                        networkStarted.complete(Unit)
                        finishNetwork.await()
                    }
                    translated(texts, emit)
                },
                onProgress = { states += it },
            )
        }
        runCurrent()
        assertTrue("The second OCR pass must not wait for the API", supplementSeen.isCompleted)
        assertTrue(states.last().ocrComplete)
        assertEquals(listOf("Open", "日本語"), states.last().blocks.map { it.text })
        assertTrue(states.last().blocks.all { it.translated.isEmpty() })
        assertFalse(result.isCompleted)

        advanceTimeBy(500)
        finishNetwork.complete(Unit)
        advanceUntilIdle()
        assertTrue(result.await().complete)
        assertEquals(listOf(listOf("Open"), listOf("日本語")), calls)
        assertEquals(500L, result.await().requestWaitMs)
    }

    @Test fun lateTranslationOfReplacedOcrGuessNeverCoversCorrectedText() = runTest {
        val firstRequestStarted = CompletableDeferred<Unit>()
        val releaseWrongTranslation = CompletableDeferred<Unit>()
        val wrong = block("lll t1 HI", 0)
        val corrected = block("自动识别文字", 0)
        val states = mutableListOf<TranslationProgress>()
        val calls = mutableListOf<List<String>>()
        val result = async {
            ProgressiveTranslation(TranslationMemory()).run(
                recognize = { emit ->
                    emit(listOf(wrong))
                    firstRequestStarted.await()
                    emit(listOf(corrected))
                    listOf(corrected)
                },
                translate = { texts, emit ->
                    calls += texts
                    if (texts == listOf(wrong.text)) {
                        firstRequestStarted.complete(Unit)
                        releaseWrongTranslation.await()
                    }
                    translated(texts, emit)
                },
                onProgress = { states += it },
            )
        }
        runCurrent()
        assertEquals(corrected.text, states.last().blocks.single().text)
        releaseWrongTranslation.complete(Unit)
        advanceUntilIdle()

        assertTrue(states.none { state -> state.blocks.any { it.translated == "译:${wrong.text}" } })
        assertEquals("译:${corrected.text}", result.await().blocks.single().translated)
        assertEquals(listOf(listOf(wrong.text), listOf(corrected.text)), calls)
    }

    @Test fun repeatedModelReadingsAndNoNewSupplementDoNotRetranslateOrEraseExistingResult() = runTest {
        val translatedOnce = CompletableDeferred<Unit>()
        val first = block("Hello world", 0)
        val revisedGeometry = first.copy(bounds = Rect(1, 0, 201, 40), geometry = TextGeometry.fromBounds(Rect(1, 0, 201, 40)))
        val calls = mutableListOf<List<String>>()
        val states = mutableListOf<TranslationProgress>()
        val result = ProgressiveTranslation(TranslationMemory()).run(
            recognize = { emit ->
                emit(listOf(first))
                translatedOnce.await()
                // Each pass emits its cumulative selection. No added text keeps the same block.
                repeat(3) { emit(listOf(revisedGeometry)) }
                listOf(revisedGeometry)
            },
            translate = { texts, emit ->
                calls += texts
                translated(texts, emit)
            },
            onProgress = { state ->
                states += state
                if (state.blocks.any { it.translated.isNotBlank() }) translatedOnce.complete(Unit)
            },
        )

        assertEquals(listOf(listOf("Hello world")), calls)
        val firstVisible = states.indexOfFirst { it.blocks.single().translated.isNotBlank() }
        assertTrue(firstVisible >= 0)
        assertTrue(states.drop(firstVisible).all { it.blocks.single().translated == "译:Hello world" })
        assertEquals(1, result.blocks.single().bounds.left)
        assertTrue(result.complete)
    }

    @Test fun memoryReusesMatchingNeighboursButDoesNotReuseAmbiguousTextFromDifferentContext() = runTest {
        val memory = TranslationMemory()
        val calls = mutableListOf<List<String>>()
        suspend fun page(texts: List<String>): TranslationProgress {
            val source = texts.mapIndexed { index, text -> block(text, index * 60) }
            return ProgressiveTranslation(memory).run(
                recognize = { source },
                translate = { batch, emit ->
                    calls += batch
                    translated(batch, emit)
                },
                onProgress = {},
            )
        }

        page(listOf("Music player", "Play", "Track"))
        val cached = page(listOf("Music player", "Play", "Track"))
        assertEquals(1, calls.size)
        assertTrue(cached.complete)
        assertEquals("译:Play", cached.blocks[1].translated)

        page(listOf("Theatre", "Play", "Actors"))
        assertEquals("The ambiguous word needs translation in its new source context", 2, calls.size)
        assertTrue(calls.last().contains("Play"))
        memory.clear()
        page(listOf("Theatre", "Play", "Actors"))
        assertEquals("Settings/session invalidation clears cached translations", 3, calls.size)
    }

    @Test fun cancellationStopsBothProducersAndPreventsAnyLaterProgress() = runTest {
        val ocrStarted = CompletableDeferred<Unit>()
        val networkStarted = CompletableDeferred<Unit>()
        var ocrCancelled = false
        var networkCancelled = false
        val states = mutableListOf<TranslationProgress>()
        val result = async {
            ProgressiveTranslation(TranslationMemory()).run(
                recognize = { emit ->
                    try {
                        emit(listOf(block("Cancel this page", 0)))
                        ocrStarted.complete(Unit)
                        awaitCancellation()
                    } finally { ocrCancelled = true }
                },
                translate = { _, _ ->
                    try {
                        networkStarted.complete(Unit)
                        awaitCancellation()
                    } finally { networkCancelled = true }
                },
                onProgress = { states += it },
            )
        }
        runCurrent()
        assertTrue(ocrStarted.isCompleted)
        assertTrue(networkStarted.isCompleted)
        val beforeCancel = states.size
        result.cancelAndJoin()
        advanceTimeBy(10_000)
        runCurrent()

        assertTrue(ocrCancelled)
        assertTrue(networkCancelled)
        assertTrue(result.isCancelled)
        assertEquals(beforeCancel, states.size)
    }

    @Test fun networkFailureKeepsAlreadyPublishedPartialTranslationAndDoesNotClaimCompletion() = runTest {
        val firstVisible = CompletableDeferred<Unit>()
        val failure = IOException("second batch failed")
        val states = mutableListOf<TranslationProgress>()
        val outcome = runCatching {
            ProgressiveTranslation(TranslationMemory()).run(
                recognize = { listOf(block("First", 0), block("Second", 60)) },
                translate = { _, emit ->
                    emit(mapOf(0 to "第一"))
                    firstVisible.await()
                    throw failure
                },
                onProgress = { state ->
                    states += state
                    if (state.blocks.firstOrNull()?.translated == "第一") firstVisible.complete(Unit)
                },
            )
        }

        val observed = outcome.exceptionOrNull()
        assertTrue(observed is IOException)
        assertEquals(failure.message, observed?.message)
        // Coroutine stacktrace recovery may copy an exception and retain the original as cause.
        assertTrue(observed === failure || generateSequence(observed?.cause) { it.cause }.any { it === failure })
        assertEquals("第一", states.last().blocks[0].translated)
        assertEquals("", states.last().blocks[1].translated)
        assertTrue(states.none { it.complete })
    }

    @Test fun emptyPageFinishesWithoutAnApiRequest() = runTest {
        var requests = 0
        val result = ProgressiveTranslation(TranslationMemory()).run(
            recognize = { emit -> emit(emptyList()); emptyList() },
            translate = { texts, emit -> requests++; translated(texts, emit) },
            onProgress = {},
        )
        assertTrue(result.complete)
        assertTrue(result.blocks.isEmpty())
        assertEquals(0, requests)
    }

    @Test fun whollySupersededApiRequestIsCancelledAndCorrectedTextStartsWithoutWaiting() = runTest {
        val wrong = block("lll t1 HI", 0)
        val corrected = block("自动识别文字", 0)
        val obsoleteStarted = CompletableDeferred<Unit>()
        var obsoleteCancelled = false
        var correctedStarted = false
        val states = mutableListOf<TranslationProgress>()
        val result = withTimeout(1000) {
            ProgressiveTranslation(TranslationMemory()).run(
                recognize = { emit ->
                    emit(listOf(wrong))
                    obsoleteStarted.await()
                    listOf(corrected)
                },
                translate = { texts, emit ->
                    if (texts == listOf(wrong.text)) {
                        try {
                            obsoleteStarted.complete(Unit)
                            // There is no release signal: only cancellation can finish this request.
                            awaitCancellation()
                        } finally { obsoleteCancelled = true }
                    } else {
                        assertEquals(listOf(corrected.text), texts)
                        correctedStarted = true
                        translated(texts, emit)
                    }
                },
                onProgress = { states += it },
            )
        }

        assertTrue(obsoleteCancelled)
        assertTrue(correctedStarted)
        assertTrue(result.complete)
        assertEquals("译:${corrected.text}", result.blocks.single().translated)
        assertTrue(states.none { state -> state.blocks.any { it.text == wrong.text && it.translated.isNotBlank() } })
    }

    @Test fun independentlyCancelledRecognizerOrApiEndsThePageWithoutHangingTheParent() = runTest {
        for (cancelRecognizer in listOf(true, false)) {
            val cancellation = CancellationException(if (cancelRecognizer) "OCR task cancelled" else "API task cancelled")
            val states = mutableListOf<TranslationProgress>()
            val failure = withTimeout(1000) {
                runCatching {
                    ProgressiveTranslation(TranslationMemory()).run(
                        recognize = {
                            if (cancelRecognizer) throw cancellation
                            listOf(block("Hello", 0))
                        },
                        translate = { _, _ -> throw cancellation },
                        onProgress = { states += it },
                    )
                }.exceptionOrNull()
            }
            assertTrue(failure is CancellationException)
            assertEquals(cancellation.message, failure?.message)
            assertTrue(states.none { it.complete })
            currentCoroutineContext().ensureActive()
        }
    }

    @Test fun provisionalFirstPassContextIsNotWrittenToCrossPageMemory() = runTest {
        val memory = TranslationMemory()
        val firstVisible = CompletableDeferred<Unit>()
        val bank = block("Bank", 0)
        val account = block("Account", 60)
        val calls = mutableListOf<List<String>>()
        ProgressiveTranslation(memory).run(
            recognize = { emit ->
                emit(listOf(bank))
                firstVisible.await()
                listOf(bank, account)
            },
            translate = { texts, emit -> calls += texts; translated(texts, emit) },
            onProgress = { state ->
                if (state.blocks.firstOrNull()?.translated?.isNotBlank() == true) firstVisible.complete(Unit)
            },
        )
        assertEquals(listOf(listOf("Bank"), listOf("Account")), calls)

        val secondPage = ProgressiveTranslation(memory).run(
            recognize = { listOf(bank) },
            translate = { texts, emit -> calls += texts; translated(texts, emit) },
            onProgress = {},
        )
        assertTrue(secondPage.complete)
        assertEquals("A later standalone word cannot hit a provisional context from the previous page", 3, calls.size)
        assertEquals(listOf("Bank"), calls.last())
    }

    @Test fun cachedWordIsRetranslatedWhenSupplementalOcrChangesItsSourceContext() = runTest {
        val memory = TranslationMemory()
        val bank = block("Bank", 60)
        val river = block("River", 0)
        var requests = 0
        ProgressiveTranslation(memory).run(
            recognize = { listOf(bank) },
            translate = { _, emit -> requests++; emit(mapOf(0 to "银行")); listOf("银行") },
            onProgress = {},
        )
        val cachedVisible = CompletableDeferred<Unit>()
        val states = mutableListOf<TranslationProgress>()
        val result = ProgressiveTranslation(memory).run(
            recognize = { emit ->
                emit(listOf(bank))
                cachedVisible.await()
                listOf(river, bank)
            },
            translate = { texts, emit ->
                requests++
                assertEquals(listOf("River", "Bank"), texts)
                emit(mapOf(0 to "河流", 1 to "河岸"))
                listOf("河流", "河岸")
            },
            onProgress = { state ->
                states += state
                if (state.blocks.singleOrNull()?.translated == "银行") cachedVisible.complete(Unit)
            },
        )
        assertTrue(cachedVisible.isCompleted)
        assertEquals(2, requests)
        assertEquals("河岸", result.blocks[1].translated)
        assertTrue(states.filter { it.blocks.size == 2 }.none { it.blocks[1].translated == "银行" })
        assertTrue(result.complete)
    }

    @Test fun earlyApiTranslationIsNotCachedUnderNeighboursThatWereOnlyRecognizedLater() = runTest {
        val memory = TranslationMemory()
        val bank = block("Bank", 60)
        val river = block("River", 0)
        val firstVisible = CompletableDeferred<Unit>()
        val calls = mutableListOf<List<String>>()
        var bankRequests = 0
        suspend fun translate(texts: List<String>, emit: suspend (Map<Int, String>) -> Unit): List<String> {
            calls += texts
            val output = texts.map { text ->
                if (text == "Bank") {
                    bankRequests++
                    if (bankRequests == 1) "银行" else "河岸"
                } else "河流"
            }
            emit(output.withIndex().associate { it.index to it.value })
            return output
        }
        ProgressiveTranslation(memory).run(
            recognize = { emit ->
                emit(listOf(bank))
                firstVisible.await()
                listOf(river, bank)
            },
            translate = ::translate,
            onProgress = { state ->
                if (state.blocks.singleOrNull()?.translated == "银行") firstVisible.complete(Unit)
            },
        )
        assertEquals(listOf(listOf("Bank"), listOf("River")), calls)

        val nextPage = ProgressiveTranslation(memory).run(
            recognize = { listOf(river, bank) },
            translate = ::translate,
            onProgress = {},
        )
        assertEquals("The first pass did not know River, so its Bank translation cannot satisfy that cache key",
            listOf(listOf("Bank"), listOf("River"), listOf("Bank")), calls)
        assertEquals(listOf("河流", "河岸"), nextPage.blocks.map { it.translated })

        ProgressiveTranslation(memory).run(
            recognize = { listOf(river, bank) },
            translate = ::translate,
            onProgress = {},
        )
        assertEquals("Translations made with stable source neighbours are reusable", 3, calls.size)
    }

    private fun block(text: String, top: Int) = ScreenText(text, Rect(0, top, 200, top + 40), 0, 0, 20f)

    private suspend fun translated(texts: List<String>, emit: suspend (Map<Int, String>) -> Unit): List<String> {
        val values = texts.map { "译:$it" }
        emit(values.withIndex().associate { it.index to it.value })
        return values
    }
}
