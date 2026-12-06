package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

object FrameAnalysis {
    fun region(width: Int, height: Int, mode: String): Rect = when (mode) {
        "center" -> Rect(0, height / 5, width, height * 4 / 5)
        "bottom" -> Rect(0, height / 2, width, height * 97 / 100)
        else -> NormalizedCaptureRegion.decode(mode)?.bounds(width, height) ?: Rect(0, 0, width, height)
    }

    fun sample(bitmap: Bitmap, mode: String, obscured: List<Rect> = emptyList()): IntArray {
        val r = region(bitmap.width, bitmap.height, mode)
        val columns = StabilityGate.SAMPLE_COLUMNS
        val rows = StabilityGate.SAMPLE_ROWS
        return IntArray(columns * rows) { i ->
            val x = (r.left + (i % columns + 0.5f) * r.width() / columns).toInt().coerceIn(0, bitmap.width - 1)
            val y = (r.top + (i / columns + 0.5f) * r.height() / rows).toInt().coerceIn(0, bitmap.height - 1)
            if (obscured.any { it.contains(x, y) }) StabilityGate.OBSCURED else luma(bitmap.getPixel(x, y))
        }
    }

    /** Sample in the original rotated box and retain measured colors, not quantization centers. */
    fun colors(bitmap: Bitmap, rect: Rect, geometry: TextGeometry = TextGeometry.fromBounds(rect)): Pair<Int, Int> {
        if (geometry.width <= 0f || geometry.height <= 0f) return Color.BLACK to Color.WHITE
        val inside = HashMap<Int, ColorCluster>()
        val perimeter = HashMap<Int, ColorCluster>()
        val radians = Math.toRadians(geometry.rotationDegrees.toDouble())
        val cosine = cos(radians)
        val sine = sin(radians)
        fun sample(x: Double, y: Double, destination: MutableMap<Int, ColorCluster>) {
            val screenX = (geometry.centerX + x * cosine - y * sine).toInt()
            val screenY = (geometry.centerY + x * sine + y * cosine).toInt()
            if (screenX !in 0 until bitmap.width || screenY !in 0 until bitmap.height) return
            val color = bitmap.getPixel(screenX, screenY)
            val bucket = ((Color.red(color) / 16) shl 8) or ((Color.green(color) / 16) shl 4) or (Color.blue(color) / 16)
            destination.getOrPut(bucket) { ColorCluster() }.add(color)
        }
        val step = maxOf(1.0, sqrt(geometry.width.toDouble() * geometry.height / 2400.0))
        val halfWidth = geometry.width / 2.0
        val halfHeight = geometry.height / 2.0
        var y = -halfHeight + step / 2
        while (y < halfHeight) {
            var x = -halfWidth + step / 2
            while (x < halfWidth) { sample(x, y, inside); x += step }
            y += step
        }
        // Pixels just outside the glyph box distinguish a dense bold letter from its background.
        // A mixed/image perimeter falls back to the most common interior color.
        val borderStep = maxOf(1.0, (geometry.width + geometry.height) / 400.0)
        var x = -halfWidth
        while (x <= halfWidth) {
            sample(x, -halfHeight - 2, perimeter)
            sample(x, halfHeight + 2, perimeter)
            x += borderStep
        }
        y = -halfHeight
        while (y <= halfHeight) {
            sample(-halfWidth - 2, y, perimeter)
            sample(halfWidth + 2, y, perimeter)
            y += borderStep
        }
        val edge = perimeter.values.maxByOrNull { it.count }
        val background = if (edge != null && edge.count >= perimeter.values.sumOf { it.count } * .3)
            edge.color() else inside.values.maxByOrNull { it.count }?.color() ?: Color.WHITE
        val ink = inside.values.filter { distanceSquared(it.color(), background) >= 48 * 48 }
        // Antialiasing/JPEG shades can each contain more samples than the actual ink
        // core. Frequency alone turned fine black print into barely visible gray.
        // Require evidence against isolated noise, then rank by contrast and support.
        val minimumSupport = maxOf(2, ((ink.maxOfOrNull { it.count } ?: 0) * .02).toInt())
        val supported = ink.filter { it.count >= minimumSupport }.ifEmpty { ink }
        val foreground = supported.maxByOrNull {
            TextContrast.ratio(it.color(), background) * sqrt(it.count.toDouble())
        }?.color()
            ?: if (luma(background) > 145) Color.BLACK else Color.WHITE
        return foreground to background
    }

    private class ColorCluster {
        var count = 0
        private var red = 0L
        private var green = 0L
        private var blue = 0L
        fun add(color: Int) {
            count++
            red += Color.red(color)
            green += Color.green(color)
            blue += Color.blue(color)
        }
        fun color() = Color.rgb((red / count).toInt(), (green / count).toInt(), (blue / count).toInt())
    }

    private fun distanceSquared(first: Int, second: Int): Int {
        val red = Color.red(first) - Color.red(second)
        val green = Color.green(first) - Color.green(second)
        val blue = Color.blue(first) - Color.blue(second)
        return red * red + green * green + blue * blue
    }

    private fun luma(c: Int): Int = (Color.red(c) * 77 + Color.green(c) * 150 + Color.blue(c) * 29) shr 8
}
