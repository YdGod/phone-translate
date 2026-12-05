package com.screentranslator.app.capture

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.screentranslator.app.MainActivity
import com.screentranslator.app.ScreenAccessService
import kotlin.math.roundToInt

/** API 34 window screenshots exclude accessibility overlays without hiding the visible translation. */
class AccessibleCaptureSession internal constructor(
    private val source: WindowCaptureSource,
    private val onFrame: (Bitmap) -> Unit,
    private val onSourceChanged: () -> Unit,
    private val onUnavailable: (String) -> Unit,
    private val onDisconnected: () -> Unit,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val shouldInvalidateOnTargetScroll: () -> Boolean = { true }
) {
    constructor(service: ScreenAccessService, onFrame: (Bitmap) -> Unit, onSourceChanged: () -> Unit,
                onUnavailable: (String) -> Unit, onDisconnected: () -> Unit,
                shouldInvalidateOnTargetScroll: () -> Boolean = { true }) :
        this(AccessibilityWindowSource(service), onFrame, onSourceChanged, onUnavailable, onDisconnected,
            shouldInvalidateOnTargetScroll = shouldInvalidateOnTargetScroll)

    private var started = false
    private var closed = false
    private var generation = 0L
    private var requestSequence = 0L
    private var pending: Long? = null
    private var pendingSince = 0L
    private var target: CaptureWindow? = null
    private var display: Rect? = null
    private var unavailableMessage: String? = null

    private val listener = object : ScreenAccessService.Listener {
        override fun onWindowEvent(windowId: Int, eventType: Int) {
            if (closed) return
            if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && windowId == target?.id) {
                if (shouldInvalidateOnTargetScroll()) {
                    generation++
                    onSourceChanged()
                }
            } else if (eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
                eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
                // Our own overlay/menu also emits these events. Only actual source changes matter.
                inspectTarget()
            }
        }
        override fun onDisconnected() {
            if (closed) return
            close()
            onDisconnected.invoke()
        }
    }

    private val poll = object : Runnable {
        override fun run() {
            if (closed) return
            capture()
            if (!closed) handler.postDelayed(this, 500L)
        }
    }

    fun start() {
        check(!closed) { "Capture session is closed" }
        if (started) return
        started = true
        source.addListener(listener)
        handler.post(poll)
    }

    private fun inspectTarget(): CaptureWindow? {
        if (closed) return null
        if (!source.connected) { listener.onDisconnected(); return null }
        val bounds = try { source.displayBounds() } catch (_: Exception) {
            unavailable("当前显示屏不可读取，请重新开启翻译")
            return null
        }
        val selected = if (source.settingsVisible || source.locked) null else {
            runCatching { CaptureWindowSelection.select(source.windows(), bounds) }.getOrNull()
        }
        if (selected != target || bounds != display) {
            target = selected
            display = Rect(bounds)
            generation++
            onSourceChanged()
        }
        if (selected == null) {
            val reason = when {
                source.settingsVisible -> "设置界面暂停识别 · 请返回目标应用"
                source.locked -> "屏幕已锁定，解锁后继续翻译"
                else -> "当前窗口不可读取或被键盘/系统窗口遮挡 · 返回目标应用后继续"
            }
            unavailable(reason)
        }
        return selected
    }

    private fun capture() {
        val chosen = inspectTarget() ?: return
        val now = SystemClock.uptimeMillis()
        if (pending != null) {
            if (now - pendingSince < 3_000L) return
            pending = null
            generation++
            onSourceChanged()
            unavailable("读取窗口超时，正在重试")
        }
        val requestedGeneration = generation
        val requestedDisplay = Rect(display!!)
        val requestId = ++requestSequence
        pending = requestId
        pendingSince = now
        source.capture(chosen.id) callback@ { result ->
            val bitmap = result.getOrNull()
            if (closed || pending != requestId) { bitmap?.recycle(); return@callback }
            pending = null
            val current = inspectTarget()
            if (closed || current != chosen || generation != requestedGeneration || display != requestedDisplay) {
                bitmap?.recycle(); return@callback
            }
            if (bitmap == null) {
                onSourceChanged()
                unavailable((result.exceptionOrNull() as? CaptureFailure)?.userMessage ?: "无法读取当前窗口，正在重试")
                return@callback
            }
            try {
                val composed = WindowFrameComposer.compose(bitmap, chosen.bounds, requestedDisplay)
                unavailableMessage = null
                onFrame(composed)
            } catch (_: Exception) {
                onSourceChanged()
                unavailable("窗口图像处理失败，请重新开启翻译")
            } finally { bitmap.recycle() }
        }
    }

    private fun unavailable(message: String) {
        if (message != unavailableMessage) {
            unavailableMessage = message
            onUnavailable(message)
        }
    }

    fun close() {
        if (closed) return
        closed = true
        generation++
        pending = null
        source.removeListener(listener)
        handler.removeCallbacks(poll)
    }
}

