package com.screentranslator.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class StyleSurfacesTest {
    @Test fun surfaceHasAnOpaqueFaceAndVisibleKeyboardFocus() {
        val drawable = StyleSurfaces.surface(RuntimeEnvironment.getApplication())
        assertEquals(Color.TRANSPARENT, pixel(drawable, 0, 0))
        assertEquals(AppAppearance.surface, pixel(drawable, 50, 40))
        assertEquals(AppAppearance.border, pixel(drawable, 0, 40))

        drawable.state = intArrayOf(android.R.attr.state_focused, android.R.attr.state_enabled)
        assertEquals(AppAppearance.accent, pixel(drawable, 0, 40))
    }

    @Test fun disabledPrimaryControlUsesTheLightBlueFill() {
        val control = StyleSurfaces.control(RuntimeEnvironment.getApplication(), AppAppearance.accent,
            border = null, disabledFill = AppAppearance.accentSurface) as RippleDrawable
        val face = control.getDrawable(0)
        control.state = intArrayOf(android.R.attr.state_enabled)
        assertEquals(AppAppearance.accent, pixel(face, 50, 40))
        control.state = intArrayOf()
        assertEquals(AppAppearance.accentSurface, pixel(face, 50, 40))
    }

    private fun pixel(drawable: Drawable, x: Int, y: Int): Int {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        return try {
            drawable.setBounds(0, 0, bitmap.width, bitmap.height)
            drawable.draw(Canvas(bitmap))
            bitmap.getPixel(x, y)
        } finally { bitmap.recycle() }
    }
}
