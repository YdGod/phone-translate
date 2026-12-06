package com.screentranslator.app.overlay

import android.graphics.Color
import android.graphics.Rect
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextSurface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BlackPanelAnchorUpdateTest {
    @Test fun aMovedCaptionUsesNewGeometryAndCleanupWithItsExistingTranslation() {
        val first = caption("First label", "第一行译文", Rect(12, 24, 54, 44))
        val second = caption("Second label", "第二行译文", Rect(16, 80, 62, 100))
        val newBounds = Rect(64, 42, 105, 65)
        val newSurface = TextSurface(newBounds, listOf(EraseSpan(49, 67, 101, Color.YELLOW)))
        val moved = caption(first.text, "", newBounds).copy(surface = newSurface, targetLanguageTag = "")
        val jitter = caption(second.text, "", Rect(19, 78, 65, 98))

        val result = requireNotNull(relocateBlackPanelBlocks(listOf(first, second), listOf(moved, jitter)))

        assertEquals(newBounds, result[0].bounds)
        assertEquals(moved.geometry, result[0].geometry)
        assertEquals(newSurface, result[0].surface)
        assertEquals(first.translated, result[0].translated)
        assertEquals(first.targetLanguageTag, result[0].targetLanguageTag)
        assertSame("A few pixels of OCR jitter must not move the neighboring caption", second, result[1])
        assertEquals(Rect(12, 24, 54, 44), first.bounds)
    }

    @Test fun jitterAndNonidenticalOcrListsDoNotReplaceOverlayPositions() {
        val first = caption("First label", "第一行", Rect(10, 10, 70, 40))
        val second = caption("Second label", "第二行", Rect(10, 50, 70, 80))
        val shifted = caption(first.text, "", Rect(80, 90, 140, 120))
        val jitter = caption(first.text, "", Rect(14, 7, 74, 37))

        assertNull(relocateBlackPanelBlocks(listOf(first, second), listOf(jitter, second)))
        assertNull(relocateBlackPanelBlocks(listOf(first, second), listOf(shifted)))
        assertNull(relocateBlackPanelBlocks(listOf(first, second), listOf(second, shifted)))
        assertNull(relocateBlackPanelBlocks(listOf(first, second), listOf(shifted.copy(text = "First label "), second)))
    }

    private fun caption(source: String, translation: String, bounds: Rect) = ScreenText(
        source, bounds, Color.BLACK, Color.WHITE, 12f, translation,
        targetLanguageTag = "zh-CN",
    )
}
