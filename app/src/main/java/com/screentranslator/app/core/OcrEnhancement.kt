package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs

/** A bounded supplement after the normal fast passes, not a loop of full OCR retries. */
internal object OcrEnhancement {
    data class Pass(val area: Rect, val mode: OcrVariantInput.Mode, val scale: Float, val script: String,
                    val discoveryBounds: Rect? = null)

    /** Independent local coverage: weak or absent OCR boxes cannot spend this budget elsewhere. */
    fun discoveryPlan(bitmap: Bitmap, candidates: List<OcrCandidate>, region: String, fixedScript: String? = null): List<Pass> {
        if (fixedScript != null && fixedScript != "chinese" && fixedScript != "japanese") return emptyList()
        val area = FrameAnalysis.region(bitmap.width, bitmap.height, region)
        val known = candidates.filter { it.confidence.isFinite() && it.confidence >= .82f &&
            it.block.text.codePoints().filter(Character::isLetterOrDigit).count() >= 3 }.map { it.block.bounds }
        return OutlinedTextRegions.propose(bitmap, area, known, maxRegions = 2).flatMap { proposed ->
            // Separate native script models supply locator evidence. A proposal by itself
            // never becomes source text, nor does it authorize a generative OCR answer.
            listOf(
                Pass(proposed.bounds, OcrVariantInput.Mode.GRAYSCALE, 4f, "japanese", proposed.textBounds),
                Pass(proposed.bounds, OcrVariantInput.Mode.INVERT, 4f, "japanese", proposed.textBounds),
                Pass(proposed.bounds, OcrVariantInput.Mode.INVERT, 4f, "chinese", proposed.textBounds)
            ).filter { fixedScript == null || it.script == fixedScript }
        }
    }

    fun plan(bitmap: Bitmap, candidates: List<OcrCandidate>, region: String, fixedScript: String? = null): List<Pass> {
        val area = FrameAnalysis.region(bitmap.width, bitmap.height, region)
        val selected = OcrSelection.merge(candidates.sortedBy { OcrScriptPriority.SCRIPTS.indexOf(it.script) })
        val script = fixedScript ?: primaryScript(selected)
        val characteristics = characterize(bitmap, area)
        val uncertain = selected.any { chosen -> candidates.filter { it.block == chosen }.maxOfOrNull { it.confidence }?.let { it < .72f } ?: true }
        val small = selected.any { it.lineHeight < 16f }
        if (!uncertain && !small && selected.isNotEmpty() && characteristics.dark < .15 && characteristics.colored < .1) return emptyList()
        val scale = if (minOf(area.width(), area.height()) < 720) 2f else 1f
        val result = mutableListOf(Pass(Rect(area), if (characteristics.dark > .15) OcrVariantInput.Mode.INVERT else OcrVariantInput.Mode.LOCAL_CONTRAST, scale, script))
        // Han-only text can belong to Japanese; do not let already translated UI text
        // prevent a Japanese supplement on an otherwise unfamiliar illustrated page.
        if (fixedScript == null && (script == "chinese" || selected.isEmpty())) {
            result += Pass(Rect(area), result.first().mode, scale, "japanese")
        }
        val localScript = if (fixedScript == null && script == "chinese") "japanese" else script
        val tileScript = if (fixedScript == null && selected.isEmpty()) "japanese" else localScript
        val targeted = selected.mapNotNull { block ->
            val confidence=candidates.filter { it.block==block }.maxOfOrNull { it.confidence } ?: 0f
            val palette=FrameAnalysis.colors(bitmap,block.bounds,block.geometry)
            val background=palette.second
            val backgroundLuma=(Color.red(background)*77+Color.green(background)*150+Color.blue(background)*29) shr 8
            val foregroundLuma=(Color.red(palette.first)*77+Color.green(palette.first)*150+Color.blue(palette.first)*29) shr 8
            val chromaticInk=abs(foregroundLuma-backgroundLuma)<35 && maxOf(abs(Color.red(palette.first)-Color.red(background)),abs(Color.green(palette.first)-Color.green(background)),abs(Color.blue(palette.first)-Color.blue(background)))>70
            if(confidence >= .86f && block.lineHeight >= 16f && backgroundLuma > 150) return@mapNotNull null
            val glyph=block.lineHeight.coerceIn(8f,64f)
            val crop=Rect(block.bounds).apply { inset(-(glyph*3f).toInt(),-(glyph*1.2f).toInt()); intersect(area) }
            val score=(if(backgroundLuma<150) 2.0 else 0.0)+(1-confidence)+if(block.lineHeight<16) .3 else 0.0
            Pass(crop,if(chromaticInk) OcrVariantInput.Mode.COLOR_CHANNEL else if(backgroundLuma<150) OcrVariantInput.Mode.OUTLINE else OcrVariantInput.Mode.LOCAL_CONTRAST,2f,
                localScript) to score
        }.sortedByDescending { it.second }
        fun duplicatesLocal(candidate:Rect):Boolean=result.filter { it.area!=area }.any { existing ->
            val overlap=Rect(existing.area)
            overlap.intersect(candidate) && overlap.width().toDouble()*overlap.height() >
                minOf(existing.area.width().toDouble()*existing.area.height(),candidate.width().toDouble()*candidate.height())*.55
        }
        for((pass,_) in targeted) {
            if(result.size>=3) break
            if(!duplicatesLocal(pass.area)) result+=pass
        }
        val tiles = mutableListOf<Rect>()
        for (row in 0..1) for (column in 0..1) {
            val pad = minOf(area.width(), area.height()) / 16
            tiles += Rect(area.left + column * area.width() / 2 - pad, area.top + row * area.height() / 2 - pad,
                area.left + (column + 1) * area.width() / 2 + pad, area.top + (row + 1) * area.height() / 2 + pad).apply { intersect(area) }
        }
        val ranked = tiles.map { tile ->
            val c = characterize(bitmap, tile)
            val coverage = selected.sumOf { block ->
                val intersection = Rect(block.bounds)
                if (intersection.intersect(tile)) intersection.width().toDouble()*intersection.height() else 0.0
            } / (tile.width().toDouble()*tile.height())
            val smallText = selected.count { tile.contains(it.bounds.centerX(), it.bounds.centerY()) && it.lineHeight < 16 }
            tile to (c.edges * (1 - coverage.coerceIn(0.0, .9)) + c.dark * .15 + smallText * .04)
        }.sortedByDescending { it.second }
        // Dense dark panels are easily missed by edge-only ranking: detailed artwork
        // in the other panels can have more edges than outlined dialogue. Reserve
        // bounded local views for those panels before spending the rest on detail.
        val darkTiles = ranked.filter { characterize(bitmap,it.first).dark > .55 && it.second > .015 }
            .sortedByDescending { characterize(bitmap,it.first).dark }
        val prioritized = (darkTiles + ranked).distinctBy { it.first }
        for ((tile, score) in prioritized) {
            if (result.size >= 3 || score < .015) break
            if(duplicatesLocal(tile)) continue
            val c = characterize(bitmap, tile)
            result += Pass(tile, if(c.colored>.35 && c.edges<.05) OcrVariantInput.Mode.COLOR_CHANNEL else if (c.dark > .55) OcrVariantInput.Mode.OUTLINE else OcrVariantInput.Mode.LOCAL_CONTRAST, 2f,
                tileScript)
        }
        return result.take(3)
    }

