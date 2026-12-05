package com.screentranslator.app.voice

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.text.TextUtils
import android.view.Display
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.TextView
import kotlin.math.roundToInt

internal class VoiceSubtitleOverlay(context: Context) {
    private val display = checkNotNull(context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY))
    private val windowContext = context.createDisplayContext(display)
        .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    private val windowManager = windowContext.getSystemService(WindowManager::class.java)
    private val caption = TextView(windowContext).apply {
        setTextColor(Color.WHITE)
        textSize = 18f
        gravity = Gravity.CENTER
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply {
            setColor(Color.BLACK)
            cornerRadius = dp(5).toFloat()
        }
    }
    private var attached = false

    fun show(text: String) {
        caption.text = text
        if (attached) return
        windowManager.addView(caption, layoutParams())
        attached = true
    }

    fun onConfigurationChanged() {
        if (attached) windowManager.updateViewLayout(caption, layoutParams())
    }

    fun close() {
        if (!attached) return
        runCatching { windowManager.removeViewImmediate(caption) }
        attached = false
    }

    private fun layoutParams(): WindowManager.LayoutParams {
        val metrics = windowManager.currentWindowMetrics
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        val width = (metrics.bounds.width() - insets.left - insets.right - dp(32)).coerceIn(1, dp(760))
        return WindowManager.LayoutParams(width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            fitInsetsTypes = 0
            y = insets.bottom + dp(18)
            x = (insets.left - insets.right) / 2
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            alpha = minOf(0.8f, windowContext.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch)
        }
    }

    private fun dp(value: Int): Int = (value * windowContext.resources.displayMetrics.density).roundToInt()
}
