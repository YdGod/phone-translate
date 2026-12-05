package com.screentranslator.app.ui

import android.app.Application
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.*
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
    private val app: Application get() = RuntimeEnvironment.getApplication()

    @Test fun neoHasOpaqueSquareFaceBlackStrokeAndHardOffsetShadowWithoutGradient() {
        val theme = AppAppearance.resolve("neo_brutalist")
        val drawable = StyleSurfaces.hero(app, theme)
        val bitmap = render(drawable)
        try {
            assertEquals(theme.hero, bitmap.getPixel(20, 20))
            assertEquals(theme.hero, bitmap.getPixel(70, 50))
            assertEquals(Color.BLACK, bitmap.getPixel(1, 20))
            assertEquals(Color.BLACK, bitmap.getPixel(98, 78))
            assertEquals(Color.TRANSPARENT, bitmap.getPixel(98, 1))
            assertEquals(Color.BLACK, bitmap.getPixel(1, 1))
        } finally { bitmap.recycle() }
        drawable.state = intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled)
        val pressed = render(drawable)
        try {
            assertEquals(Color.TRANSPARENT, pressed.getPixel(98, 78))
            assertEquals(theme.hero, pressed.getPixel(20, 20))
        } finally { pressed.recycle() }
    }

    @Test fun vaporSurfaceIsOpaqueInsideWithTwoColoredEdgesAndPageGrid() {
        val theme = AppAppearance.resolve("vaporwave")
        val surface = render(StyleSurfaces.surface(app, theme))
        val page = render(StyleSurfaces.page(app, theme))
        try {
            assertEquals(theme.surface, surface.getPixel(50, 40))
            assertEquals(255, Color.alpha(surface.getPixel(50, 40)))
            val edgeColors = (0..12).map { surface.getPixel(it, 40) }
            assertTrue(edgeColors.any { Color.red(it) > 150 && Color.blue(it) > 120 })
            assertTrue(edgeColors.any { Color.green(it) > 110 && Color.blue(it) > 150 })
            assertEquals(255, Color.alpha(page.getPixel(50, 40)))
            assertNotEquals(page.getPixel(32, 40), page.getPixel(45, 40))
        } finally { surface.recycle(); page.recycle() }
    }

    @Test fun pressBindingPreservesBusinessTouchAndClickListeners() {
        val theme = AppAppearance.resolve("neo_brutalist")
        var touches = 0
        var clicks = 0
        val button = Button(app).apply {
            setOnTouchListener { _, _ -> touches++; true }
            setOnClickListener { clicks++ }
        }
        StyleSurfaces.bindPress(button, theme)
        assertNotNull(button.stateListAnimator)
        val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 1f, 0)
        try { button.dispatchTouchEvent(event) } finally { event.recycle() }
        button.performClick()
        assertEquals(1, touches)
        assertEquals(1, clicks)
        val label = TextView(app)
        StyleSurfaces.bindPress(label, theme)
        assertNull(label.stateListAnimator)
    }

    @Test fun corporateSurfaceIsFlatAndOpaqueWithAVisibleBlueFocusRing() {
        val theme = AppAppearance.resolve("corporate_clean")
        val drawable = StyleSurfaces.surface(app, theme, shadow = false)
        val normal = render(drawable)
        try {
            assertEquals(theme.surface, normal.getPixel(30, 30))
            assertEquals(theme.surface, normal.getPixel(70, 50))
            assertEquals(255, Color.alpha(normal.getPixel(50, 40)))
            assertEquals(Color.TRANSPARENT, normal.getPixel(0, 0))
        } finally { normal.recycle() }
        drawable.state = intArrayOf(android.R.attr.state_focused, android.R.attr.state_enabled)
        val focused = render(drawable)
        try {
            assertEquals("keyboard focus is identified by a blue outline", 0xff3b82f6.toInt(), focused.getPixel(1, 40))
            assertEquals(theme.surface, focused.getPixel(50, 40))
        } finally { focused.recycle() }
        drawable.state = intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled)
        val pressed = render(drawable)
        try {
            assertEquals(255, Color.alpha(pressed.getPixel(50, 40)))
            assertNotEquals(theme.surface, pressed.getPixel(50, 40))
        } finally { pressed.recycle() }
    }

    @Test fun corporatePageContainsNoGradientOrDecorativeTexture() {
        val theme = AppAppearance.resolve("corporate_clean")
        val bitmap = render(StyleSurfaces.page(app, theme))
        try {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            assertTrue(pixels.all { it == theme.page })
        } finally { bitmap.recycle() }
    }

    @Test fun corporatePressKeepsCallbacksAndHonoursReducedMotion() {
        val scale = ValueAnimator.getDurationScale()
        val setter = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            val theme = AppAppearance.resolve("corporate_clean")
            val button = Button(app)
            var clicks = 0
            var touches = 0
            button.setOnClickListener { clicks++ }
            button.setOnTouchListener { _, _ -> touches++; true }
            setter.invoke(null, 1f)
            StyleSurfaces.bindPress(button, theme)
            assertNotNull(button.stateListAnimator)
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 1f, 0)
            try { button.dispatchTouchEvent(event) } finally { event.recycle() }
            button.performClick()
            assertEquals(1, touches)
            assertEquals(1, clicks)
            setter.invoke(null, 0f)
            StyleSurfaces.bindPress(button, theme)
            assertNull(button.stateListAnimator)
            assertEquals(1f, button.scaleX, 0f)
            assertEquals(1f, button.scaleY, 0f)
            assertEquals(0f, button.translationX, 0f)
            assertEquals(0f, button.translationY, 0f)
        } finally { setter.invoke(null, scale) }
    }

    @Test fun forestSurfaceKeepsAnOpaqueReadableCenterAndSoftColouredEdges() {
        val theme = AppAppearance.resolve("ghibli")
        val drawable = StyleSurfaces.surface(app, theme)
        val surface = render(drawable)
        try {
            assertEquals(theme.surface, surface.getPixel(50, 40))
            assertEquals(255, Color.alpha(surface.getPixel(50, 40)))
            assertEquals(Color.TRANSPARENT, surface.getPixel(0, 0))
            val halo = surface.getPixel(2, 40)
            assertTrue("sage halo should be visible without a solid hard shadow", Color.alpha(halo) in 1..200)
            assertTrue(Color.green(halo) > Color.red(halo))
            val pixels = IntArray(surface.width * surface.height)
            surface.getPixels(pixels, 0, surface.width, 0, 0, surface.width, surface.height)
            assertFalse("forest surfaces must not inherit Neo's black outline", pixels.any { it == Color.BLACK })
        } finally { surface.recycle() }
        drawable.state = intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled)
        val pressed = render(drawable)
        try {
            assertEquals(255, Color.alpha(pressed.getPixel(50, 40)))
            assertNotEquals("pressed feedback should remain visible with motion disabled", theme.surface, pressed.getPixel(50, 40))
        } finally { pressed.recycle() }
    }

    @Test fun forestPaperAndHeroAreStaticAndGentlyWarmRatherThanNeon() {
        val theme = AppAppearance.resolve("ghibli")
        val page = StyleSurfaces.page(app, theme)
        val first = render(page)
        val second = render(page)
        val hero = render(StyleSurfaces.hero(app, theme))
        try {
            assertTrue("paper texture must not shimmer between draws", first.sameAs(second))
            assertEquals(255, Color.alpha(first.getPixel(50, 10)))
            assertEquals(255, Color.alpha(first.getPixel(50, 70)))
            assertNotEquals(first.getPixel(50, 10), first.getPixel(50, 70))
            for (pixel in listOf(first.getPixel(50, 40), hero.getPixel(50, 40))) {
                assertTrue(Color.red(pixel) > 170 && Color.green(pixel) > 170 && Color.blue(pixel) > 140)
            }
        } finally { first.recycle(); second.recycle(); hero.recycle() }
    }

    @Test fun forestCushionHonoursDisabledAnimationsAndLeavesBusinessCallbacksIntact() {
        val scale = ValueAnimator.getDurationScale()
        val setter = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        try {
            val theme = AppAppearance.resolve("ghibli")
            val button = Button(app)
            var clicks = 0
            var touches = 0
            button.setOnClickListener { clicks++ }
            button.setOnTouchListener { _, _ -> touches++; true }
            setter.invoke(null, 1f)
            StyleSurfaces.bindPress(button, theme)
            assertNotNull(button.stateListAnimator)
            val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 1f, 1f, 0)
            try { button.dispatchTouchEvent(event) } finally { event.recycle() }
            button.performClick()
            assertEquals(1, clicks)
            assertEquals(1, touches)
            setter.invoke(null, 0f)
            StyleSurfaces.bindPress(button, theme)
            assertNull(button.stateListAnimator)
            assertEquals(1f, button.scaleX, 0f)
            assertEquals(1f, button.scaleY, 0f)
            assertEquals(0f, button.translationX, 0f)
            assertEquals(0f, button.translationY, 0f)
        } finally { setter.invoke(null, scale) }
    }

    private fun render(drawable: Drawable): Bitmap {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, 100, 80)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }
}
