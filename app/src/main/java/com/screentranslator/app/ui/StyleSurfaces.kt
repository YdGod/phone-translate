package com.screentranslator.app.ui

import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.StateListAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Outline
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.Button
import android.view.animation.AccelerateDecelerateInterpolator
import kotlin.math.min

/** Native app chrome only. Never use these surfaces behind translated screenshot text. */
object StyleSurfaces {
    /** Radius is dp; new styles retain their characteristic geometry even at small sizes. */
    fun surface(context: Context, theme: AppearanceTheme, fill: Int = theme.surface,
                radius: Int = theme.radius, border: Int? = null, shadow: Boolean = true): Drawable {
        val density = context.resources.displayMetrics.density
        return when {
            theme.isCorporate -> CorporateSurface(theme, fill, density, radius.coerceIn(6, 12), border, shadow)
            theme.isNeo -> HardSurface(fill, density, shadow)
            theme.isVapor -> NeonSurface(theme, fill, density, radius.coerceIn(0, 4), border, shadow)
            theme.isGhibli -> GentleSurface(theme, fill, density, radius.coerceAtLeast(16), border, shadow)
            else -> GradientDrawable().apply {
                setColor(opaque(fill))
                cornerRadius = radius * density
                if (border != null || theme.cardBorderWidth > 0) {
                    setStroke((maxOf(1, theme.cardBorderWidth) * density).toInt(), border ?: theme.border)
                }
            }
        }
    }

    fun hero(context: Context, theme: AppearanceTheme): Drawable = when {
        theme.isVapor -> NeonSurface(theme, theme.hero, context.resources.displayMetrics.density,
            4, null, true, hero = true)
        theme.isGhibli -> GentleSurface(theme, theme.hero, context.resources.displayMetrics.density,
            theme.radius, null, true, hero = true)
        else -> surface(context, theme, theme.hero)
    }

    fun page(context: Context, theme: AppearanceTheme): Drawable = when {
        theme.isVapor -> GridPage(theme, context.resources.displayMetrics.density)
        theme.isGhibli -> PaperPage(theme, context.resources.displayMetrics.density)
        else -> ColorDrawable(theme.page)
    }

