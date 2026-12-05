package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

class OcrEngine(private val enhanceOcr: Boolean = true, private val mangaOcr: MangaOcrRecognizer? = null) {
    private val recognizers = mutableMapOf<String, TextRecognizer>()
    private val mutex = Mutex()
    private val priority = OcrScriptPriority()
    @Volatile var lastScriptOrder: List<String> = SCRIPTS
        private set
    @Volatile var lastEnhancementSummary: String = "尚未补充识别"
        private set
    /** Test-only observer; never set by the app service and never writes screen content to diagnostics. */
    internal var enhancementTrace: ((String, List<Pair<ScreenText, Float>>) -> Unit)? = null
    /** Instrumentation only. Never enabled by the service or written to production diagnostics. */
    internal var mangaTrace: ((MangaOcrGate.Proposal, MangaOcrRecognizer.Result?, Boolean) -> Unit)? = null

    suspend fun recognize(bitmap: Bitmap, script: String, region: String): List<ScreenText> = mutex.withLock {
        recognizeRegion(bitmap, if (script in SCRIPTS) listOf(script) else SCRIPTS, region)
    }

    /** Each callback replaces the preceding cumulative snapshot; it is not a list of additions.
     * The consumer may enqueue translation and return while the remaining recognizers run.
     * All passes use this same original bitmap, never a screenshot of newly painted translations.
     */
    suspend fun recognizeProgressively(bitmap: Bitmap, region: String, script: String = "auto",
        onProgress: suspend (List<ScreenText>) -> Unit): List<ScreenText> = mutex.withLock {
        recognizeRegion(bitmap, if (script in SCRIPTS) listOf(script) else priority.orderedScripts(), region, onProgress)
    }

    /** Check the already-cropped region on each capture without running still-image recovery passes. */
    internal suspend fun recognizeRegionFrame(crop: Bitmap, screenWidth: Int, screenHeight: Int,
        script: String): List<ScreenText> = mutex.withLock {
        val scripts = if (script in SCRIPTS) listOf(script) else priority.orderedScripts()
        OcrInput.prepare(crop, screenWidth, screenHeight).use { input ->
            recognizeInput(crop, input, scripts, "full", basePassOnly = true)
        }
    }

    private suspend fun recognizeRegion(bitmap: Bitmap, scripts: List<String>, region: String,
        onProgress: (suspend (List<ScreenText>) -> Unit)? = null): List<ScreenText> {
        val crop = NormalizedCaptureRegion.decode(region)?.bounds(bitmap.width, bitmap.height)
        val source = crop?.let { Bitmap.createBitmap(bitmap, it.left, it.top, it.width(), it.height()) } ?: bitmap
        return try {
            OcrInput.prepare(source, bitmap.width, bitmap.height).use { input ->
                if (crop == null) {
                    recognizeInput(source, input, scripts, region, onProgress)
                } else {
                    // Keep every OCR and cleanup pass inside the crop. Restore screen offsets
                    // before returning both progressive results and the final merge.
                    fun restore(blocks: List<ScreenText>) = if (crop.left == 0 && crop.top == 0) blocks else
                        blocks.map { it.offsetFromCrop(crop.left, crop.top) }
                    val progress: (suspend (List<ScreenText>) -> Unit)? =
                        if (onProgress == null) null else { blocks -> onProgress(restore(blocks)) }
                    restore(recognizeInput(source, input, scripts, "full", progress))
                }
            }
        } finally {
            if (source !== bitmap) source.recycle()
        }
    }

