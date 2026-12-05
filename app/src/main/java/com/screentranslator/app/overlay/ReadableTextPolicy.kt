package com.screentranslator.app.overlay

/** Thresholds are output pixel heights, not raw OCR bitmap pixels or a fixed dp value.
 * This is a preferred first-pass size, not a gate which can suppress translated content.
 * Page width must not force small source text to become larger.
 */
internal object ReadableTextPolicy {
    const val MIN_REFERENCE_GLYPH_PX = 9f
    private const val SCREEN_SHORT_EDGE_FRACTION = .026f
    private const val SOURCE_HEIGHT_FRACTION = .75f

    fun minimumGlyphHeight(sourceGlyphHeight: Float, placement: CapturePlacement): Float {
        val sourceOutput = (sourceGlyphHeight * placement.scale).takeIf { it.isFinite() && it > 0f } ?: 0f
        val screenFloor = placement.displayShortEdge.takeIf { it.isFinite() && it > 0f }
            ?.times(SCREEN_SHORT_EDGE_FRACTION) ?: MIN_REFERENCE_GLYPH_PX
        return maxOf(MIN_REFERENCE_GLYPH_PX, minOf(screenFloor, sourceOutput), sourceOutput * SOURCE_HEIGHT_FRACTION)
    }

    fun compactGlyphHeight(sourceGlyphHeight: Float, placement: CapturePlacement): Float =
        minOf(minimumGlyphHeight(sourceGlyphHeight, placement),
            (sourceGlyphHeight * placement.scale * .65f).takeIf { it.isFinite() && it > 0f }
                ?.coerceIn(6f, 9f) ?: 6f)
}
