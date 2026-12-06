package com.screentranslator.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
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
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.captureRegionLabel
import com.screentranslator.app.ui.CaptureAppPicker
import com.screentranslator.app.overlay.RegionSelectionOverlay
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
    private var voiceMenuStatus: TextView? = null
    private var regionSelector: RegionSelectionOverlay? = null
    private val settings by lazy { SettingsRepository(this) }
    private var destroyed = false
    private val appearance = AppAppearance
    private var previousVoiceRunning = false
    private val voiceStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val running = VoiceTranslationService.running
            if (running == previousVoiceRunning) {
                if (running) voiceMenuStatus?.text = voiceStatusLabel()
                return
            }
            previousVoiceRunning = running
            bubble?.contentDescription = bubbleDescription(running)
            if (menu != null) {
                closeMenu()
                showMenu()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        previousVoiceRunning = VoiceTranslationService.running
        registerReceiver(voiceStatusReceiver, IntentFilter(VoiceTranslationService.ACTION_STATUS_CHANGED), Context.RECEIVER_NOT_EXPORTED)
    }

    private val healthCheck = object : Runnable {
        override fun run() {
            if (destroyed) return
            try {
                if (!isEnabled(this@BubbleService) || !Settings.canDrawOverlays(this@BubbleService) || TranslationService.isRunning) {
                    stopSelf()
                    return
                }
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
            contentDescription = bubbleDescription(VoiceTranslationService.running)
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

    private fun showMenu(choosingCaptureApp: Boolean = false) {
        if (destroyed) return
        try {
            if (!Settings.canDrawOverlays(this)) { stopSelf(); return }
            val context = uiContext ?: return
            val manager = windowManager ?: return
            val theme = appearance
            val region = settings.captureRegion
            val voiceRunning = VoiceTranslationService.running
            val content = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(20), dp(20), dp(20), dp(14))
            }
            val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            header.addView(TextView(context).apply {
                text = if (choosingCaptureApp) "选择翻译应用" else "随屏翻"
                textSize = 22f
                setTextColor(theme.foreground)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }, LinearLayout.LayoutParams(0, -2, 1f))
            header.addView(TextView(context).apply {
                text = if (voiceRunning) "语音翻译" else "待机"
                textSize = 11f
                setTextColor(theme.accent)
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = rounded(theme.accentSurface, theme.buttonRadius)
            })
            content.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
            val status = TextView(context).apply {
                text = if (voiceRunning) voiceStatusLabel()
                    else "尚未开始翻译\n截屏模式 · ${CaptureAppPicker.modeLabel(context, settings.captureAppPackage)}" +
                        "\n翻译范围 · ${captureRegionLabel(region)}"
                textSize = 13f
                setTextColor(theme.secondary)
                setLineSpacing(dp(3).toFloat(), 1f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = rounded(theme.surfaceAlt, theme.buttonRadius)
            }
            voiceMenuStatus = status.takeIf { voiceRunning }
            content.addView(status, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
            if (choosingCaptureApp) {
                val apps = CaptureAppPicker.apps(context)
                if (apps.isEmpty()) status.text = "没有可选的可启动应用"
                for (app in apps) {
                    addButton(content, app.label, primary = app.packageName == settings.captureAppPackage) {
                        settings.captureAppPackage = app.packageName
                        openMain(requestCapture = true)
                    }
                }
                addButton(content, "返回", quiet = true) { closeMenu(); showMenu() }
            } else if (voiceRunning) {
                addButton(content, "返回屏幕翻译", primary = true) { openMain(requestCapture = true) }
                addButton(content, "语音设置") { openVoiceSetup(startImmediately = false) }
                addButton(content, "结束语音翻译", destructive = true) {
                    closeMenu()
                    stopService(Intent(this, VoiceTranslationService::class.java))
                }
            } else {
                addButton(content, "开启翻译", primary = true) { openMain(requestCapture = true) }
                addButton(content, "语音翻译") { openVoiceSetup(startImmediately = true) }
                addButton(content, "应用模式 · 选择应用并开启") { closeMenu(); showMenu(choosingCaptureApp = true) }
                if (settings.captureAppPackage != null) addButton(content, "切换全屏模式") {
                    settings.captureAppPackage = null
                    closeMenu()
                    showMenu()
                }
                addButton(content, "框选翻译区域") { showRegionSelector() }
                if (region != "full") addButton(content, "恢复整幅画面") {
                    settings.captureRegion = "full"
                    closeMenu()
                    showMenu()
                }
            }
            if (!choosingCaptureApp) {
                addButton(content, "打开设置") { openMain(requestCapture = false) }
                content.addView(View(context).apply { setBackgroundColor(theme.border) },
                    LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(14); bottomMargin = dp(5) })
                addButton(content, "关闭悬浮球", quiet = true, destructive = true) {
                    getSharedPreferences(FLOW_PREFERENCES, MODE_PRIVATE).edit().putBoolean(ENABLED_KEY, false).apply()
                    stopSelf()
                }
            }
            addButton(content, "收起", quiet = true) { closeMenu() }
            val bounds = usableBounds()
            val width = minOf(dp(320), bounds.width() - dp(24)).coerceAtLeast(1)
            content.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            val height = minOf(content.measuredHeight, (bounds.height() - dp(24)).coerceAtLeast(1))
            val scroll = ScrollView(context).apply {
                isVerticalScrollBarEnabled = false
                clipToOutline = true
                background = rounded(theme.surface, theme.radius)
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
                          quiet: Boolean = false, destructive: Boolean = false, onClick: () -> Unit) {
        val context = uiContext ?: return
        val theme = appearance
        parent.addView(Button(context).apply {
            text = label
            textSize = 14f
            isAllCaps = false
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(when { destructive -> theme.danger; primary -> theme.onAccent; else -> theme.foreground })
            val fill = when {
                primary -> theme.accent
                quiet -> theme.surface
                else -> theme.surfaceAlt
            }
            background = StyleSurfaces.control(context, fill, if (primary) null else theme.border)
            minHeight = dp(if (primary) 54 else 48)
            minimumWidth = 0
            setPadding(dp(12), dp(10), dp(12), dp(10))
            stateListAnimator = null
            elevation = 0f
            setOnClickListener { onClick() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (quiet) 2 else 7) })
    }

    private fun showRegionSelector() {
        val context = uiContext ?: return
        val manager = windowManager ?: return
        if (regionSelector != null) return
        closeMenu()
        val selector = RegionSelectionOverlay(context, manager, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY)
        regionSelector = selector
        bubble?.visibility = View.INVISIBLE
        try {
            selector.show(NormalizedCaptureRegion.decode(settings.captureRegion), onConfirmed = { selected ->
                closeRegionSelector()
                settings.captureRegion = selected.encode()
                openMain(requestCapture = true)
            }, onCancelled = ::closeRegionSelector)
        } catch (error: Exception) {
            closeRegionSelector()
            Log.w(TAG, "Could not open translation region selector", error)
            toast(this, "无法打开翻译选框，请重试。")
        }
    }

    private fun closeRegionSelector() {
        val selector = regionSelector ?: return
        regionSelector = null
        selector.dismiss()
        bubble?.visibility = View.VISIBLE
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

    private fun openVoiceSetup(startImmediately: Boolean) {
        closeMenu()
        runCatching { startActivity(VoiceSetupActivity.launchIntent(this, startImmediately)) }.onFailure {
            toast(this, "未能打开语音翻译，请从随屏翻首页进入。")
        }
    }

    private fun bubbleDescription(voiceRunning: Boolean) =
        if (voiceRunning) "随屏翻语音悬浮球，点击展开，拖动移动" else "随屏翻待机悬浮球，点击展开，拖动移动"

    private fun voiceStatusLabel() = VoiceTranslationService.statusText.ifBlank { "正在听取声音" }

    private fun settingsIntent() = Intent(this, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    private fun closeMenu() {
        voiceMenuStatus = null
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

    private fun rounded(color: Int, radiusDp: Int): Drawable =
        StyleSurfaces.surface(uiContext ?: this, color, radiusDp)

    private fun dp(value: Int) = (value * (uiContext ?: this).resources.displayMetrics.density).toInt()

    private fun fail(message: String, error: Exception) {
        Log.w(TAG, message, error)
        toast(this, message)
        stopSelf()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        closeRegionSelector()
        closeMenu()
        updateBubble {
            val bounds = usableBounds()
            x = maxOf(bounds.left, bounds.right - width - dp(4))
            y = y.coerceIn(bounds.top, maxOf(bounds.top, bounds.bottom - height))
        }
    }

    override fun onDestroy() {
        destroyed = true
        unregisterReceiver(voiceStatusReceiver)
        isRunning = false
        handler.removeCallbacksAndMessages(null)
        closeRegionSelector()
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
        private val appearance = AppAppearance
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
        override fun onDraw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = appearance.surface
            canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
            paint.color = appearance.accent
            canvas.drawCircle(width / 2f, height / 2f, width * .425f, paint)
            paint.color = appearance.onAccent
            paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.DEFAULT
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