    private suspend fun recognizeInput(bitmap: Bitmap, input: OcrInput, scripts: List<String>, region: String,
        onProgress: (suspend (List<ScreenText>) -> Unit)? = null, basePassOnly: Boolean = false): List<ScreenText> {
        lastScriptOrder = scripts
        val fixedScript = scripts.singleOrNull()
        val area = FrameAnalysis.region(bitmap.width, bitmap.height, region)
        lastEnhancementSummary = "正在识别基础文字"
        val candidates = mutableListOf<OcrCandidate>()
        val confirmedVertical = mutableSetOf<ScreenText>()
        val colors = mutableMapOf<TextGeometry, Pair<Int, Int>>()
        val surfaces = mutableMapOf<SurfaceKey, TextSurface?>()
        var recoveryAttempts = 0
        var completed = 0
        var lastFailure: Exception? = null
        var lastProgress: List<ScreenText>? = null
        // Sequential processing limits memory/CPU and lets cancellation stop the next recognizer.
        for (candidateScript in scripts) {
            currentCoroutineContext().ensureActive()
            var succeeded = false
            val passCandidates = mutableListOf<OcrCandidate>()
            val passVertical = mutableSetOf<ScreenText>()
            try {
                val recognizer = recognizers.getOrPut(candidateScript) {
                    when (candidateScript) {
                        "chinese" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                        "japanese" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
                        "korean" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                        else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
                    }
                }
                // ML Kit retains the bitmap until completion, even after request cancellation.
                val result = withContext(NonCancellable) {
                    recognizer.process(InputImage.fromBitmap(input.bitmap, 0)).await()
                }
                currentCoroutineContext().ensureActive()
                val detected = withContext(Dispatchers.Default) { convert(result, input, bitmap, area, candidateScript) }
                enhancementTrace?.invoke("base/$candidateScript",detected.map { it.first.block to it.first.confidence })
                val recoveredTogether = mutableSetOf<ScreenText>()
                if (!basePassOnly && candidateScript == "japanese") {
                    val possibleColumns = detected.filter { (candidate, _) ->
                        candidate.block.writingDirection == WritingDirection.VERTICAL &&
                            candidate.confidence < .8f && candidate.block.text.codePoints().filter { VerticalTextRecovery.isCjk(it) }.count() >= 2
                    }
                    val byBlock = possibleColumns.associateBy { it.first.block }
                    for (group in VerticalTextGrouping.proposeGroups(possibleColumns.map { it.first.block })) {
                        if (group.size !in 2..4 || recoveryAttempts + group.size > 12) continue
                        recoveryAttempts += group.size
                        val recovered = try {
                            VerticalTextRecovery.recognizeColumns(input.bitmap, group.map { byBlock.getValue(it).second }, recognizer,
                                group.map { byBlock.getValue(it).first.confidence }.average().toFloat(), allowDarkBackground=enhanceOcr)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        if (recovered != null) {
                            val restoredBounds = input.bounds(recovered.bounds)
                            val originalParagraph = VerticalTextGrouping.groupConfirmedColumns(group).single()
                            val recoveredGlyph = input.bounds(Rect(0,0,1,kotlin.math.ceil(recovered.glyphHeight).toInt())).height().toFloat()
                            val paragraph = originalParagraph.copy(
                                text = recovered.text, bounds = restoredBounds, geometry = TextGeometry.fromBounds(restoredBounds), writingDirection = WritingDirection.VERTICAL,
                                // Touching successive glyphs form tall segmentation bands;
                                // they are not evidence that the source font became larger.
                                lineHeight=minOf(originalParagraph.lineHeight, recoveredGlyph),
                                lineCount=recovered.columnBounds.size.coerceAtLeast(1))
                            passCandidates += OcrCandidate(paragraph, candidateScript, recovered.confidence)
                            recoveredTogether += group
                        }
                    }
                }
                for ((candidate, detectedBox) in detected) {
                    if (candidate.block in recoveredTogether) continue
                    if (!basePassOnly && candidateScript == "japanese" && recoveryAttempts < 12 && candidate.confidence < .8f &&
                        candidate.block.writingDirection == WritingDirection.VERTICAL && candidate.block.text.codePoints().filter { VerticalTextRecovery.isCjk(it) }.count() >= 2) {
                        recoveryAttempts++
                        val recovered = try {
                            VerticalTextRecovery.recognize(input.bitmap, detectedBox, recognizer, candidate.confidence, allowDarkBackground=enhanceOcr)
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null } // An optional recovery must not discard the original pass.
                        if (recovered != null) {
                            val restoredBounds = input.bounds(recovered.bounds)
                            val restored = candidate.block.copy(text = recovered.text, bounds = restoredBounds,
                                geometry = TextGeometry.fromBounds(restoredBounds),
                                lineHeight=minOf(candidate.block.lineHeight,
                                    input.bounds(Rect(0,0,1,kotlin.math.ceil(recovered.glyphHeight).toInt())).height().toFloat()),
                                lineCount=recovered.columnBounds.size.coerceAtLeast(1))
                            passVertical += restored
                            passCandidates += OcrCandidate(restored, candidateScript, recovered.confidence)
                            continue
                        }
                    }
                    passCandidates += candidate
                }
                candidates += passCandidates
                confirmedVertical += passVertical
                completed++
                succeeded = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastFailure = e
            }
            // Consumer/merge failures must escape, rather than being mistaken for an OCR
            // model failure and silently retried by another script.
            if (succeeded && onProgress != null) {
                currentCoroutineContext().ensureActive()
                val progressive = mergedBlocks(bitmap,
                    candidates.filter { it.confidence >= OcrScriptPriority.MIN_CONFIDENCE }, confirmedVertical, colors, surfaces)
                if (progressive != lastProgress) {
                    onProgress(progressive)
                    lastProgress = progressive
                }
            }
        }
        if (completed == 0) throw IllegalStateException("本机文字识别未能启动，请重新开启翻译", lastFailure)
        if (basePassOnly) {
            lastEnhancementSummary = "选区跟随 · 基础识别"
            return mergedBlocks(bitmap, candidates, confirmedVertical, colors, surfaces)
        }
        var extraPasses = 0
        var extraCandidates = 0
        val views = mutableListOf<OcrCandidate>()
        val discoveryLocators = mutableListOf<OcrCandidate>()
        var discoveryPasses = 0
        if (enhanceOcr) {
            val plans = withContext(Dispatchers.Default) {
                OcrEnhancement.discoveryPlan(bitmap, candidates, region, fixedScript) +
                    OcrEnhancement.plan(bitmap, candidates, region, fixedScript)
            }
            lastEnhancementSummary = "正在补查细小及描边文字（${plans.size} 个局部/变换视图）"
            for (plan in plans) {
                currentCoroutineContext().ensureActive()
                // A previously loaded recognizer can be cached from a different mode.
                if (plan.script !in scripts) continue
                val recognizer = recognizers[plan.script] ?: continue
                var variant: OcrVariantInput? = null
                var acceptedInPass = false
                try {
                    withContext(Dispatchers.Default) { variant = OcrVariantInput.prepare(bitmap, plan.area, plan.mode, plan.scale) }
                    val frame = variant ?: continue
                    val raw = withContext(NonCancellable) { recognizer.process(InputImage.fromBitmap(frame.bitmap, 0)).await() }
                    currentCoroutineContext().ensureActive()
                    extraPasses++
                    val incoming = withContext(Dispatchers.Default) { convert(raw, frame, bitmap, area, plan.script).map { it.first } }
                    enhancementTrace?.invoke("${if (plan.discoveryBounds != null) "discovery/" else ""}${plan.script}/${plan.mode}/${plan.area.toShortString()}", incoming.map { it.block to it.confidence })
                    if (plan.discoveryBounds != null) {
                        discoveryPasses++
                        // These are locators only, not provisional text sent to translation.
                        // Existing MangaOcrGate still requires visible structure, native OCR
                        // support, character-count bounds and agreement with the generated text.
                        discoveryLocators += incoming.filter { candidate ->
                            candidate.confidence.isFinite() && candidate.confidence >= .2f &&
                                Rect.intersects(candidate.block.bounds, plan.discoveryBounds) &&
                                candidate.block.text.codePoints().filter { VerticalTextRecovery.isCjk(it) }.count() >= 2
                        }
                    }
                    val accepted = withContext(Dispatchers.Default) { OcrEnhancement.accept(candidates, incoming, views) }
                    views += incoming
                    candidates += accepted
                    extraCandidates += accepted.size
                    acceptedInPass = accepted.isNotEmpty()
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { /* Supplements may fail without discarding the normal passes. */ }
                finally { variant?.close() }
                // Consumer failures are not OCR failures and must not be swallowed.
                if (onProgress != null && acceptedInPass) {
                    val progressive = mergedBlocks(bitmap, candidates.filter { it.confidence >= OcrScriptPriority.MIN_CONFIDENCE }, confirmedVertical, colors, surfaces)
                    if (progressive != lastProgress) { onProgress(progressive); lastProgress = progressive }
                }
            }
        }
        var mangaAttempts = 0
        var mangaAccepted = 0
        val mangaRecognizer = mangaOcr?.takeIf { enhanceOcr && "japanese" in scripts }
        if (mangaRecognizer != null) {
            val blocks = mergedBlocks(bitmap, candidates, confirmedVertical, colors, surfaces)
            val proposals = try {
                withContext(Dispatchers.Default) {
                    MangaOcrGate.propose(bitmap, blocks + discoveryLocators.map { it.block }, candidates + views, area)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { emptyList() }
            for (proposal in proposals) {
                currentCoroutineContext().ensureActive()
                mangaAttempts++
                lastEnhancementSummary = "补充识别 $extraPasses 轮 · 漫画局部识别中 $mangaAttempts/${proposals.size}"
                // Use the original crop: reflowing glyph cells destroys contextual cues for this model.
                val recognized = mangaRecognizer.recognize(bitmap, proposal.cropBounds)
                // A partial intersection cannot authorize replacing a longer existing
                // paragraph. Keep it intact, including in the full-text panel.
                val replacementBounds = Rect(proposal.textBounds).apply { inset(-2, -2) }
                val proposalBlock = ScreenText("", Rect(proposal.textBounds), 0, 0, proposal.glyphHeight)
                val partialConflict = candidates.any { candidate ->
                    OcrSelection.overlaps(candidate.block, proposalBlock) && !replacementBounds.contains(candidate.block.bounds)
                }
                // Keep the existing geometry and ordinary cleanup when the specialist
                // only repeats an already complete paragraph. Marking the same text as
                // newly verified would needlessly invoke stricter outlined-column cleanup.
                val unchangedContent = recognized != null && blocks.any { block ->
                    replacementBounds.contains(block.bounds) && block.surface?.layoutBounds?.isEmpty != true &&
                        MangaOcrGate.sameContent(block.text, recognized.text)
                }
                val accepted = recognized != null && !partialConflict && !unchangedContent && MangaOcrGate.accept(proposal, recognized.text, recognized.meanTokenConfidence)
                mangaTrace?.invoke(proposal, recognized, accepted)
                if (!accepted) continue
                val recovered = ScreenText(recognized.text, Rect(proposal.textBounds), 0, 0, proposal.glyphHeight,
                    lineCount = proposal.lineCount, writingDirection = proposal.writingDirection, verifiedMangaText = true)
                // Never discard a paragraph extending outside the verified replacement region.
                candidates.removeAll { candidate -> replacementBounds.contains(candidate.block.bounds) }
                candidates += OcrCandidate(recovered, "japanese", recognized.meanTokenConfidence)
                mangaAccepted++
                if (onProgress != null) {
                    val progressive = mergedBlocks(bitmap, candidates.filter { it.block.verifiedMangaText || it.confidence >= OcrScriptPriority.MIN_CONFIDENCE }, confirmedVertical, colors, surfaces)
                    if (progressive != lastProgress) { onProgress(progressive); lastProgress = progressive }
                }
            }
        }
        lastEnhancementSummary = "补充识别 $extraPasses 轮（轮廓补查 $discoveryPasses 轮）· 接纳 $extraCandidates 个候选；漫画局部 $mangaAttempts 处 · 接纳 $mangaAccepted 处"
        mangaRecognizer?.unavailableReason?.let { lastEnhancementSummary += " · 本地漫画模型不可用 ($it)" }
        val result = mergedBlocks(bitmap, candidates, confirmedVertical, colors, surfaces)
        if (onProgress != null) {
            if (result != lastProgress) onProgress(result)
            currentCoroutineContext().ensureActive()
            // Never reinforce a script merely because a different recognizer failed or
            // the user cancelled before all alternatives had a chance to run.
            if (completed == SCRIPTS.size) {
                val evidence = withContext(Dispatchers.Default) {
                    val selected = OcrSelection.merge(candidates.sortedBy { SCRIPTS.indexOf(it.script) })
                    selected.map { block -> OcrScriptPriority.Evidence(block.text,
                        candidates.filter { it.block == block }.maxOf { it.confidence }) }
                }
                currentCoroutineContext().ensureActive()
                priority.observe(evidence)
            }
        }
        return result
    }

    private fun convert(result: Text, frame: OcrFrame, source: Bitmap, area: Rect, script: String): List<Pair<OcrCandidate, Rect>> =
        result.textBlocks.mapNotNull { block ->
            val detectedBox = block.boundingBox ?: return@mapNotNull null
            val box = frame.bounds(detectedBox)
            if (!area.contains(box.centerX(), box.centerY()) || block.text.isBlank()) return@mapNotNull null
            val safe = Rect(box)
            if (!safe.intersect(0, 0, source.width, source.height)) return@mapNotNull null
            val geometry = frame.geometry(block.cornerPoints, detectedBox)
            val details = block.lines.mapNotNull { line -> line.boundingBox?.let {
                OcrWritingOrder.Line(line.text, frame.bounds(it), frame.geometry(line.cornerPoints, it))
            } }
            val lines = details.map { it.geometry }
            val lineHeight = lines.map { it.height }.average().takeIf { it.isFinite() }?.toFloat() ?: geometry.height
            val confidence = block.lines.map { it.confidence }.filter { it.isFinite() && it > 0f }.average().takeIf { it.isFinite() }?.toFloat() ?: .65f
            val screenText = ScreenText(block.text, safe, 0, 0, lineHeight, geometry = geometry,
                alignment = OcrSelection.alignment(geometry, lines), lineCount = lines.size.coerceAtLeast(1))
            OcrCandidate(OcrWritingOrder.normalize(screenText, details), script, confidence) to Rect(detectedBox)
        }

    private data class SurfaceKey(val block: ScreenText, val occupied: List<Rect>)

    private suspend fun mergedBlocks(bitmap: Bitmap, candidates: List<OcrCandidate>,
        confirmedVertical: Set<ScreenText>, colorCache: MutableMap<TextGeometry, Pair<Int, Int>>,
        surfaceCache: MutableMap<SurfaceKey, TextSurface?>): List<ScreenText> = withContext(Dispatchers.Default) {
            // Preserve the existing tie breaker independently of adaptive execution order.
            val selected = OcrSelection.merge(candidates.sortedBy { SCRIPTS.indexOf(it.script) })
            // A verified crop is already a complete paragraph; merging neighboring
            // unverified fragments would extend its erasure authority beyond that crop.
            val verified = selected.filter { it.verifiedMangaText }
            val ordinary = selected.filterNot { it.verifiedMangaText }
            val vertical = ordinary.filter { it.writingDirection == WritingDirection.VERTICAL || it in confirmedVertical }
            val grouped = VerticalTextGrouping.groupConfirmedColumns(vertical) { right, left ->
                sameBackgroundAcrossGap(bitmap, right, left)
            }
            val horizontal=HorizontalTextGrouping.groupParagraphs(ordinary.filterNot { it in vertical }) { upper,lower -> sameHorizontalBackground(bitmap,upper,lower) }
            val ordered = (horizontal + grouped + verified)
                .sortedWith(compareBy<ScreenText> { it.bounds.top }.thenBy { it.bounds.left })
            val allocatedLayouts = mutableListOf<Rect>()
            ordered.mapIndexed { index, block ->
                val colors = colorCache.getOrPut(block.geometry) { FrameAnalysis.colors(bitmap, block.bounds, block.geometry) }
                val colored = block.copy(foreground = colors.first, background = colors.second)
                // getOrPut retries null values; failed/unsupported analyses must be cached
                // too, so supplementary passes never repeat the same pixel work.
                val occupied = ordered.filterIndexed { other, _ -> other != index }.map { Rect(it.bounds) } + allocatedLayouts.map(::Rect)
                val key = SurfaceKey(colored, occupied)
                if (!surfaceCache.containsKey(key)) surfaceCache[key] = TextSurfaceAnalyzer.analyze(bitmap, colored, occupied)
                val surface = surfaceCache[key]
                if(surface != null && !surface.layoutBounds.isEmpty) allocatedLayouts += Rect(surface.layoutBounds)
                colored.copy(surface = surface)
            }
    }

    /** Do not join nearby columns across a balloon border or illustration. */
    private fun sameBackgroundAcrossGap(bitmap: Bitmap, right: ScreenText, left: ScreenText): Boolean {
        val gapLeft = left.bounds.right
        val gapRight = right.bounds.left
        if (gapRight - gapLeft <= 1) return true
        val top = maxOf(right.bounds.top, left.bounds.top).coerceAtLeast(0)
        val bottom = minOf(right.bounds.bottom, left.bounds.bottom).coerceAtMost(bitmap.height)
        if (bottom <= top) return false
        val rightBackground = FrameAnalysis.colors(bitmap, right.bounds, right.geometry).second
        val leftBackground = FrameAnalysis.colors(bitmap, left.bounds, left.geometry).second
        fun difference(a: Int, b: Int) = maxOf(kotlin.math.abs(android.graphics.Color.red(a)-android.graphics.Color.red(b)),
            kotlin.math.abs(android.graphics.Color.green(a)-android.graphics.Color.green(b)), kotlin.math.abs(android.graphics.Color.blue(a)-android.graphics.Color.blue(b)))
        if (difference(rightBackground,leftBackground) > 45) return false
        var clear = 0
        var total = 0
        for (x in gapLeft.coerceAtLeast(0) until gapRight.coerceAtMost(bitmap.width)) {
            var darkInColumn = 0
            var columnSamples = 0
            for (y in top until bottom step maxOf(1, (bottom - top) / 48)) {
                val color = bitmap.getPixel(x, y)
                if (difference(color,rightBackground) < 55 && difference(color,leftBackground) < 55) clear++ else darkInColumn++
                total++; columnSamples++
            }
            if (darkInColumn > columnSamples * .55) return false
        }
        return total > 0 && clear >= total * .8
    }

    private fun sameHorizontalBackground(bitmap: Bitmap, upper: ScreenText, lower: ScreenText): Boolean {
        val top=upper.bounds.bottom.coerceAtLeast(0)
        val bottom=lower.bounds.top.coerceAtMost(bitmap.height)
        if(bottom-top<=1) return true
        val left=maxOf(upper.bounds.left,lower.bounds.left).coerceAtLeast(0)
        val right=minOf(upper.bounds.right,lower.bounds.right).coerceAtMost(bitmap.width)
        if(right<=left) return false
        val a=FrameAnalysis.colors(bitmap,upper.bounds,upper.geometry).second
        val b=FrameAnalysis.colors(bitmap,lower.bounds,lower.geometry).second
        fun delta(x:Int,y:Int)=maxOf(kotlin.math.abs(android.graphics.Color.red(x)-android.graphics.Color.red(y)),
            kotlin.math.abs(android.graphics.Color.green(x)-android.graphics.Color.green(y)),kotlin.math.abs(android.graphics.Color.blue(x)-android.graphics.Color.blue(y)))
        if(delta(a,b)>45) return false
        var clear=0;var total=0
        for(y in top until bottom){
            var rowBad=0;var rowTotal=0
            for(x in left until right step maxOf(1,(right-left)/48)){
                val color=bitmap.getPixel(x,y)
                if(delta(color,a)<55&&delta(color,b)<55)clear++ else rowBad++
                total++;rowTotal++
            }
            if(rowBad>rowTotal*.55)return false
        }
        return total>0&&clear>=total*.8
    }

    suspend fun close() = mutex.withLock {
        recognizers.values.forEach { it.close() }
        recognizers.clear()
        mangaOcr?.close()
    }

    companion object {
        private val SCRIPTS = OcrScriptPriority.SCRIPTS
    }
}

