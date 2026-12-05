package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal interface OcrFrame {
    val bitmap: Bitmap
    fun bounds(box: Rect): Rect
    fun geometry(corners: Array<Point>?, fallback: Rect): TextGeometry
}

/** Local recognition views only. None of these transformed pixels are used for screen painting. */
internal class OcrVariantInput private constructor(
    override val bitmap: Bitmap, private val sourceArea: Rect
) : OcrFrame, AutoCloseable {
    private val sx = sourceArea.width().toDouble() / bitmap.width
    private val sy = sourceArea.height().toDouble() / bitmap.height
    override fun bounds(box: Rect) = Rect(sourceArea.left + floor(box.left * sx).toInt(),
        sourceArea.top + floor(box.top * sy).toInt(), sourceArea.left + ceil(box.right * sx).toInt(),
        sourceArea.top + ceil(box.bottom * sy).toInt())
    override fun geometry(corners: Array<Point>?, fallback: Rect) = TextGeometry.fromCorners(corners?.map {
        Point(sourceArea.left + (it.x * sx).roundToInt(), sourceArea.top + (it.y * sy).roundToInt())
    }?.toTypedArray(), bounds(fallback))
    override fun close() = bitmap.recycle()

    enum class Mode { INVERT, LOCAL_CONTRAST, COLOR_CHANNEL, OUTLINE, GRAYSCALE }

    companion object {
        fun prepare(source: Bitmap, requested: Rect, mode: Mode, desiredScale: Float): OcrVariantInput {
            val area = Rect(requested)
            require(area.intersect(0, 0, source.width, source.height))
            require(desiredScale.isFinite() && desiredScale > 0f)
            val scale = minOf(desiredScale.toDouble(), 2560.0 / maxOf(area.width(), area.height()),
                sqrt(3_000_000.0 / (area.width().toDouble() * area.height())))
            val width = (area.width() * scale).roundToInt().coerceAtLeast(1)
            val height = (area.height() * scale).roundToInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bitmap).drawBitmap(source, area, Rect(0, 0, width, height), android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                val gray = IntArray(pixels.size) { index ->
                    val c = pixels[index]
                    (Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8
                }
                if(mode==Mode.COLOR_CHANNEL) {
                    val sums=LongArray(3); val squares=LongArray(3)
                    pixels.forEach { c ->
                        val red=Color.red(c);val green=Color.green(c);val blue=Color.blue(c)
                        sums[0]+=red;sums[1]+=green;sums[2]+=blue
                        squares[0]+=red.toLong()*red;squares[1]+=green.toLong()*green;squares[2]+=blue.toLong()*blue
                    }
                    val channel=(0..2).maxBy { squares[it]*pixels.size-sums[it]*sums[it] }
                    val histogram=IntArray(256)
                    for(i in pixels.indices){gray[i]=when(channel){0->Color.red(pixels[i]);1->Color.green(pixels[i]);else->Color.blue(pixels[i])};histogram[gray[i]]++}
                    var cumulative=0; var median=0
                    for(value in histogram.indices){cumulative+=histogram[value];if(cumulative>pixels.size/2){median=value;break}}
                    if(median<128) for(i in gray.indices) gray[i]=255-gray[i]
                }
                when (mode) {
                    Mode.GRAYSCALE -> Unit // Preserve fine stroke interiors; do not close outlined glyphs.
                    Mode.INVERT -> for (i in gray.indices) gray[i] = 255 - gray[i]
                    Mode.LOCAL_CONTRAST, Mode.COLOR_CHANNEL -> {
                        // Integral-image local mean adapts to tinted/uneven backgrounds.
                        val stride = width + 1
                        // At most 3 million pixels * 255 fits in a signed Int.
                        val integral = IntArray((width + 1) * (height + 1))
                        for (y in 0 until height) {
                            var row = 0
                            for (x in 0 until width) { row += gray[y * width + x]; integral[(y + 1) * stride + x + 1] = integral[y * stride + x + 1] + row }
                        }
                        val radius = (minOf(width, height) / 35).coerceIn(7, 24)
                        for (y in 0 until height) for (x in 0 until width) {
                            val l = maxOf(0, x - radius); val r = minOf(width, x + radius + 1)
                            val t = maxOf(0, y - radius); val b = minOf(height, y + radius + 1)
                            val mean = (integral[b * stride + r] - integral[t * stride + r] - integral[b * stride + l] + integral[t * stride + l]) / ((r - l) * (b - t))
                            // Retain the base luminance: pure high-pass normalization
                            // would turn the interior of a broad glyph into background.
                            val value=gray[y * width + x]
                            gray[y * width + x] = (value + (value - mean) * 2).coerceIn(0, 255)
                        }
                    }
                    Mode.OUTLINE -> {
                        // White/outlined letters become dark strokes, then a one-pixel
                        // closing joins narrow hollow stroke interiors without a large blur.
                        val dark = BooleanArray(gray.size) { gray[it] > 150 }
                        val dilated = BooleanArray(gray.size)
                        val radius=if(desiredScale>=1.5f) 2 else 1
                        for (y in 0 until height) for (x in 0 until width) {
                            var hit = false
                            for (dy in -radius..radius) for (dx in -radius..radius) {
                                val nx=x+dx; val ny=y+dy
                                if (nx in 0 until width && ny in 0 until height && dark[ny*width+nx]) hit=true
                            }
                            dilated[y*width+x]=hit
                        }
                        for (y in 0 until height) for (x in 0 until width) {
                            var solid=true
                            for (dy in -radius..radius) for (dx in -radius..radius) {
                                val nx=x+dx; val ny=y+dy
                                if (nx !in 0 until width || ny !in 0 until height || !dilated[ny*width+nx]) solid=false
                            }
                            gray[y*width+x]=if(solid) 0 else 255
                        }
                    }
                }
                for (i in pixels.indices) pixels[i] = Color.rgb(gray[i], gray[i], gray[i])
                bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
                return OcrVariantInput(bitmap, area)
            } catch (error: Throwable) { bitmap.recycle(); throw error }
        }
    }
}
