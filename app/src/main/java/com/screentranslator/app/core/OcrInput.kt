package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Bounded resampling for low-resolution screenshots; coordinates always return to the source. */
internal class OcrInput private constructor(
    override val bitmap: Bitmap,
    private val source: Bitmap
) : OcrFrame, AutoCloseable {
    private val sourceScaleX = source.width.toDouble() / bitmap.width
    private val sourceScaleY = source.height.toDouble() / bitmap.height

    override fun bounds(box: Rect): Rect = Rect(
        floor(box.left * sourceScaleX).toInt(), floor(box.top * sourceScaleY).toInt(),
        ceil(box.right * sourceScaleX).toInt(), ceil(box.bottom * sourceScaleY).toInt()
    ).apply { intersect(0, 0, source.width, source.height) }

    override fun geometry(corners: Array<Point>?, fallback: Rect): TextGeometry = TextGeometry.fromCorners(
        corners?.map { Point((it.x * sourceScaleX).roundToInt(), (it.y * sourceScaleY).roundToInt()) }?.toTypedArray(),
        bounds(fallback)
    )

    override fun close() {
        if (bitmap !== source) bitmap.recycle()
    }

    companion object {
        fun prepare(source: Bitmap, captureWidth: Int = source.width, captureHeight: Int = source.height): OcrInput {
            // Full-resolution phone captures keep their original pixels. Small inputs get
            // up to 2x resampling, never an unbounded full-screen enlargement. This helps
            // the detector locate small glyphs; it cannot reconstruct missing image detail.
            val scale = if (minOf(captureWidth, captureHeight) < 720)
                minOf(2.0, 2048.0 / maxOf(captureWidth, captureHeight)).coerceAtLeast(1.0) else 1.0
            val image = if (scale > 1.0) Bitmap.createScaledBitmap(source,
                (source.width * scale).roundToInt(), (source.height * scale).roundToInt(), true) else source
            return OcrInput(image, source)
        }
    }
}
