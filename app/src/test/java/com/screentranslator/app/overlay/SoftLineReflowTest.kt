package com.screentranslator.app.overlay

import android.graphics.Color
import android.graphics.Rect
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextSurface
import com.screentranslator.app.core.WritingDirection
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SoftLineReflowTest {
    @Test fun ordinaryCjkAndLatinWrappingKeepsEveryNonWhitespaceCharacter() {
        val cjk = "首先，\n从这片黑云中\n收集雾之珍珠"
        val latin = "First collect\npearls from\nthe cloud"
        assertEquals("首先，从这片黑云中收集雾之珍珠", SoftLineReflow.reflow(cjk))
        assertEquals("First collect pearls from the cloud", SoftLineReflow.reflow(latin))
        for (text in listOf(cjk, latin, "OpenAI\n提供帮助", "第一行\r\n第二行")) {
            assertEquals(content(text), content(SoftLineReflow.reflow(text)))
        }
    }

    @Test fun blankParagraphBoundariesListsAndCodeRemainExplicit() {
        assertEquals("第一段继续\n\n第二段继续", SoftLineReflow.reflow("第一段\n继续\n\n第二段\n继续"))
        val structured = listOf(
            "• 第一项\n• 第二项", "1. 第一项\n2. 第二项", "（一）第一项\n（二）第二项",
            "说明\n  缩进内容\n继续", "val answer = 42\nprint(answer)",
            "```\nhello\n\nworld\nmore\n```", "# 标题\n下一行", "> 引用\n下一行",
            "https://example.com/a\n下一行", "x = y + 1\n下一行", "第一句。\n第二句。",
        )
        structured.forEach { assertEquals("Structured text must not be silently flattened", it, SoftLineReflow.reflow(it)) }
    }

    @Test fun aConfirmedExpandedBubbleCanReflowTheActualPepperStyleTranslation() {
        val text = "首先，\n从这片黑云中\n收集雾之珍珠"
        val safe = Rect(20, 20, 240, 80)
        val block = source(text, safe, expanded = true, mode = "closed-flat-bubble")
        val decision = TranslatedTextBlock.prepareWithStatus(block, placement)
        assertEquals(RenderingStatus.DISPLAYED, decision.status)
        assertEquals(21f, decision.minimumGlyphHeightPx, .001f)
        assertTrue(decision.usedSoftLineReflow)
        val prepared = requireNotNull(decision.prepared)
        assertEquals("首先，从这片黑云中收集雾之珍珠", prepared.layout.text.toString())
        assertEquals("The transcript keeps the original API text and line breaks", text, block.translated)
        assertEquals(content(text), content(prepared.layout.text.toString()))
        assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
        assertTrue(prepared.layout.paint.textSize >= 21f)
    }

    @Test fun unprovenOrUnexpandedRegionsStillDisplayAllTranslatedContent() {
        val text = "首先，\n从这片黑云中\n收集雾之珍珠"
        val safe = Rect(20, 20, 240, 80)
        for (block in listOf(source(text, safe, true, "local-pixel"), source(text, safe, false, "closed-flat-bubble"))) {
            val decision = TranslatedTextBlock.prepareWithStatus(block, placement)
            assertEquals(RenderingStatus.DISPLAYED_ADAPTED, decision.status)
            val prepared = requireNotNull(decision.prepared)
            assertEquals(content(text), content(prepared.layout.text.toString()))
            assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
            assertEquals(prepared.layout.text.length, prepared.layout.getLineEnd(prepared.layout.lineCount - 1))
            assertEquals(text, block.translated)
        }
    }

    @Test fun originalLineBreaksAreKeptWheneverTheOriginalLayoutAlreadyFits() {
        val text = "第一行\n第二行"
        val block = source(text, Rect(20, 20, 240, 140), true, "closed-flat-bubble")
        val decision = TranslatedTextBlock.prepareWithStatus(block, placement)
        assertEquals(RenderingStatus.DISPLAYED, decision.status)
        assertFalse(decision.usedSoftLineReflow)
        assertEquals(text, requireNotNull(decision.prepared).layout.text.toString())
    }

    @Test fun reflowCanPreserveVerticalWritingBeforeTryingHorizontalFallback() {
        val text = "先从\n这片黑云中\n收集珍珠"
        val block = source(text, Rect(20, 20, 82, 240), true, "closed-flat-bubble")
            .copy(writingDirection = WritingDirection.VERTICAL)
        val decision = TranslatedTextBlock.prepareWithStatus(block, placement)
        assertEquals(RenderingStatus.DISPLAYED, decision.status)
        assertTrue(decision.usedSoftLineReflow)
        assertFalse(decision.usedHorizontalFallback)
        val prepared = requireNotNull(decision.prepared)
        val vertical = requireNotNull(prepared.verticalLayout)
        assertEquals(content(text), content(vertical.glyphs.joinToString("") { it.source }))
        assertEquals(0f, prepared.rotationDegrees, 0f)
        assertTrue(vertical.glyphs.all { it.layout.paint.textSize >= 21f && it.layout.paint.textScaleX == 1f })
    }

    private val placement = CapturePlacement(1f, 0f, 0f, 1200f)
    private fun source(text: String, safe: Rect, expanded: Boolean, mode: String) = ScreenText(
        "元の文章", Rect(40, 35, 200, 80), Color.BLACK, Color.WHITE, 21f,
        translated = text, lineCount = 3, targetLanguageTag = "zh-CN",
        surface = TextSurface(safe, emptyList(), layoutExpanded = expanded, cleanupMode = mode),
    )
    private fun content(text: String) = text.filterNot(Char::isWhitespace)
}