    fun accept(baseline: List<OcrCandidate>, incoming: List<OcrCandidate>, previousViews: List<OcrCandidate>): List<OcrCandidate> = incoming.filter { candidate ->
        val letters = candidate.block.text.codePoints().filter { Character.isLetterOrDigit(it) }.toArray()
        val cjk = letters.count(VerticalTextRecovery::isCjk)
        val minimumLetters = if (cjk > 0) 2 else 3
        if (letters.size < minimumLetters || !candidate.confidence.isFinite()) return@filter false
        val overlap = baseline.filter { OcrSelection.overlaps(it.block, candidate.block) }
        val agreement = previousViews.any { it.confidence.isFinite() && it.confidence >= .68f &&
            it.block.text.codePoints().filter { cp -> Character.isLetterOrDigit(cp) }.count() >= minimumLetters &&
            normalize(it.block.text) == normalize(candidate.block.text) && OcrSelection.overlaps(it.block, candidate.block) }
        if (overlap.isEmpty()) candidate.confidence >= .82f || (agreement && candidate.confidence >= .68f)
        else {
            val best = overlap.maxOf { it.confidence }
            val same = overlap.any { normalize(it.block.text) == normalize(candidate.block.text) }
            val fragment = overlap.any { existing ->
                val oldArea = existing.block.bounds.width().toLong()*existing.block.bounds.height()
                val newArea = candidate.block.bounds.width().toLong()*candidate.block.bounds.height()
                oldArea > newArea * 1.5 && normalize(existing.block.text).length > normalize(candidate.block.text).length * 1.4
            }
            if (fragment && !same) return@filter false
            val moreComplete = overlap.all { normalize(candidate.block.text).contains(normalize(it.block.text)) } &&
                normalize(candidate.block.text).length > overlap.maxOf { normalize(it.block.text).length }
            (same && candidate.confidence >= best) || candidate.confidence >= maxOf(.68f, best + .06f) ||
                (moreComplete && candidate.confidence >= .75f) || (agreement && candidate.confidence >= maxOf(.7f,best))
        }
    }

    private fun primaryScript(blocks: List<ScreenText>): String {
        var kana=0; var han=0; var hangul=0; var latin=0
        blocks.forEach { block -> block.text.codePoints().forEach { cp -> when(Character.UnicodeScript.of(cp)) {
            Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA -> kana++
            Character.UnicodeScript.HAN -> han++
            Character.UnicodeScript.HANGUL -> hangul++
            Character.UnicodeScript.LATIN -> latin++
            else -> Unit
        } } }
        return when {
            kana >= 2 && kana + han >= latin * .25 -> "japanese"
            hangul >= 2 && hangul > han && hangul > latin * .3 -> "korean"
            han >= 2 && han > latin * .3 -> "chinese"
            else -> "latin"
        }
    }

    private data class Characteristics(val dark: Double, val colored: Double, val edges: Double)
    private fun characterize(bitmap: Bitmap, area: Rect): Characteristics {
        var total=0; var dark=0; var colored=0; var edges=0
        val step=maxOf(2,minOf(area.width(),area.height())/96)
        for(y in area.top until area.bottom step step) for(x in area.left until area.right step step) {
            val color=bitmap.getPixel(x,y)
            val luma=(Color.red(color)*77+Color.green(color)*150+Color.blue(color)*29) shr 8
            if(luma<105) dark++
            if(maxOf(Color.red(color),Color.green(color),Color.blue(color))-minOf(Color.red(color),Color.green(color),Color.blue(color))>35) colored++
            if(x+step<area.right) {
                val next=bitmap.getPixel(x+step,y)
                val other=(Color.red(next)*77+Color.green(next)*150+Color.blue(next)*29) shr 8
                if(abs(luma-other)>55) edges++
            }
            total++
        }
        return Characteristics(dark.toDouble()/maxOf(1,total),colored.toDouble()/maxOf(1,total),edges.toDouble()/maxOf(1,total))
    }
    private fun normalize(text:String)=Normalizer.normalize(text,Normalizer.Form.NFC).filterNot(Char::isWhitespace).lowercase(Locale.ROOT)
}
