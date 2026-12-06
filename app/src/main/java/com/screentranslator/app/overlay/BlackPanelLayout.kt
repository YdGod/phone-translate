package com.screentranslator.app.overlay

import android.graphics.RectF
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextGeometry
import com.screentranslator.app.core.WritingDirection
import kotlin.math.ceil

/** Sizes a readable caption near the OCR region, independently of source font and orientation. */
internal object BlackPanelLayout {
    private val background = 0xe0000000.toInt()

    /** [maxPanelWidth] caps the black panel in screen pixels, including both side paddings. */
    fun prepare(block: ScreenText, placement: CapturePlacement, source: TextGeometry?,
                sourceBounds: RectF?, mask: PositionedEraseMask?, incompleteMask: Boolean, textSize: Float,
                maxPanelWidth: Float? = null): RenderDecision {
        val invalid = RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
        val noRoom = RenderDecision(null, RenderingStatus.PANEL_NOT_PLACED)
        if (source == null || !textSize.isFinite() || textSize <= 0f) return invalid
        if (maxPanelWidth != null && (!maxPanelWidth.isFinite() || maxPanelWidth <= 0f)) return invalid
        val anchor = AdaptiveDisplayBounds.envelope(
            placement.offsetX + source.centerX * placement.scale, placement.offsetY + source.centerY * placement.scale,
            source.width * placement.scale, source.height * placement.scale, source.rotationDegrees)
        if (!anchor.left.isFinite() || !anchor.top.isFinite() || !anchor.right.isFinite() || !anchor.bottom.isFinite()) return invalid
        val margin = maxOf(placement.displayShortEdge, textSize * 24)
        val viewport = placement.viewport ?: RectF(minOf(0f, anchor.left), minOf(0f, anchor.top),
            maxOf(anchor.right, margin), maxOf(anchor.bottom, margin * 1.5f))
        val padding = minOf(textSize * .35f, minOf(viewport.width(), viewport.height()) / 8f)
        val widthLimit = minOf(viewport.width() * .72f, textSize * 18 + padding * 2,
            maxPanelWidth ?: viewport.width())
        val maxWidth = (widthLimit - padding * 2).toInt()
        if (maxWidth < 1) return noRoom
        val maxHeight = minOf(viewport.height() * .42f - padding * 2, textSize * 8.5f).coerceAtLeast(1f)
        val preferredWidth = anchor.width().coerceIn(textSize * 7, textSize * 12).toInt().coerceIn(1, maxWidth)
        val preferredHeight = anchor.height().coerceIn(textSize * 4, textSize * 5).coerceAtMost(maxHeight)
        val text = if (block.writingDirection == WritingDirection.VERTICAL) SoftLineReflow.reflow(block.translated)
            else block.translated
        val profile = TextLayoutPolicy.profile(text, block.targetLanguageTag)
        fun layout(width: Int, size: Float, maxLines: Int? = null) =
            TranslationTextFitter.panelParagraph(text, profile, width, size, maxLines)

        val widths = listOf(preferredWidth, maxOf(preferredWidth, maxWidth * 2 / 3), maxWidth).distinct()
        var paragraph = widths.asSequence().map { layout(it, textSize) }.firstOrNull { it.height <= preferredHeight }
            ?: layout(maxWidth, textSize)
        val minimumTextSize = textSize * .875f
        if (paragraph.height > maxHeight) paragraph = layout(maxWidth, minimumTextSize)
        val previewOnly = paragraph.height > maxHeight
        if (previewOnly) {
            // Preserve the reading floor on very long translations. The transcript keeps the full text.
            var lines = paragraph.getLineForVertical(maxHeight.toInt())
            do {
                paragraph = layout(maxWidth, minimumTextSize, lines.coerceAtLeast(1))
                lines--
            } while (paragraph.height > maxHeight && lines > 0)
        } else {
            val longestLine = (0 until paragraph.lineCount).maxOf { paragraph.getLineMax(it) }
            val tightWidth = ceil(longestLine + 1).toInt().coerceIn(1, paragraph.width)
            if (tightWidth < paragraph.width) {
                val tight = layout(tightWidth, paragraph.paint.textSize)
                if (tight.lineCount <= paragraph.lineCount && tight.height <= paragraph.height) paragraph = tight
            }
        }

        val width = paragraph.width + padding * 2
        val height = paragraph.height + padding * 2
        if (width > widthLimit || height > viewport.height()) return noRoom
        val ink = TranslationTextFitter.measureInk(paragraph, fallbackToLayout = false)
        if (ink.isEmpty) return invalid
        if (ink.left < -padding || ink.right > paragraph.width + padding) return noRoom
        val left = (anchor.centerX() - width / 2).coerceIn(viewport.left, viewport.right - width)
        val top = (anchor.centerY() - height / 2).coerceIn(viewport.top, viewport.bottom - height)
        val cover = sourceBounds?.takeIf { incompleteMask || mask?.spans.isNullOrEmpty() }
        val prepared = TranslatedTextBlock(
            left + width / 2, top + height / 2, width, height, 0f, block.background, 0f, paragraph,
            ink, padding, padding, preciseMask = mask, sourceBacking = cover,
            drawLayoutBacking = true, panelColor = background, panelCornerRadius = textSize * .16f,
        )
        val adapted = previewOnly || paragraph.paint.textSize < textSize || paragraph.width > preferredWidth
        return RenderDecision(prepared, if (adapted) RenderingStatus.DISPLAYED_ADAPTED else RenderingStatus.DISPLAYED,
            actualTextSizePx = paragraph.paint.textSize, usedSoftLineReflow = text != block.translated)
    }
}
