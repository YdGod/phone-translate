package com.screentranslator.app.capture

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.graphics.RegionIterator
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
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** API 34 window screenshots exclude accessibility overlays without hiding the visible translation. */
class AccessibleCaptureSession internal constructor(
    private val source: WindowCaptureSource,
    private val onFrame: (Bitmap) -> Unit,
    private val onSourceChanged: () -> Unit,
    private val onUnavailable: (String) -> Unit,
    private val onDisconnected: () -> Unit,
    private val handler: Handler = Handler(Looper.getMainLooper()),
    private val shouldInvalidateOnTargetScroll: () -> Boolean = { true },
    private val onOcclusionChanged: (List<Rect>) -> Unit = {},
    private val onFrameOcclusion: (List<Rect>) -> Unit = {},
) {
    constructor(service: ScreenAccessService, onFrame: (Bitmap) -> Unit, onSourceChanged: () -> Unit,
                onUnavailable: (String) -> Unit, onDisconnected: () -> Unit,
                shouldInvalidateOnTargetScroll: () -> Boolean = { true },
                onOcclusionChanged: (List<Rect>) -> Unit = {},
                onFrameOcclusion: (List<Rect>) -> Unit = {}) :
        this(AccessibilityWindowSource(service), onFrame, onSourceChanged, onUnavailable, onDisconnected,
            shouldInvalidateOnTargetScroll = shouldInvalidateOnTargetScroll, onOcclusionChanged = onOcclusionChanged,
            onFrameOcclusion = onFrameOcclusion)

    private var started = false
    private var closed = false
    private var generation = 0L
    private var requestSequence = 0L
    private var pending: Long? = null
    private var pendingSince = 0L
    private var target: CaptureWindow? = null
    private var display: Rect? = null
    private var occlusions: List<Rect> = emptyList()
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
            updateOcclusions(emptyList())
            return null
        }
        val settingsVisible = source.settingsVisible
        val locked = source.locked
        val resolution = if (settingsVisible || locked) null else {
            runCatching { CaptureWindowSelection.resolve(source.windows(), bounds, target?.id) }.getOrNull()
        }
        val selection = resolution as? CaptureWindowSelection.Selection
        val selected = selection?.target
        val changed = !selected.sameGeometryAs(target) || bounds != display
        target = selected
        display = Rect(bounds)
        if (changed) {
            generation++
            onSourceChanged()
        }
        updateOcclusions(selection?.occlusions.orEmpty())
        if (selected == null) {
            val reason = when {
                settingsVisible -> "设置界面暂停识别 · 请返回目标应用"
                locked -> "屏幕已锁定，解锁后继续翻译"
                resolution == CaptureWindowSelection.Unavailable.OBSCURED -> "页面被键盘或其他窗口遮挡 · 移开后继续"
                else -> "系统暂未提供可读取的应用窗口 · 正在重试"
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
            if (closed || !current.sameGeometryAs(chosen) || generation != requestedGeneration || display != requestedDisplay) {
                bitmap?.recycle(); return@callback
            }
            if (bitmap == null) {
                onSourceChanged()
                unavailable((result.exceptionOrNull() as? CaptureFailure)?.userMessage ?: "无法读取当前窗口，正在重试")
                return@callback
            }
            try {
                val composed = WindowFrameComposer.composeWithOcclusion(bitmap, chosen.bounds, requestedDisplay, occlusions)
                try {
                    onFrameOcclusion(composed.occlusions)
                } catch (error: Exception) {
                    composed.bitmap.recycle()
                    throw error
                }
                unavailableMessage = null
                onFrame(composed.bitmap)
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

    private fun updateOcclusions(newOcclusions: List<Rect>) {
        if (occlusions == newOcclusions) return
        occlusions = newOcclusions
        onOcclusionChanged(newOcclusions.map(::Rect))
    }

    fun close() {
        if (closed) return
        closed = true
        generation++
        pending = null
        source.removeListener(listener)
        handler.removeCallbacks(poll)
        updateOcclusions(emptyList())
    }
}

internal data class CaptureWindow(val id: Int, val type: Int, val layer: Int, val active: Boolean,
                                  val focused: Boolean, val bounds: Rect,
                                  val region: Region? = null, val parentId: Int? = null)

private fun CaptureWindow?.sameGeometryAs(other: CaptureWindow?): Boolean = this?.id == other?.id && this?.bounds == other?.bounds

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
        val region = Region()
        window.getRegionInScreen(region)
        val parent = if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION && (window.isFocused || window.isActive)) {
            runCatching { window.parent?.id }.getOrNull()
        } else null
        CaptureWindow(window.id, window.type, window.layer, window.isActive, window.isFocused, bounds, region, parent)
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
    sealed interface Resolution
    data class Selection(val target: CaptureWindow, val occlusions: List<Rect>) : Resolution
    enum class Unavailable : Resolution { NO_WINDOW, OBSCURED }

    fun resolve(windows: List<CaptureWindow>, screen: Rect, previousTargetId: Int? = null): Resolution {
        val apps = windows.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
            Rect.intersects(it.bounds, screen) && it.region?.isEmpty != true }
        val focusedApp = apps.filter { it.active || it.focused }.maxWithOrNull(focusOrder)
        val previousApp = apps.firstOrNull { it.id == previousTargetId }
        val target = if (focusedApp != null) {
            val parent = apps.firstOrNull { it.id == focusedApp.parentId }
            listOfNotNull(parent, previousApp).firstOrNull { isMinorPopupOf(focusedApp, it, screen) }
                ?: apps.singleOrNull { it.active && isMinorPopupOf(focusedApp, it, screen) }
                ?: focusedApp
        } else {
            val popup = windows.filter { (it.active || it.focused) && it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                Rect.intersects(it.bounds, screen) && it.region?.isEmpty != true }
                .maxWithOrNull(focusOrder) ?: return Unavailable.NO_WINDOW
            if (popup.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return Unavailable.OBSCURED
            previousApp?.takeIf { isMinorPopupOf(popup, it, screen) ||
                (popup.layer > it.layer && popup.copyRegion().op(it.bounds, Region.Op.INTERSECT)) }
                ?: apps.singleOrNull { isMinorPopupOf(popup, it, screen) } ?: return Unavailable.NO_WINDOW
        }

        val visibleBounds = Rect(target.bounds)
        if (!visibleBounds.intersect(screen)) return Unavailable.NO_WINDOW
        val covered = Region()
        for (other in windows) {
            if (other.id == target.id || other.layer <= target.layer ||
                other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val overlap = other.copyRegion().apply { op(visibleBounds, Region.Op.INTERSECT) }
            if (overlap.isEmpty) continue
            if (other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return Unavailable.OBSCURED
            covered.op(overlap, Region.Op.UNION)
        }
        val occlusions = rectangles(covered)
        if (occlusions.sumOf(::area) > area(visibleBounds) / COVERAGE_DIVISOR) return Unavailable.OBSCURED
        return Selection(target, occlusions)
    }

    private fun isMinorPopupOf(popup: CaptureWindow, app: CaptureWindow, screen: Rect): Boolean {
        if (popup.id == app.id || popup.layer <= app.layer) return false
        val appBounds = Rect(app.bounds)
        if (!appBounds.intersect(screen)) return false
        val popupRegion = popup.copyRegion().apply { op(screen, Region.Op.INTERSECT) }
        // A system notification can take focus in the status bar just outside the app.
        val onApp = popup.type == AccessibilityWindowInfo.TYPE_SYSTEM || appBounds.contains(popupRegion.bounds)
        return !popupRegion.isEmpty && onApp &&
            rectangles(popupRegion).sumOf(::area) <= area(appBounds) / COVERAGE_DIVISOR
    }

    private fun rectangles(region: Region): List<Rect> = buildList {
        val iterator = RegionIterator(region)
        val rectangle = Rect()
        while (iterator.next(rectangle)) add(Rect(rectangle))
    }.sortedWith(compareBy<Rect> { it.top }.thenBy { it.left }.thenBy { it.bottom }.thenBy { it.right })

    private fun CaptureWindow.copyRegion() = region?.let(::Region) ?: Region(bounds)

    private fun area(bounds: Rect): Long = bounds.width().toLong() * bounds.height()

    private val focusOrder = compareBy<CaptureWindow> { it.focused }.thenBy { it.active }.thenBy { it.layer }
    private const val COVERAGE_DIVISOR = 10
}

internal object WindowFrameComposer {
    data class Frame(val bitmap: Bitmap, val occlusions: List<Rect>)

    fun compose(window: Bitmap, bounds: Rect, display: Rect, occlusions: List<Rect> = emptyList()): Bitmap =
        composeWithOcclusion(window, bounds, display, occlusions).bitmap

    /** Window screenshot pixels are local to its surface; retain their screen offset. */
    fun composeWithOcclusion(window: Bitmap, bounds: Rect, display: Rect, occlusions: List<Rect>): Frame {
        require(!bounds.isEmpty && !display.isEmpty)
        val scale = minOf(1f, 2048f / maxOf(display.width(), display.height()))
        val result = Bitmap.createBitmap((display.width() * scale).roundToInt().coerceAtLeast(1),
            (display.height() * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val background = Color.rgb(240, 240, 240)
        result.eraseColor(background)
        val destination = RectF((bounds.left - display.left) * scale, (bounds.top - display.top) * scale,
            (bounds.right - display.left) * scale, (bounds.bottom - display.top) * scale)
        val canvas = Canvas(result)
        canvas.drawBitmap(window, null, destination, Paint(Paint.FILTER_BITMAP_FLAG))
        val cover = Paint().apply { color = background }
        val frameOcclusions = occlusions.mapNotNull { rectangle ->
            val area = Rect(rectangle)
            if (!area.intersect(bounds) || !area.intersect(display)) return@mapNotNull null
            Rect(floor((area.left - display.left) * scale).toInt(), floor((area.top - display.top) * scale).toInt(),
                ceil((area.right - display.left) * scale).toInt(), ceil((area.bottom - display.top) * scale).toInt())
                .takeIf { it.intersect(0, 0, result.width, result.height) }
        }
        frameOcclusions.forEach { canvas.drawRect(it, cover) }
        return Frame(result, frameOcclusions)
    }
}
