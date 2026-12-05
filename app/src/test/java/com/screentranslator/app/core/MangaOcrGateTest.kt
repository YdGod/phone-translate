package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MangaOcrGateTest {
    @Test fun aRepeatedCompleteParagraphDoesNotAuthorizeNewGeometryOrErasure() {
        assertTrue(MangaOcrGate.sameContent("余はライオンを\n捨てた!", "余はライオンを捨てた！！"))
        assertTrue(MangaOcrGate.sameContent("Ａ３ 地下", "A3地下。"))
        assertFalse(MangaOcrGate.sameContent("無のたい", "気まずっ！あ～！帰りたい！"))
        assertFalse(MangaOcrGate.sameContent("待って", "待たないで"))
        assertFalse(MangaOcrGate.sameContent("!", "！"))
    }

    @Test fun strongCompleteHorizontalJapaneseParagraphDoesNotRequireASecondScriptToCoverIt() {
        val file = listOf(File("src/androidTest/assets/fullcolor-benchmark/ja-pepper-e03-p05.jpg"),
            File("app/src/androidTest/assets/fullcolor-benchmark/ja-pepper-e03-p05.jpg"))
            .firstOrNull(File::isFile) ?: error("Missing real color manga fixture")
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        try {
            val paragraph = ScreenText("..次は況われた\nジャングルからの\n赤い果実", Rect(561, 832, 740, 914),
                Color.BLACK, Color.WHITE, 21.666666f, lineCount = 3)
            val area = Rect(0, 0, image.width, image.height)
            val native = OcrCandidate(paragraph, "japanese", .7602539f)
            val proposals = MangaOcrGate.propose(image, listOf(paragraph), listOf(native), area)
            val proposal = requireNotNull(proposals.singleOrNull())
            assertEquals(WritingDirection.HORIZONTAL, proposal.writingDirection)
            assertEquals(paragraph.bounds, proposal.textBounds)
            assertTrue(proposal.cropBounds.contains(paragraph.bounds))
            assertTrue(MangaOcrGate.accept(proposal, "次は呪われたジャングルからの赤い果実", .8f))
            assertTrue(MangaOcrGate.propose(image, listOf(paragraph), listOf(native.copy(confidence = .64f)), area).isEmpty())
            val partial = paragraph.copy(text = "ジャングルからの", bounds = Rect(561, 862, 740, 888),
                geometry = TextGeometry.fromBounds(Rect(561, 862, 740, 888)))
            assertTrue("A high-confidence fragment is not a full-paragraph localization",
                MangaOcrGate.propose(image, listOf(paragraph), listOf(OcrCandidate(partial, "japanese", .85f)), area).isEmpty())
            assertFalse(image.isRecycled)
        } finally { image.recycle() }
    }

    @Test fun strongSingleScriptConfidenceStillCannotAuthorizeBlankOrHairArtwork() {
        val image = Bitmap.createBitmap(180, 220, Bitmap.Config.ARGB_8888)
        val seed = ScreenText("そうですね", Rect(55, 25, 95, 185), Color.WHITE, Color.BLACK, 20f)
        val native = listOf(OcrCandidate(seed, "japanese", .76f))
        val area = Rect(0, 0, image.width, image.height)
        try {
            for (color in listOf(Color.BLACK, Color.WHITE)) {
                image.eraseColor(color)
                assertTrue(MangaOcrGate.propose(image, listOf(seed), native, area).isEmpty())
            }
            image.eraseColor(Color.BLACK)
            val canvas = Canvas(image)
            val paint = Paint().apply { color = Color.WHITE }
            for (x in listOf(60, 72, 84)) canvas.drawRect(x.toFloat(), 25f, x + 2f, 185f, paint)
            assertTrue(MangaOcrGate.propose(image, listOf(seed), native, area).isEmpty())
        } finally { image.recycle() }
    }

    @Test fun uniformBlackAndWhiteFramesNeverBecomeGenerativeOcrProposals() {
        val image = Bitmap.createBitmap(180, 220, Bitmap.Config.ARGB_8888)
        val seed = block("こんにちは", Rect(60, 30, 84, 180))
        try {
            for (color in listOf(Color.BLACK, Color.WHITE)) {
                image.eraseColor(color)
                assertTrue(MangaOcrGate.propose(image, listOf(seed), candidates(seed), Rect(0, 0, 180, 220)).isEmpty())
            }
            assertFalse(image.isRecycled)
        } finally { image.recycle() }
    }

    @Test fun continuousHairStrandsAndFineTextureAreRejectedDespiteFakeScriptAgreement() {
        val image = Bitmap.createBitmap(180, 220, Bitmap.Config.ARGB_8888)
        val seed = block("それでも", Rect(55, 25, 95, 185))
        val canvas = Canvas(image)
        val paint = Paint().apply { color = Color.WHITE }
        try {
            image.eraseColor(Color.BLACK)
            for (x in listOf(60, 72, 84)) canvas.drawRect(x.toFloat(), 25f, x + 2f, 185f, paint)
            assertTrue(MangaOcrGate.propose(image, listOf(seed), candidates(seed), Rect(0, 0, 180, 220)).isEmpty())
            val pixels = IntArray(image.width * image.height) { at ->
                if ((at % image.width + at / image.width) % 4 == 0) Color.WHITE else Color.BLACK
            }
            image.setPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
            assertTrue(MangaOcrGate.propose(image, listOf(seed), candidates(seed), Rect(0, 0, 180, 220)).isEmpty())
            image.eraseColor(Color.BLACK)
            canvas.drawPath(Path().apply {
                moveTo(59f, 20f); lineTo(63f, 20f); lineTo(84f, 190f); lineTo(59f, 190f); close()
            }, paint)
            assertTrue("A widening face/collar highlight is not a line of glyphs",
                MangaOcrGate.propose(image, listOf(seed), candidates(seed), Rect(0, 0, 180, 220)).isEmpty())
        } finally { image.recycle() }
    }

    @Test fun japaneseContextAndActualMlKitCandidatesAreBothRequired() = withFeedback { image ->
        val upper = block("無りたい", Rect(297, 65, 317, 143))
        val full = Rect(0, 0, image.width, image.height)
        assertTrue(MangaOcrGate.propose(image, listOf(upper), emptyList(), full).isEmpty())
        val hanOnly = upper.copy(text = "帰宅希望")
        assertTrue(MangaOcrGate.propose(image, listOf(hanOnly), candidates(hanOnly), full).isEmpty())
    }

    @Test fun realOutlinedUpperAndLowerTextProduceOriginalImageCropsNotReflowedRows() = withFeedback { image ->
        val upper = block("無りたい", Rect(297, 65, 317, 143))
        val lower = block("0自したの", Rect(316, 457, 337, 537))
        val page = block("アサちゃんはチェンソーマン好き", Rect(168, 194, 213, 273))
        // Actual native trace: the independent Chinese locator is weak, while the
        // Japanese seed is stronger. Its text must not become authoritative evidence.
        val weakLocatorBounds = Rect(316, 457, 338, 536)
        val alternateBounds = Rect(317, 457, 336, 538)
        val modelCandidates = listOf(
            OcrCandidate(upper, "japanese", .28359374f),
            OcrCandidate(upper.copy(text = "無のたい"), "japanese", .4423828f),
            OcrCandidate(block("告白し火", weakLocatorBounds), "chinese", .16503906f),
            OcrCandidate(lower, "japanese", .31875f),
            OcrCandidate(block("0白したの", alternateBounds), "japanese", .23203126f),
            OcrCandidate(page, "japanese", .45740327f))
        val proposals = MangaOcrGate.propose(image, listOf(upper, lower, page), modelCandidates, Rect(0, 0, image.width, image.height))
        assertTrue(proposals.size <= 3)
        val top = requireNotNull(proposals.firstOrNull { it.textBounds.top < 200 })
        val bottom = requireNotNull(proposals.firstOrNull { it.textBounds.top > 400 })
        assertTrue("The upper proposal must include the right neighboring printed phrase", top.textBounds.right >= 352)
        assertTrue("Pixel evidence must not shrink away any part of the native seed", top.textBounds.contains(upper.bounds))
        assertTrue(top.cropBounds.contains(upper.bounds))
        assertTrue("The face is not part of the inferred text", top.textBounds.left >= 290)
        assertTrue(top.lineCount in 2..4 && top.evidenceGlyphs >= 9)
        assertTrue("Lower neighboring columns must not be omitted", bottom.textBounds.left <= 296)
        assertTrue(bottom.textBounds.bottom >= 540)
        assertTrue(bottom.textBounds.contains(lower.bounds))
        for (proposal in proposals) {
            assertTrue(proposal.cropBounds.contains(proposal.textBounds))
            assertTrue(Rect(0, 0, image.width, image.height).contains(proposal.cropBounds))
            assertTrue(proposal.cropBounds.width().toLong() * proposal.cropBounds.height() <= 400_000)
            assertEquals(WritingDirection.VERTICAL, proposal.writingDirection)
            assertTrue(proposal.glyphHeight in 6f..30f)
        }
        assertFalse(image.isRecycled)
    }

    @Test fun weakLocatorsAloneCannotAuthorizeAProposal() = withFeedback { image ->
        val lower = block("0自したの", Rect(316, 457, 337, 537))
        val weak = listOf(OcrCandidate(lower, "japanese", .19f), OcrCandidate(lower.copy(text = "告白し火"), "chinese", .165f))
        assertTrue(MangaOcrGate.propose(image, listOf(lower), weak, Rect(0, 0, image.width, image.height)).isEmpty())
    }

    @Test fun duplicateModelCandidatesDoNotConsumeMoreThanThreeRegionCalls() = withFeedback { image ->
        val upper = block("無りたい", Rect(297, 65, 317, 143))
        val nearby = upper.copy(bounds = Rect(298, 65, 318, 143), geometry = TextGeometry.fromBounds(Rect(298, 65, 318, 143)))
        val proposals = MangaOcrGate.propose(image, List(10) { if (it % 2 == 0) upper else nearby },
            candidates(upper) + candidates(nearby), Rect(0, 0, image.width, image.height))
        assertEquals(1, proposals.size)
    }

    @Test fun probabilityAloneCannotAcceptGenericFluentHallucinations() {
        val proposal = proposal("無りたい", 5)
        assertFalse(MangaOcrGate.accept(proposal, "それでも", .999f))
        assertFalse(MangaOcrGate.accept(proposal, "そうですね", .999f))
        assertFalse(MangaOcrGate.accept(proposal, "HELLO WORLD", .999f))
        assertFalse(MangaOcrGate.accept(proposal, "帰りたい", Float.NaN))
        assertFalse(MangaOcrGate.accept(proposal, "帰りたい", .01f))
        assertTrue(MangaOcrGate.accept(proposal, "帰りたい！", .55f))
    }

    @Test fun aRecoveredNeighbouringPhraseMustRetainSeedCharactersAndFitItsVisibleGlyphBudget() {
        val upper = proposal("無りたい\n帰りたし", 14)
        assertTrue(MangaOcrGate.accept(upper, "気まずっ！あ～！！帰りたい！", .7f))
        val lower = proposal("0自したの\n0白したの", 14)
        assertTrue(MangaOcrGate.accept(lower, "告白したの私じゃないのに！", .7f))
        assertFalse(MangaOcrGate.accept(upper, "帰りたい", .99f))
        assertFalse(MangaOcrGate.accept(upper, "帰りたい".repeat(30), .99f))
        assertFalse(MangaOcrGate.accept(upper.copy(evidenceGlyphs = 0), "帰りたい", .99f))
    }

    @Test fun uncertainShortSeedCanRecoverTwoSubstitutedGlyphsWithoutAcceptingAnUnrelatedSentence() {
        // The independently captured second feedback has 無のたい/年のたい,
        // where the original visible column is 帰りたい. Geometry supplies the
        // surrounding 13-character region; only matching a fluent phrase is insufficient.
        val region = proposal("無のたい\n年のたい", 13)
        assertTrue(MangaOcrGate.accept(region, "気まずっ！あ～！帰りたい！", .92f))
        assertFalse(MangaOcrGate.accept(region, "そうですね", .999f))
        assertFalse(MangaOcrGate.accept(region, "あなたはどこに行くのですか", .999f))
        assertFalse(MangaOcrGate.accept(region, "たい", .999f))
    }

    private fun proposal(seed: String, glyphs: Int) = MangaOcrGate.Proposal(Rect(10, 10, 80, 120), Rect(5, 5, 85, 125),
        seed, 18f, 3, WritingDirection.VERTICAL, glyphs)
    private fun block(text: String, rect: Rect) = ScreenText(text, rect, Color.WHITE, Color.BLACK, 20f,
        writingDirection = WritingDirection.VERTICAL)
    private fun candidates(block: ScreenText) = listOf(OcrCandidate(block, "japanese", .45f), OcrCandidate(block, "chinese", .4f))
    private fun withFeedback(test: (Bitmap) -> Unit) {
        val file = listOf(File("src/androidTest/assets/feedback-outline-1.png"), File("app/src/androidTest/assets/feedback-outline-1.png"))
            .firstOrNull(File::isFile) ?: error("Missing outlined feedback fixture")
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        try { test(image) } finally { image.recycle() }
    }
}
