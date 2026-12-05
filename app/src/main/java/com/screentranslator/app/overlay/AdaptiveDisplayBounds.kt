package com.screentranslator.app.overlay

import android.graphics.RectF
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Local display alternatives, not a license to cover the whole captured page. */
internal object AdaptiveDisplayBounds {
    fun envelope(centerX: Float, centerY: Float, width: Float, height: Float, angle: Float): RectF {
        val radians = Math.toRadians(angle.toDouble())
        val w = (abs(cos(radians)) * width + abs(sin(radians)) * height).toFloat()
        val h = (abs(sin(radians)) * width + abs(cos(radians)) * height).toFloat()
        return RectF(centerX - w / 2, centerY - h / 2, centerX + w / 2, centerY + h / 2)
    }

    fun inside(rect: RectF, viewport: RectF?): Boolean = viewport == null ||
        (rect.left >= viewport.left - .01f && rect.top >= viewport.top - .01f &&
            rect.right <= viewport.right + .01f && rect.bottom <= viewport.bottom + .01f)

    fun candidates(anchor: RectF, glyphHeight: Float, placement: CapturePlacement): List<RectF> {
        val viewport = placement.viewport?.takeIf { it.width() >= 1f && it.height() >= 1f &&
            it.left.isFinite() && it.top.isFinite() && it.right.isFinite() && it.bottom.isFinite() }
        val shortEdge = viewport?.let { minOf(it.width(), it.height()) }
            ?: placement.displayShortEdge.takeIf { it.isFinite() && it > 0f } ?: 400f
        val glyph = glyphHeight.takeIf { it.isFinite() && it > 0f }?.coerceIn(4f, maxOf(4f, shortEdge / 6f)) ?: 12f
        val capWidth = if (viewport != null) maxOf(1f, viewport.width() * .65f)
            else maxOf(anchor.width(), shortEdge * .65f)
        val capHeight = if (viewport != null) maxOf(1f, viewport.height() * .35f)
            else maxOf(anchor.height(), shortEdge * .5f)
        val baseWidth = anchor.width().coerceIn(1f, capWidth)
        val baseHeight = anchor.height().coerceIn(1f, capHeight)
        fun box(w: Float, h: Float): RectF {
            val width = w.coerceIn(1f, capWidth)
            val height = h.coerceIn(1f, capHeight)
            val left = if (viewport == null) (anchor.centerX() - width / 2).coerceAtLeast(0f)
                else (anchor.centerX() - width / 2).coerceIn(viewport.left, viewport.right - width)
            val top = if (viewport == null) (anchor.centerY() - height / 2).coerceAtLeast(0f)
                else (anchor.centerY() - height / 2).coerceIn(viewport.top, viewport.bottom - height)
            return RectF(left, top, left + width, top + height)
        }
        val padding = maxOf(4f, glyph * .35f)
        return listOf(
            box(baseWidth, baseHeight),
            box(maxOf(baseWidth + padding * 2, glyph * 3), maxOf(baseHeight + padding * 2, glyph * 2)),
            box(maxOf(baseWidth * 1.5f, glyph * 6), maxOf(baseHeight * 1.5f, glyph * 4)),
            box(maxOf(baseWidth * 2f, minOf(160f, capWidth), glyph * 8),
                maxOf(baseHeight * 2f, minOf(96f, capHeight), glyph * 5)),
            // Only exceptionally long translations reach this bounded local panel.
            box(capWidth, capHeight),
        ).distinct()
    }
}