    /** State animation leaves existing business click/touch listeners untouched. */
    fun bindPress(view: View, theme: AppearanceTheme, depth: Int = 4) {
        if (view !is Button) return
        view.scaleX = 1f
        view.scaleY = 1f
        if (theme.isGhibli || theme.isCorporate) {
            view.translationX = 0f
            view.translationY = 0f
            if (!ValueAnimator.areAnimatorsEnabled()) {
                view.stateListAnimator = null
                return
            }
            fun cushion(value: Float, time: Long) = AnimatorSet().apply {
                playTogether(ObjectAnimator.ofFloat(view, View.SCALE_X, value),
                    ObjectAnimator.ofFloat(view, View.SCALE_Y, value))
                duration = time
                interpolator = AccelerateDecelerateInterpolator()
            }
            view.stateListAnimator = StateListAnimator().apply {
                addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled), cushion(.98f, if (theme.isCorporate) 100L else 180L))
                addState(intArrayOf(), cushion(1f, if (theme.isCorporate) 150L else 350L))
            }
            return
        }
        if (!theme.isNeo) {
            view.stateListAnimator = null
            view.translationX = 0f
            view.translationY = 0f
            return
        }
        val shift = depth * view.resources.displayMetrics.density
        fun translation(value: Float) = AnimatorSet().apply {
            playTogether(ObjectAnimator.ofFloat(view, View.TRANSLATION_X, value),
                ObjectAnimator.ofFloat(view, View.TRANSLATION_Y, value))
            duration = 0
        }
        view.stateListAnimator = StateListAnimator().apply {
            addState(intArrayOf(android.R.attr.state_pressed, android.R.attr.state_enabled), translation(shift))
            addState(intArrayOf(), translation(0f))
        }
    }

    private fun opaque(color: Int): Int = color or 0xff000000.toInt()

    private abstract class SurfaceDrawable : Drawable() {
        protected val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var drawableAlpha = 255
        private var filter: ColorFilter? = null
        protected fun ink(color: Int, style: Paint.Style = Paint.Style.FILL, stroke: Float = 0f): Paint {
            paint.reset()
            paint.isAntiAlias = true
            paint.style = style
            paint.strokeWidth = stroke
            paint.color = color
            paint.alpha = Color.alpha(color) * drawableAlpha / 255
            paint.colorFilter = filter
            return paint
        }
        override fun setAlpha(alpha: Int) { drawableAlpha = alpha.coerceIn(0, 255); invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { filter = colorFilter; invalidateSelf() }
        @Deprecated("Drawable opacity is no longer used for rendering optimization")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    /** Opaque flat cards/fields with an explicit keyboard focus border and restrained depth. */
    private class CorporateSurface(private val theme: AppearanceTheme, fill: Int,
                                   private val density: Float, private val radiusDp: Int,
                                   private val border: Int?, private val shadow: Boolean) : SurfaceDrawable() {
        private val fill = opaque(fill)
        private var pressed = false
        private var focused = false
        override fun isStateful(): Boolean = true
        override fun onStateChange(state: IntArray): Boolean {
            val enabled = android.R.attr.state_enabled in state
            val nextPressed = enabled && android.R.attr.state_pressed in state
            val nextFocused = enabled && android.R.attr.state_focused in state
            if (nextPressed == pressed && nextFocused == focused) return false
            pressed = nextPressed
            focused = nextFocused
            invalidateSelf()
            return true
        }
        override fun getOutline(outline: Outline) {
            outline.setRoundRect(bounds, radiusDp * density)
            outline.alpha = 0f // The soft, limited shadow below replaces platform black elevation.
        }
        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val margin = min(if (shadow) 2f * density else density, min(bounds.width(), bounds.height()) / 8f)
            val face = RectF(bounds).apply { inset(margin, margin) }
            val radius = min(radiusDp * density, min(face.width(), face.height()) / 2f)
            if (shadow) {
                for (ring in 3 downTo 1) {
                    val spread = margin * ring / 3f
                    canvas.drawRoundRect(RectF(face).apply { inset(-spread, -spread); offset(0f, density * .4f) },
                        radius + spread, radius + spread, ink(withAlpha(theme.foreground, 3)))
                }
            }
            canvas.drawRoundRect(face, radius, radius, ink(fill))
            if (pressed) canvas.drawRoundRect(face, radius, radius, ink(withAlpha(theme.accent, 18)))
            val edge = if (focused) 0xff3b82f6.toInt() else border ?: theme.border
            canvas.drawRoundRect(face, radius, radius, ink(edge, Paint.Style.STROKE, density * if (focused) 2f else 1f))
        }
    }

    private class GentleSurface(private val theme: AppearanceTheme, fill: Int,
                                private val density: Float, private val radiusDp: Int,
                                private val border: Int?, private val shadow: Boolean,
                                private val hero: Boolean = false) : SurfaceDrawable() {
        private val fill = opaque(fill)
        private var pressed = false
        override fun isStateful(): Boolean = true
        override fun onStateChange(state: IntArray): Boolean {
            val next = android.R.attr.state_pressed in state && android.R.attr.state_enabled in state
            if (next == pressed) return false
            pressed = next
            invalidateSelf()
            return true
        }
        override fun getOutline(outline: Outline) {
            outline.setRoundRect(bounds, radiusDp * density)
            // The coloured soft halo below replaces Android's default black elevation shadow.
            outline.alpha = 0f
        }
        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val margin = min(if (shadow) 4f * density else density, min(bounds.width(), bounds.height()) / 8f)
            val face = RectF(bounds).apply { inset(margin, margin) }
            val radius = min(radiusDp * density, min(face.width(), face.height()) / 2f)
            if (shadow) {
                for (ring in 7 downTo 1) {
                    val spread = margin * ring / 7f
                    val soft = RectF(face).apply { inset(-spread, -spread); offset(0f, density * .5f) }
                    canvas.drawRoundRect(soft, radius + spread, radius + spread,
                        ink(withAlpha(theme.accent, 3 + (8 - ring))))
                }
            }
            if (hero) {
                canvas.drawRoundRect(face, radius, radius, ink(fill).apply {
                    shader = LinearGradient(face.left, face.top, face.right, face.bottom,
                        intArrayOf(0xfff0efd9.toInt(), theme.hero), null, Shader.TileMode.CLAMP)
                })
            } else canvas.drawRoundRect(face, radius, radius, ink(fill))
            if (pressed) canvas.drawRoundRect(face, radius, radius, ink(withAlpha(theme.accentText, 12)))
            canvas.drawRoundRect(face, radius, radius,
                ink(withAlpha(border ?: theme.border, if (pressed) 235 else 190), Paint.Style.STROKE, density * .8f))
        }
    }

    private class PaperPage(private val theme: AppearanceTheme, private val density: Float) : SurfaceDrawable() {
        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            canvas.drawRect(bounds, ink(theme.page).apply {
                shader = LinearGradient(0f, bounds.top.toFloat(), 0f, bounds.bottom.toFloat(),
                    theme.page, theme.surface, Shader.TileMode.CLAMP)
            })
            // Deterministic, low-contrast paper grain avoids pulses while keeping the surface warm.
            val step = maxOf(12f, 20f * density)
            var row = 0
            var y = bounds.top.toFloat()
            while (y < bounds.bottom) {
                var column = 0
                var x = bounds.left.toFloat()
                while (x < bounds.right) {
                    val variation = (column * 17 + row * 31) % 23
                    canvas.drawCircle(x + variation / 23f * step, y + ((variation * 7) % 23) / 23f * step,
                        maxOf(.5f, density * .4f), ink(withAlpha(theme.foreground, 4)))
                    x += step; column++
                }
                y += step; row++
            }
        }
    }

    private class HardSurface(fill: Int, private val density: Float, private val shadow: Boolean) : SurfaceDrawable() {
        private val fill = opaque(fill)
        private var pressed = false
        override fun isStateful(): Boolean = true
        override fun onStateChange(state: IntArray): Boolean {
            val next = android.R.attr.state_pressed in state && android.R.attr.state_enabled in state
            if (next == pressed) return false
            pressed = next
            invalidateSelf()
            return true
        }
        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val shadowSize = if (shadow) min(4f * density, min(bounds.width(), bounds.height()) / 4f) else 0f
            val face = RectF(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right - shadowSize, bounds.bottom - shadowSize)
            if (shadow && !pressed) {
                canvas.drawRect(RectF(face).apply { offset(shadowSize, shadowSize) }, ink(Color.BLACK))
            }
            canvas.drawRect(face, ink(fill))
            val stroke = min(3f * density, min(face.width(), face.height()) / 3f)
            face.inset(stroke / 2, stroke / 2)
            canvas.drawRect(face, ink(Color.BLACK, Paint.Style.STROKE, stroke))
        }
    }

    private class NeonSurface(private val theme: AppearanceTheme, fill: Int,
                              private val density: Float, private val radiusDp: Int,
                              private val border: Int?, private val glow: Boolean,
                              private val hero: Boolean = false) : SurfaceDrawable() {
        private val fill = opaque(fill)
        private var pressed = false
        override fun isStateful(): Boolean = true
        override fun onStateChange(state: IntArray): Boolean {
            val next = android.R.attr.state_pressed in state && android.R.attr.state_enabled in state
            if (next == pressed) return false
            pressed = next
            invalidateSelf()
            return true
        }
        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            val inset = min(3f * density, min(bounds.width(), bounds.height()) / 8f)
            val face = RectF(bounds).apply { inset(inset, inset) }
            val radius = radiusDp * density
            val outer = border ?: if (pressed) theme.brandCyan else theme.brandPink
            if (glow) {
                canvas.drawRoundRect(face, radius, radius,
                    ink(withAlpha(outer, if (pressed) 72 else 42), Paint.Style.STROKE, 6f * density))
            }
            if (hero) {
                val gradient = ink(Color.WHITE).apply {
                    shader = LinearGradient(face.left, face.top, face.right, face.bottom,
                        intArrayOf(0xff501b66.toInt(), 0xff352064.toInt(), 0xff075266.toInt()),
                        null, Shader.TileMode.CLAMP)
                }
                canvas.drawRoundRect(face, radius, radius, gradient)
            } else canvas.drawRoundRect(face, radius, radius, ink(fill))
            canvas.drawRoundRect(face, radius, radius, ink(outer, Paint.Style.STROKE, 1.5f * density))
            val inner = RectF(face).apply { inset(2.5f * density, 2.5f * density) }
            if (inner.width() > 0 && inner.height() > 0) {
                canvas.drawRoundRect(inner, maxOf(0f, radius - density), maxOf(0f, radius - density),
                    ink(withAlpha(if (pressed) theme.brandPink else theme.brandCyan, 210), Paint.Style.STROKE, density))
            }
            if (hero) {
                val checkpoint = canvas.save()
                canvas.clipRect(inner)
                // Restrained scanlines are static texture; text remains fully opaque and stable.
                var y = inner.top
                while (y < inner.bottom) {
                    canvas.drawLine(inner.left, y, inner.right, y,
                        ink(withAlpha(theme.brandPink, 12), Paint.Style.STROKE, density))
                    y += 5f * density
                }
                canvas.restoreToCount(checkpoint)
            }
        }
    }

    private class GridPage(private val theme: AppearanceTheme, private val density: Float) : SurfaceDrawable() {
        override fun draw(canvas: Canvas) {
            if (bounds.isEmpty) return
            canvas.drawRect(bounds, ink(opaque(theme.page)))
            var x = bounds.left.toFloat()
            while (x < bounds.right) {
                canvas.drawLine(x, bounds.top.toFloat(), x, bounds.bottom.toFloat(),
                    ink(withAlpha(theme.brandCyan, 22), Paint.Style.STROKE, density))
                x += 32f * density
            }
            var y = bounds.top.toFloat()
            while (y < bounds.bottom) {
                canvas.drawLine(bounds.left.toFloat(), y, bounds.right.toFloat(), y,
                    ink(withAlpha(theme.brandPurple, 26), Paint.Style.STROKE, density))
                y += 32f * density
            }
        }
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00ffffff) or (alpha shl 24)
}
