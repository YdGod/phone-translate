package com.screentranslator.app.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import kotlin.math.roundToInt

/** Shared backgrounds for the app and floating menus. */
object StyleSurfaces {
    fun surface(
        context: Context,
        fill: Int = AppAppearance.surface,
        radius: Int = AppAppearance.radius,
        border: Int? = AppAppearance.border,
    ): GradientDrawable = GradientDrawable().apply {
        val density = context.resources.displayMetrics.density
        setColor(fill)
        cornerRadius = radius * density
        border?.let {
            setStroke(density.roundToInt().coerceAtLeast(1), ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused, android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(AppAppearance.accent, it),
            ))
        }
    }

    fun control(
        context: Context,
        fill: Int,
        border: Int? = AppAppearance.border,
        disabledFill: Int? = null,
    ): Drawable {
        val face = surface(context, fill, AppAppearance.buttonRadius, border)
        if (disabledFill != null) {
            face.color = ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(disabledFill, fill),
            )
        }

        val focused = if (fill == AppAppearance.accent) 0x4CFFFFFF else 0x402158B4
        val pressed = if (fill == AppAppearance.accent) 0x28FFFFFF else 0x280F294E
        val focusOrPress = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(focused, pressed),
        )
        return RippleDrawable(focusOrPress, face, null)
    }
}
