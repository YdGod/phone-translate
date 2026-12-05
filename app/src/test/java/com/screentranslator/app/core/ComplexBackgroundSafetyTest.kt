package com.screentranslator.app.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import com.screentranslator.app.overlay.CapturePlacement
import com.screentranslator.app.overlay.TranslatedTextBlock
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ComplexBackgroundSafetyTest {
    @Test fun coloredIllustrationUsesLocalDisplayFallbackWithoutMutatingItsSource() {
        val image = Bitmap.createBitmap(180, 160, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(180 * 160) { at -> if ((at % 180 / 12 + at / 180 / 12) % 2 == 0) Color.BLUE else Color.RED }
        image.setPixels(pixels, 0, 180, 0, 0, 180, 160)
        try {
            val block = ScreenText("日本語", Rect(50, 40, 120, 100), Color.BLACK, Color.WHITE, 20f)
            assertProtected(image, block)
            val after = IntArray(pixels.size)
            image.getPixels(after, 0, 180, 0, 0, 180, 160)
            assertArrayEquals(pixels, after)
        } finally { image.recycle() }
    }

    @Test fun realColorCaptionUsesOnlyALocalBackingWhenItsBackgroundCannotBeReconstructed() {
        val file = listOf(File("src/androidTest/assets/colored-manga.jpg"), File("app/src/androidTest/assets/colored-manga.jpg")).first(File::isFile)
        val image = requireNotNull(BitmapFactory.decodeFile(file.absolutePath))
        try {
            val bounds = Rect(539, 172, 623, 377)
            val geometry = TextGeometry.fromBounds(bounds)
            val colors = FrameAnalysis.colors(image, bounds, geometry)
            val block = ScreenText("あの頃僕らは誰もが探検家だった", bounds, colors.first, colors.second, 27.45906f,
                lineCount = 2, writingDirection = WritingDirection.VERTICAL)
            assertProtected(image, block)
        } finally { image.recycle() }
    }

    private fun assertProtected(image: Bitmap, block: ScreenText) {
        val surface = requireNotNull(TextSurfaceAnalyzer.analyze(image, block))
        assertEquals("complex-background", surface.cleanupMode)
        assertTrue(surface.layoutBounds.isEmpty)
        assertTrue(surface.eraseSpans.isEmpty())
        val result = TranslatedTextBlock.prepareWithStatus(block.copy(surface = surface, translated = "那时我们都是探险家", targetLanguageTag = "zh-CN"),
            CapturePlacement(1f, 0f, 0f, minOf(image.width, image.height).toFloat(),
                viewport = RectF(0f, 0f, image.width.toFloat(), image.height.toFloat())))
        assertEquals(RenderingStatus.DISPLAYED_ADAPTED, result.status)
        val prepared = requireNotNull(result.prepared)
        assertEquals("那时我们都是探险家", prepared.layout.text.toString())
        assertTrue(result.usedOpaqueBacking)
        assertEquals(1f, prepared.layout.paint.textScaleX, 0f)
        assertTrue("unreconstructable background must not cause a full-page backing",
            prepared.width * prepared.height < image.width.toFloat() * image.height * .75f)
        val output = image.copy(Bitmap.Config.ARGB_8888, true)
        try {
            prepared.draw(Canvas(output), Paint(Paint.ANTI_ALIAS_FLAG))
            val allowed = Rect(kotlin.math.floor(prepared.centerX - prepared.width / 2).toInt() - 2,
                kotlin.math.floor(prepared.centerY - prepared.height / 2).toInt() - 2,
                kotlin.math.ceil(prepared.centerX + prepared.width / 2).toInt() + 2,
                kotlin.math.ceil(prepared.centerY + prepared.height / 2).toInt() + 2)
            var changed = 0
            val beforeRow = IntArray(image.width)
            val afterRow = IntArray(image.width)
            for (y in 0 until image.height) {
                image.getPixels(beforeRow, 0, image.width, 0, y, image.width, 1)
                output.getPixels(afterRow, 0, image.width, 0, y, image.width, 1)
                for (x in beforeRow.indices) if (beforeRow[x] != afterRow[x]) {
                    changed++
                    assertTrue("fallback changed unrelated artwork at $x,$y outside $allowed", allowed.contains(x, y))
                }
            }
            assertTrue("translated color caption must be drawn on the screen", changed > 0)
        } finally { output.recycle() }
    }
}