internal data class CaptureWindow(val id: Int, val type: Int, val layer: Int, val active: Boolean,
                                  val focused: Boolean, val bounds: Rect)

internal interface WindowCaptureSource {
    val connected: Boolean
    val settingsVisible: Boolean
    val locked: Boolean
    fun windows(): List<CaptureWindow>
    fun displayBounds(): Rect
    fun capture(windowId: Int, callback: (Result<Bitmap>) -> Unit)
    fun addListener(listener: ScreenAccessService.Listener)
    fun removeListener(listener: ScreenAccessService.Listener)
}

private class AccessibilityWindowSource(private val service: ScreenAccessService) : WindowCaptureSource {
    // Window metrics require a visual context. The service override preserves its overlay token.
    private val visualContext = service.createWindowContext(
        service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("当前没有可用显示屏"), WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null)
    override val connected get() = ScreenAccessService.instance === service
    override val settingsVisible get() = MainActivity.isSettingsVisible
    override val locked get() = service.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    override fun addListener(listener: ScreenAccessService.Listener) = service.addListener(listener)
    override fun removeListener(listener: ScreenAccessService.Listener) = service.removeListener(listener)
    override fun displayBounds(): Rect = Rect(visualContext.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds)
    override fun windows(): List<CaptureWindow> = service.windows.filter { it.displayId == Display.DEFAULT_DISPLAY }.map { window ->
        val bounds = Rect()
        window.getBoundsInScreen(bounds)
        CaptureWindow(window.id, window.type, window.layer, window.isActive, window.isFocused, bounds)
    }

    override fun capture(windowId: Int, callback: (Result<Bitmap>) -> Unit) {
        try {
            service.takeScreenshotOfWindow(windowId, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val buffer = screenshot.hardwareBuffer
                    var hardwareBitmap: Bitmap? = null
                    val result = runCatching {
                        hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            ?: error("Cannot wrap screenshot")
                        hardwareBitmap!!.copy(Bitmap.Config.ARGB_8888, false)
                            ?: error("Cannot copy screenshot")
                    }
                    hardwareBitmap?.recycle()
                    buffer.close()
                    callback(result)
                }
                override fun onFailure(errorCode: Int) {
                    val message = when (errorCode) {
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "当前页面禁止截图，无法翻译"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "随屏翻无障碍权限已失效，请重新开启"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "目标窗口已切换，正在重新读取"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "系统截图频率受限，稍后重试"
                        else -> "当前应用未提供窗口截图，请切换页面或重新开启"
                    }
                    callback(Result.failure(CaptureFailure(message)))
                }
            })
        } catch (_: Exception) {
            callback(Result.failure(CaptureFailure("无法读取窗口，请确认随屏翻无障碍服务已开启")))
        }
    }
}

internal class CaptureFailure(val userMessage: String) : Exception(userMessage)

internal object CaptureWindowSelection {
    fun select(windows: List<CaptureWindow>, screen: Rect): CaptureWindow? {
        val target = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
            !it.bounds.isEmpty && Rect.intersects(it.bounds, screen) && (it.active || it.focused) }
            .maxWithOrNull(compareBy<CaptureWindow> { it.focused }.thenBy { it.active }.thenBy { it.layer }) ?: return null
        val blocked = windows.any { other ->
            if (other.id == target.id || other.layer <= target.layer ||
                other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) return@any false
            val overlap = Rect(other.bounds)
            if (!overlap.intersect(target.bounds)) return@any false
            // Thin status/navigation bars are expected; keyboards, app popups and large
            // system surfaces must not be painted over with text from an obscured window.
            other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD ||
                other.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                overlap.width().toLong() * overlap.height() > screen.width().toLong() * screen.height() / 10
        }
        return target.takeUnless { blocked }
    }
}

internal object WindowFrameComposer {
    /** Window screenshot pixels are local to its surface; retain their screen offset. */
    fun compose(window: Bitmap, bounds: Rect, display: Rect): Bitmap {
        require(!bounds.isEmpty && !display.isEmpty)
        val scale = minOf(1f, 2048f / maxOf(display.width(), display.height()))
        val result = Bitmap.createBitmap((display.width() * scale).roundToInt().coerceAtLeast(1),
            (display.height() * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        result.eraseColor(Color.rgb(240, 240, 240))
        val destination = RectF((bounds.left - display.left) * scale, (bounds.top - display.top) * scale,
            (bounds.right - display.left) * scale, (bounds.bottom - display.top) * scale)
        Canvas(result).drawBitmap(window, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
        return result
    }
}
