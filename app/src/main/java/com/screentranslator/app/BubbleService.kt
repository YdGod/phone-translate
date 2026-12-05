package com.screentranslator.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.screentranslator.app.ui.AppAppearance
import com.screentranslator.app.ui.StyleSurfaces
import kotlin.math.abs

/** A user-controlled standby bubble. It never captures the screen or creates a translator. */
class BubbleService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var uiContext: Context? = null
    private var windowManager: WindowManager? = null
    private var bubble: BubbleView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var menu: View? = null
    private var destroyed = false
    private val appearance get() = AppAppearance.load(this)

    private val healthCheck = object : Runnable {
        override fun run() {
            if (destroyed) return
            try {
                if (!isEnabled(this@BubbleService) || !Settings.canDrawOverlays(this@BubbleService) || TranslationService.isRunning) {
                    stopSelf()
                    return
                }
                bubble?.refreshAppearance()
            } catch (error: Exception) {
                fail("悬浮球暂时不可用，请返回随屏翻重新开启。", error)
                return
            }
            handler.postDelayed(this, 1500)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CLOSE -> {
                // Explicit user dismissal, unlike a temporary handoff to the capture service.
                getSharedPreferences(FLOW_PREFERENCES, MODE_PRIVATE).edit().putBoolean(ENABLED_KEY, false).apply()
                stopSelf()
            }
            ACTION_HIDE -> stopSelf()
            ACTION_SHOW -> {
                try {
                    if (!isEnabled(this) || !Settings.canDrawOverlays(this) || TranslationService.isRunning) {
                        stopSelf()
                        return START_NOT_STICKY
                    }
                    startForegroundNotification()
                    if (bubble == null) attachBubble()
                    bubble?.refreshAppearance()
                    isRunning = bubble != null
                    handler.removeCallbacks(healthCheck)
                    handler.postDelayed(healthCheck, 1500)
                } catch (error: Exception) {
                    fail("悬浮球未能显示，请检查系统悬浮窗权限后重试。", error)
                }
            }
            else -> stopSelf()
        }
        // A killed session is not silently recreated; the user can reopen the app.
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "待机悬浮球", NotificationManager.IMPORTANCE_LOW).apply {
            description = "右侧悬浮入口运行状态；可随时关闭"
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(this, 20, settingsIntent(), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val close = PendingIntent.getService(this, 21, Intent(this, BubbleService::class.java).setAction(ACTION_CLOSE), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_translate)
            .setContentTitle("随屏翻悬浮球已开启")
            .setContentText("点击进入配置；悬浮球可开启翻译。当前没有读取屏幕。")
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .addAction(Notification.Action.Builder(null, "关闭悬浮球", close).build())
            .build()
        // Foreground service startup is allowed even if notification permission was declined.
        startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
    }

    private fun attachBubble() {
        val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("No display available")
        val context = createDisplayContext(display).createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        uiContext = context
        val manager = context.getSystemService(WindowManager::class.java)
        windowManager = manager
        val bounds = usableBounds()
        val size = dp(48)
        val params = overlayParams(size, size).apply {
            x = maxOf(bounds.left, bounds.right - size - dp(4))
            y = (bounds.top + bounds.height() / 3).coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - size))
        }
        val view = BubbleView(context).apply {
            contentDescription = "随屏翻待机悬浮球，点击展开，拖动移动"
            isFocusable = true
        }
        var downX = 0f
        var downY = 0f
        var originX = 0
        var originY = 0
        var dragging = false
        view.setOnTouchListener { touched, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.rawX
                    downY = event.rawY
                    originX = params.x
                    originY = params.y
                    dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - downX) + abs(event.rawY - downY) > dp(8)) dragging = true
                    if (dragging) {
                        closeMenu()
                        updateBubble {
                            val available = usableBounds()
                            x = (originX + event.rawX - downX).toInt().coerceIn(available.left, maxOf(available.left, available.right - size))
                            y = (originY + event.rawY - downY).toInt().coerceIn(available.top, maxOf(available.top, available.bottom - size))
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) touched.performClick() else snapToEdge()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { if (dragging) snapToEdge(); true }
                else -> true
            }
        }
        view.setOnClickListener {
            if (menu == null) showMenu() else closeMenu()
        }
        bubble = view
        bubbleParams = params
        manager.addView(view, params)
    }

    private fun showMenu() {
        if (destroyed) return
        try {
            if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
            val context = uiContext ?: return
            val manager = windowManager ?: return
            val theme = appearance
            bubble?.refreshAppearance()
            val content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(14))
            }
            val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            header.addView(TextView(context).apply {
                text = "随屏翻"
                textSize = if (theme.isNeo) 26f else 22f
                setTextColor(theme.foreground)
                typeface = Typeface.create(if (theme.id == "paper") "serif" else theme.titleFont,
                    if (theme.isNeo) Typeface.BOLD else Typeface.NORMAL)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            header.addView(TextView(context).apply {
                text = "待机"
                textSize = 11f
                typeface = Typeface.create(theme.bodyFont, Typeface.NORMAL)
                setTextColor(theme.accentText)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = rounded(if (theme.isNeo) theme.brandPink else theme.surfaceAlt,
                    if (theme.isNeo) 0 else if (theme.isVapor) 4 else 24)
            })
            content.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
            content.addView(TextView(context).apply {
                text = "尚未开始翻译。点击开启，或先配置翻译服务。"
                textSize = 13f
                typeface = Typeface.create(theme.bodyFont, Typeface.NORMAL)
                setTextColor(theme.secondary)
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rounded(theme.surfaceAlt, theme.buttonRadius)
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            addButton(content, "开启翻译", primary = true) { openMain(requestCapture = true) }
            addButton(content, "打开设置", highlight = theme.isNeo) { openMain(requestCapture = false) }
            content.addView(View(context).apply { setBackgroundColor(theme.border) },
                LinearLayout.LayoutParams(-1, dp(if (theme.isNeo) 3 else 1).coerceAtLeast(1)).apply { topMargin = dp(14); bottomMargin = dp(5) })
            addButton(content, "关闭悬浮球", quiet = true, destructive = true) {
                getSharedPreferences(FLOW_PREFERENCES, MODE_PRIVATE).edit().putBoolean(ENABLED_KEY, false).apply()
                stopSelf()
            }
            addButton(content, "收起", quiet = true) { closeMenu() }
            val bounds = usableBounds()
            val width = minOf(dp(320), bounds.width() - dp(24)).coerceAtLeast(1)
            content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val height = minOf(content.measuredHeight, (bounds.height() - dp(24)).coerceAtLeast(1))
            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                clipToOutline = !theme.isNeo && !theme.isVapor
                background = rounded(theme.surface, theme.radius, border = true, shadow = true)
                elevation = if (theme.isNeo || theme.isVapor || theme.isGhibli || theme.isCorporate) 0f else dp(12).toFloat()
                addView(content, android.widget.FrameLayout.LayoutParams(-1, -2))
            }
            val params = overlayParams(width, height).apply {
                x = bounds.left + (bounds.width() - width) / 2
                y = (bubbleParams?.y ?: bounds.top).coerceIn(bounds.top + dp(12), maxOf(bounds.top + dp(12), bounds.bottom - dp(12) - height))
                flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
            }
            scroll.setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) { closeMenu(); true } else false
            }
            manager.addView(scroll, params)
            menu = scroll
        } catch (error: Exception) {
            fail("无法显示悬浮菜单，请从通知返回随屏翻。", error)
        }
    }

    private fun addButton(parent: LinearLayout, label: String, primary: Boolean = false,
                          quiet: Boolean = false, destructive: Boolean = false, highlight: Boolean = false, onClick: () -> Unit) {
        val context = uiContext ?: return
        val theme = appearance
        parent.addView(Button(context).apply {
            text = label
            textSize = 14f
            isAllCaps = false
            typeface = Typeface.create(if (theme.isNeo || theme.isVapor) theme.bodyFont else "sans-serif-medium",
                if (theme.isNeo) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(when { destructive -> theme.danger; primary -> theme.onAccent; else -> theme.foreground })
            val fill = when { primary -> if (theme.isNeo) theme.brandPink else theme.accent; highlight -> theme.accent; quiet -> theme.surface; else -> theme.surfaceAlt }
            val face = rounded(fill, theme.buttonRadius, shadow = theme.isNeo || !quiet)
            background = if (theme.isNeo) face else RippleDrawable(ColorStateList.valueOf(theme.border), face, null)
            minHeight = dp(if (primary) 54 else 48)
            minimumWidth = 0
            setPadding(dp(12), dp(10), dp(12), dp(10))
            stateListAnimator = null
            elevation = 0f
            setOnClickListener { onClick() }
            StyleSurfaces.bindPress(this, theme)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (theme.isNeo) 10 else if (quiet) 2 else 7) })
    }

    private fun openMain(requestCapture: Boolean) {
        closeMenu()
        try {
            val intent = settingsIntent()
            if (requestCapture) intent.action = MainActivity.ACTION_REQUEST_CAPTURE
            startActivity(intent)
        } catch (error: Exception) {
            Log.w(TAG, "Could not open settings from standby bubble", error)
            toast(this, "未能打开随屏翻。请点击通知进入，并检查系统的后台弹出界面权限。")
        }
    }

    private fun settingsIntent() = Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun closeMenu() {
        val old = menu ?: return
        menu = null
        runCatching { windowManager?.removeView(old) }
    }

    private fun updateBubble(change: WindowManager.LayoutParams.() -> Unit) {
        val view = bubble ?: return
        val params = bubbleParams ?: return
        try {
            params.change()
            windowManager?.updateViewLayout(view, params)
        } catch (error: Exception) {
            fail("悬浮球已暂停，请检查悬浮窗权限后重新开启。", error)
        }
    }

    private fun snapToEdge() = updateBubble {
        val bounds = usableBounds()
        x = if (x + width / 2 < bounds.centerX()) bounds.left + dp(4)
            else maxOf(bounds.left, bounds.right - width - dp(4))
        y = y.coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - height))
    }

    private fun usableBounds(): Rect {
        val metrics = windowManager?.maximumWindowMetrics ?: error("Overlay window unavailable")
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val bounds = Rect(metrics.bounds)
        bounds.left += insets.left
        bounds.top += insets.top
        bounds.right -= insets.right
        bounds.bottom -= insets.bottom
        return bounds
    }

    private fun overlayParams(width: Int, height: Int) = WindowManager.LayoutParams(
        width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT
    ).apply {
        // Physical screen coordinates must not reverse when the phone locale is RTL.
        gravity = Gravity.TOP or Gravity.LEFT
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    }

    private fun rounded(color: Int, radiusDp: Int, border: Boolean = false, shadow: Boolean = false): Drawable =
        StyleSurfaces.surface(uiContext ?: this, appearance, fill = color, radius = radiusDp,
            border = if (border) { if (appearance.isVapor) appearance.brandPink else appearance.border } else null, shadow = shadow)

    private fun dp(value: Int) = (value * (uiContext ?: this).resources.displayMetrics.density).toInt()

    private fun fail(message: String, error: Exception) {
        Log.w(TAG, message, error)
        toast(this, message)
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        closeMenu()
        updateBubble {
            val bounds = usableBounds()
            x = maxOf(bounds.left, bounds.right - width - dp(4))
            y = y.coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - height))
        }
    }

    override fun onDestroy() {
        destroyed = true
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        closeMenu()
        bubble?.let { view -> runCatching { windowManager?.removeView(view) } }
        bubble = null
        bubbleParams = null
        windowManager = null
        uiContext = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private class BubbleView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var appearance = AppAppearance.load(context)
        fun refreshAppearance() {
            val updated = AppAppearance.load(context)
            if (appearance.id != updated.id) { appearance = updated; invalidate() }
        }
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
        override fun onDraw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            when {
                appearance.isNeo -> {
                    paint.color = Color.BLACK
                    val offset = resources.displayMetrics.density * 2f
                    canvas.drawCircle(width / 2f + offset, height / 2f + offset, width * .44f, paint)
                    canvas.drawCircle(width / 2f, height / 2f, width * .445f, paint)
                    paint.color = appearance.accent
                    canvas.drawCircle(width / 2f, height / 2f, width * .375f, paint)
                }
                appearance.isVapor -> {
                    paint.color = appearance.brandCyan
                    canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .44f, paint)
                    paint.color = appearance.brandPink
                    canvas.drawCircle(width / 2f, height / 2f, width * .415f, paint)
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .385f, paint)
                    paint.color = appearance.accent
                    canvas.drawCircle(width / 2f, height / 2f, width * .35f, paint)
                }
                appearance.isGhibli -> {
                    paint.color = appearance.border
                    canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .445f, paint)
                    paint.color = appearance.accent
                    canvas.drawCircle(width / 2f, height / 2f, width * .41f, paint)
                }
                else -> {
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
                    paint.color = appearance.accent
                    canvas.drawCircle(width / 2f, height / 2f, width * .425f, paint)
                }
            }
            paint.color = appearance.onAccent
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create(appearance.bodyFont, if (appearance.isNeo) Typeface.BOLD else Typeface.NORMAL)
            paint.textSize = width * .38f
            val baseline = height / 2f - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
            canvas.drawText("译", width / 2f, baseline, paint)
        }
    }

    companion object {
        const val ACTION_SHOW = "com.screentranslator.app.SHOW_BUBBLE"
        const val ACTION_HIDE = "com.screentranslator.app.HIDE_BUBBLE"
        const val ACTION_CLOSE = "com.screentranslator.app.CLOSE_BUBBLE"
        const val FLOW_PREFERENCES = "app_flow"
        const val ENABLED_KEY = "bubble_enabled"
        private const val CHANNEL = "standby_bubble"
        private const val NOTIFICATION_ID = 1002
        private const val TAG = "BubbleService"

        @Volatile var isRunning: Boolean = false
            private set

        fun isEnabled(context: Context): Boolean = context.getSharedPreferences(FLOW_PREFERENCES, MODE_PRIVATE)
            .getBoolean(ENABLED_KEY, false)

        /** Called from the visible Activity or an existing foreground service. */
        fun show(context: Context): Boolean {
            return try {
                if (!isEnabled(context) || !Settings.canDrawOverlays(context) || TranslationService.isRunning) return false
                context.startForegroundService(Intent(context, BubbleService::class.java).setAction(ACTION_SHOW))
                true
            } catch (error: Exception) {
                Log.w(TAG, "Could not start standby bubble", error)
                toast(context, "悬浮球未能启动，请返回随屏翻重新开启，并检查系统后台运行权限。")
                false
            }
        }

        /** Temporary handoff; the user's bubble_enabled preference is deliberately retained. */
        fun hide(context: Context): Boolean = try {
            context.stopService(Intent(context, BubbleService::class.java))
        } catch (error: Exception) {
            Log.w(TAG, "Could not stop standby bubble", error)
            false
        }

        private fun toast(context: Context, message: String) {
            runCatching { Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show() }
        }
    }
}
