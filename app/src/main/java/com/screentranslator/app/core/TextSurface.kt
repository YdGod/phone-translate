package com.screentranslator.app.core

import android.graphics.Rect

/** A single source-image pixel row to restore, with an exclusive right edge. */
data class EraseSpan(val y: Int, val startX: Int, val endX: Int, val color: Int)

/**
 * Source-image coordinates. Erasing source glyphs and laying out their translation
 * have different footprints: small annotations may lie outside the safe layout box.
 * Treat the rectangle and list as immutable after handing this object to the overlay.
 */
data class TextSurface(
    val layoutBounds: Rect,
    val eraseSpans: List<EraseSpan>,
    val layoutExpanded: Boolean = false,
    val cleanupMode: String = "local",
    val requiresSourceBacking: Boolean = false,
)
