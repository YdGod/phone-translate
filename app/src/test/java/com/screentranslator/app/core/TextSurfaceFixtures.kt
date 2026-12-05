package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import kotlin.math.ceil
import kotlin.math.roundToInt

/** Generated evidence for surface cleanup, independent of the supplied manga's coordinates. */
internal object TextSurfaceFixtures {
    enum class Shape { OVAL, SLANTED, CONCAVE, COLORED_ROUND_RECT }

    data class Fixture(
        val image: Bitmap,
        val block: ScreenText,
        val mainInk: BooleanArray,
        val annotationInk: BooleanArray,
        val protectedInk: BooleanArray,
        val bubbleInterior: BooleanArray,
        val background: Int,
    ) : AutoCloseable {
        override fun close() = image.recycle()
    }

    /** Scaling and translation change every pixel position while preserving the same contract. */
    fun create(shape: Shape, scale: Float = 1f, offsetX: Int = 0, offsetY: Int = 0): Fixture {
        require(scale > 0f && offsetX >= 0 && offsetY >= 0)
        val width = ceil(320 * scale).toInt() + offsetX
        val height = ceil(260 * scale).toInt() + offsetY
        fun layer() = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        fun canvas(bitmap: Bitmap) = Canvas(bitmap).apply {
            translate(offsetX.toFloat(), offsetY.toFloat())
            scale(scale, scale)
        }
        val image = layer()
        val inside = layer()
        val protected = layer()
        val main = layer()
        val annotation = layer()
        val background = if (shape == Shape.COLORED_ROUND_RECT) Color.rgb(251, 244, 216) else Color.WHITE
        val foreground = Color.rgb(28, 30, 33)
        val path = Path().apply {
            when (shape) {
                Shape.OVAL -> addOval(RectF(100f, 16f, 302f, 244f), Path.Direction.CW)
                Shape.SLANTED -> {
                    moveTo(108f, 22f); lineTo(294f, 22f); lineTo(304f, 232f)
                    lineTo(172f, 232f); close()
                }
                Shape.CONCAVE -> {
                    moveTo(92f, 20f); lineTo(302f, 20f); lineTo(302f, 236f)
                    lineTo(92f, 236f); lineTo(92f, 182f); lineTo(174f, 155f)
                    lineTo(92f, 126f); close()
                }
                Shape.COLORED_ROUND_RECT -> addRoundRect(RectF(96f, 18f, 302f, 238f), 22f, 22f, Path.Direction.CW)
            }
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        try {
            image.eraseColor(Color.rgb(187, 193, 202))
            paint.color = background
            canvas(image).drawPath(path, paint)
            paint.color = Color.WHITE
            canvas(inside).drawPath(path, paint)

            paint.color = foreground
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            canvas(protected).drawPath(path, paint)
            // An illustration stroke approaches the OCR envelope from the left. It is
            // not a glyph simply because a loose paragraph rectangle intersects its tip.
            canvas(protected).drawLine(96f, 137f, 157f, 170f, paint)
            if (shape == Shape.COLORED_ROUND_RECT) {
                // A short-height but long-width rule tests bidirectional contour protection.
                canvas(protected).drawLine(138f, 161f, 198f, 161f, paint)
            }
            Canvas(image).drawBitmap(protected, 0f, 0f, null)

            paint.style = Paint.Style.FILL
            paint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            paint.textSize = 22f
            val mainCanvas = canvas(main)
            "日本語画面訳".forEachIndexed { index, character ->
                mainCanvas.drawText(character.toString(), 224f, 73f + index * 23f, paint)
            }
            "字幕例".forEachIndexed { index, character ->
                mainCanvas.drawText(character.toString(), 144f, 73f + index * 23f, paint)
            }
            Canvas(image).drawBitmap(main, 0f, 0f, null)
            paint.textSize = 9f
            canvas(annotation).drawText("よ", 251f, 61f, paint)
            Canvas(image).drawBitmap(annotation, 0f, 0f, null)

            fun mask(bitmap: Bitmap, threshold: Int = 32): BooleanArray {
                val pixels = IntArray(width * height)
                bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
                return BooleanArray(pixels.size) { Color.alpha(pixels[it]) > threshold }
            }
            val protectedMask = mask(protected, 8)
            val interior = mask(inside, 250)
            for (index in interior.indices) if (protectedMask[index]) interior[index] = false
            fun pointX(x: Int) = offsetX + (x * scale).roundToInt()
            fun pointY(y: Int) = offsetY + (y * scale).roundToInt()
            val bounds = Rect(pointX(140), pointY(49), pointX(247), pointY(194))
            return Fixture(image, ScreenText("日本語画面訳字幕例", bounds, foreground, background,
                lineHeight = 24f * scale, lineCount = 6), mask(main), mask(annotation),
                protectedMask, interior, background)
        } catch (error: Throwable) {
            image.recycle()
            throw error
        } finally {
            inside.recycle(); protected.recycle(); main.recycle(); annotation.recycle()
        }
    }
}
