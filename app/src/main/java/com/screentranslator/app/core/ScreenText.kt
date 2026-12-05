package com.screentranslator.app.core

import android.graphics.Rect
import android.graphics.Point
import kotlin.math.atan2
import kotlin.math.hypot

enum class TextAlignment { START, CENTER, END }
enum class WritingDirection { HORIZONTAL, VERTICAL }

/** OCR coordinates before screen scaling. Positive rotation is clockwise, as on Canvas. */
data class TextGeometry(
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
    val rotationDegrees: Float
) {
    companion object {
        fun fromBounds(bounds: Rect) = TextGeometry(
            bounds.exactCenterX(), bounds.exactCenterY(),
            bounds.width().toFloat(), bounds.height().toFloat(), 0f
        )

        fun fromCorners(corners: Array<Point>?, fallback: Rect): TextGeometry {
            if (corners == null || corners.size != 4) return fromBounds(fallback)
            fun length(a: Point, b: Point) = hypot((b.x - a.x).toFloat(), (b.y - a.y).toFloat())
            val width = (length(corners[0], corners[1]) + length(corners[3], corners[2])) / 2f
            val height = (length(corners[0], corners[3]) + length(corners[1], corners[2])) / 2f
            if (width < 1f || height < 1f) return fromBounds(fallback)
            val dx = ((corners[1].x - corners[0].x) + (corners[2].x - corners[3].x)).toFloat()
            val dy = ((corners[1].y - corners[0].y) + (corners[2].y - corners[3].y)).toFloat()
            return TextGeometry(
                corners.sumOf { it.x.toDouble() }.toFloat() / 4f,
                corners.sumOf { it.y.toDouble() }.toFloat() / 4f,
                width, height, Math.toDegrees(atan2(dy, dx).toDouble()).toFloat()
            )
        }
    }
}

data class ScreenText(
    val text: String,
    val bounds: Rect,
    val foreground: Int,
    val background: Int,
    val lineHeight: Float,
    val translated: String = "",
    val geometry: TextGeometry = TextGeometry.fromBounds(bounds),
    val alignment: TextAlignment = TextAlignment.START,
    val lineCount: Int = 1,
    val targetLanguageTag: String = "",
    val surface: TextSurface? = null,
    val writingDirection: WritingDirection = WritingDirection.HORIZONTAL,
    val verifiedMangaText: Boolean = false
)

internal fun ScreenText.offsetFromCrop(x: Int, y: Int): ScreenText = copy(
    bounds = Rect(bounds).apply { offset(x, y) },
    geometry = geometry.copy(centerX = geometry.centerX + x, centerY = geometry.centerY + y),
    surface = surface?.let { source ->
        source.copy(
            layoutBounds = Rect(source.layoutBounds).apply { offset(x, y) },
            eraseSpans = source.eraseSpans.map { it.copy(y = it.y + y, startX = it.startX + x, endX = it.endX + x) }
        )
    }
)
