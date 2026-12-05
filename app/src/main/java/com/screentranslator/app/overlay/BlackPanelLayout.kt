package com.screentranslator.app.overlay

import android.graphics.RectF
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextGeometry
import kotlin.math.ceil

/** Sizes a readable caption near the OCR region, independently of source font and orientation. */
internal object BlackPanelLayout {
    private val background = 0xe0000000.toInt()

    fun prepare(block: ScreenText, placement: CapturePlacement, source: TextGeometry?,
                sourceBounds: RectF?, mask: PositionedEraseMask?, incompleteMask: Boolean, textSize: Float): RenderDecision {
        val invalid = RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
        if (source == null || !textSize.isFinite() || textSize <= 0f) return invalid
        val anchor = AdaptiveDisplayBounds.envelope(
            placement.offsetX + source.centerX * placement.scale, placement.offsetY + source.centerY * placement.scale,
            source.width * placement.scale, source.height * placement.scale, source.rotationDegrees)
        if (!anchor.left.isFinite() || !anchor.top.isFinite() || !anchor.right.isFinite() || !anchor.bottom.isFinite()) return invalid
        val margin = maxOf(placement.displayShortEdge, textSize * 24)
        val viewport = placement.viewport ?: RectF(minOf(0f, anchor.left), minOf(0f, anchor.top),
            maxOf(anchor.right, margin), maxOf(anchor.bottom, margin * 1.5f))
        val padding = minOf(textSize * .35f, minOf(viewport.width(), viewport.height()) / 8f)
        val maxWidth = (viewport.width() * .82f - padding * 2).toInt().coerceAtLeast(1)
        val maxHeight = (viewport.height() * .62f - padding * 2).coerceAtLeast(1f)
        val preferredWidth = maxOf(anchor.width(), textSize * 7).toInt().coerceIn(1, maxWidth)
        val preferredHeight = maxOf(anchor.height(), textSize * 5).coerceAtMost(maxHeight)
        val text = block.translated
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
        } else if (paragraph.lineCount == 1) {
            val tightWidth = ceil(paragraph.getLineMax(0) + 1).toInt().coerceIn(1, paragraph.width)
            val tight = layout(tightWidth, paragraph.paint.textSize)
            if (tight.lineCount == 1) paragraph = tight
        }

        val width = paragraph.width + padding * 2
        val height = paragraph.height + padding * 2
        if (width > viewport.width() || height > viewport.height()) return invalid
        val ink = TranslationTextFitter.measureInk(paragraph, fallbackToLayout = false)
        if (ink.isEmpty) return invalid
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
            actualTextSizePx = paragraph.paint.textSize)
    }
}
