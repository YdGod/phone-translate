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
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.WindowInsets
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
    private val selectedApp: () -> String? = { null },
    private val mayCaptureDisplay: () -> Boolean = { true },
    private val hideForDisplayCapture: (Boolean) -> Unit = {},
    private val captureProjected: (((Result<Bitmap>) -> Unit) -> Unit)? = null,
    private val observeForegroundApp: (String?) -> Unit = {},
) {
    constructor(service: ScreenAccessService, onFrame: (Bitmap) -> Unit, onSourceChanged: () -> Unit,
                onUnavailable: (String) -> Unit, onDisconnected: () -> Unit,
                shouldInvalidateOnTargetScroll: () -> Boolean = { true },
                onOcclusionChanged: (List<Rect>) -> Unit = {},
                onFrameOcclusion: (List<Rect>) -> Unit = {},
                selectedApp: () -> String? = { null },
                mayCaptureDisplay: () -> Boolean = { true },
                hideForDisplayCapture: (Boolean) -> Unit = {},
                captureProjected: (((Result<Bitmap>) -> Unit) -> Unit)? = null,
                observeForegroundApp: (String?) -> Unit = {}) :
        this(AccessibilityWindowSource(service), onFrame, onSourceChanged, onUnavailable, onDisconnected,
            shouldInvalidateOnTargetScroll = shouldInvalidateOnTargetScroll, onOcclusionChanged = onOcclusionChanged,
            onFrameOcclusion = onFrameOcclusion, selectedApp = selectedApp, mayCaptureDisplay = mayCaptureDisplay,
            hideForDisplayCapture = hideForDisplayCapture, captureProjected = captureProjected,
            observeForegroundApp = observeForegroundApp)

    private var started = false
    private var closed = false
    private var generation = 0L
    private var requestSequence = 0L
    private var pending: Long? = null
    private var pendingSince = 0L
    private var target: FrameTarget? = null
    private var preferDisplay = false
    private var displayHidden = false
    private var appFrameBounds: Rect? = null
    private var lastCompleteWindow: FrameTarget? = null
    private var occlusions: List<Rect> = emptyList()
    private var unavailableMessage: String? = null

    private val listener = object : ScreenAccessService.Listener {
        override fun onWindowEvent(windowId: Int, eventType: Int) {
            if (closed) return
            if (eventType == AccessibilityEvent.TYPE_VIEW_SCROLLED && windowId == target?.window?.id) {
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

    private fun inspectTarget(): FrameTarget? {
        if (closed) return null
        if (!source.connected) { listener.onDisconnected(); return null }
        val display = try { source.displayBounds() } catch (_: Exception) {
            updateTarget(null)
            unavailable("当前显示屏不可读取，请重新开启翻译")
            return null
        }
        if (source.settingsVisible || source.locked) {
            observeForegroundApp(null)
            updateTarget(null)
            unavailable(if (source.settingsVisible) "设置界面暂停识别 · 请返回目标应用" else "屏幕已锁定，解锁后继续翻译")
            return null
        }
        val content = runCatching { source.contentBounds(display) }.getOrElse { Rect(display) }
        val resolution = runCatching {
            val windows = source.windows()
            if (windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    (it.region?.let(::Region) ?: Region(it.bounds)).op(display, Region.Op.INTERSECT) }) {
                CaptureWindowSelection.Unavailable.OBSCURED
            } else resolveWithRecentWindow(windows, display, content)
        }.getOrDefault(CaptureWindowSelection.Unavailable.NO_WINDOW)
        val selection = resolution as? CaptureWindowSelection.Selection
        val window = selection?.target
        observeForegroundApp(window?.takeIf { it.active || it.focused || it.id == source.activeWindowId }?.packageName)
        val scope = selectedApp()
        val eligible = when {
            window != null -> window.packageName != source.ownPackage || source.ownPackage == null
            else -> scope == null && source.supportsDisplayCapture && resolution == CaptureWindowSelection.Unavailable.NO_WINDOW
        } && (scope == null || window?.packageName == scope) && (captureProjected == null || !scope.isNullOrEmpty())
        if (!eligible) {
            updateTarget(null)
            unavailable(when {
                resolution == CaptureWindowSelection.Unavailable.OBSCURED -> "页面被键盘或其他窗口遮挡 · 移开后继续"
                scope == "" -> "正在定位所选应用"
                scope != null -> "应用模式已暂停 · 返回选定应用后继续"
                else -> "正在等待可读取的画面"
            })
            return null
        }
        val selected = FrameTarget(window, Rect(display), Rect(content), scope,
            selection?.occlusions.orEmpty() + excludedBars(display, content))
        updateTarget(selected)
        return selected
    }

    private fun resolveWithRecentWindow(windows: List<CaptureWindow>, display: Rect, content: Rect): CaptureWindowSelection.Resolution {
        val activeId = source.activeWindowId
        val fresh = CaptureWindowSelection.resolve(windows, display, target?.window?.id, activeId, content)
        val selection = fresh as? CaptureWindowSelection.Selection ?: return fresh
        val recent = lastCompleteWindow ?: return fresh
        val prior = recent.window ?: return fresh
        val foreground = selection.target
        if (foreground.packageName != prior.packageName) {
            if (foreground.packageName != null) lastCompleteWindow = null
            return fresh
        }
        if (foreground.packageName == null || recent.display != display || windows.any { it.id == prior.id }) return fresh
        // A focused popup can temporarily remove its own app's main window from getWindows().
        // The previous ID is tried only under a freshly identified window of that same app.
        val behind = prior.copy(layer = minOf(prior.layer, foreground.layer - 1), active = false, focused = false)
        val recovered = CaptureWindowSelection.resolve(windows + behind, display, prior.id, activeId, content)
        return when (recovered) {
            CaptureWindowSelection.Unavailable.OBSCURED -> recovered
            is CaptureWindowSelection.Selection -> if (recovered.target.id == prior.id) recovered else fresh
            else -> fresh
        }
    }

    private fun updateTarget(newTarget: FrameTarget?) {
        if (!newTarget.sameSourceAs(target)) {
            revealCaptureOverlay()
            generation++
            preferDisplay = false
            appFrameBounds = null
            onSourceChanged()
        }
        target = newTarget
        refreshOcclusions()
    }

    private fun refreshOcclusions() {
        val current = target
        val outsideApp = current?.let { frame -> appFrameBounds?.let { excludedBars(frame.display, it) } }.orEmpty()
        val capturedToolbar = current?.window?.bounds?.takeIf {
            preferDisplay && it.width() >= current.display.width() * .6f && it.height() <= current.display.height() * .16f &&
                (it.bottom <= current.display.top + current.display.height() / 4 ||
                    it.top >= current.display.bottom - current.display.height() / 4)
        }
        updateOcclusions(current?.covered.orEmpty() + outsideApp + listOfNotNull(capturedToolbar))
    }

    private fun capture() {
        val chosen = inspectTarget() ?: return
        val now = SystemClock.uptimeMillis()
        if (pending != null) {
            if (now - pendingSince < 3_000L) return
            pending = null
            revealCaptureOverlay()
            generation++
            onSourceChanged()
            unavailable("读取窗口超时，正在重试")
        }
        val displayCapture = chosen.window == null || preferDisplay
        if (displayCapture && !mayCaptureDisplay()) return
        val requestedGeneration = generation
        val requestId = ++requestSequence
        pending = requestId
        pendingSince = now
        val receive: (Result<Bitmap>) -> Unit = callback@ { result ->
            val bitmap = result.getOrNull()
            if (closed || pending != requestId) { bitmap?.recycle(); return@callback }
            if (displayCapture) revealCaptureOverlay()
            pending = null
            val current = inspectTarget()
            if (closed || !current.sameSourceAs(chosen) || generation != requestedGeneration ||
                (displayCapture && !mayCaptureDisplay())) {
                bitmap?.recycle(); return@callback
            }
            if (bitmap == null) {
                val failure = result.exceptionOrNull() as? CaptureFailure
                if (!displayCapture && failure?.canFallback == true && switchToDisplay(chosen)) return@callback
                onSourceChanged()
                unavailable(failure?.userMessage ?: "无法读取当前画面，正在重试")
                return@callback
            }
            try {
                val bounds = if (displayCapture) chosen.display else windowPlacement(requireNotNull(chosen.window),
                    bitmap.width, bitmap.height, chosen.display, chosen.content)
                val verifiedAppBounds = bounds != null && chosen.window?.let { window ->
                    window.bounds.contains(bounds) || window.rootBounds?.contains(bounds) == true
                } == true
                if (bounds == null || (chosen.scope != null && !verifiedAppBounds) ||
                    WindowFrameComposer.hasOnlyEdgeContent(bitmap, darkCenterOnly = displayCapture || chosen.scope != null)) {
                    if (!displayCapture && switchToDisplay(chosen)) return@callback
                    onSourceChanged()
                    unavailable("当前应用返回的窗口画面不完整 · 正在重试")
                    return@callback
                }
                if (chosen.scope != null && bounds != appFrameBounds) {
                    appFrameBounds = Rect(bounds)
                    refreshOcclusions()
                }
                if (!displayCapture && chosen.window?.packageName != null) lastCompleteWindow = chosen
                val composed = WindowFrameComposer.composeWithOcclusion(bitmap, bounds, chosen.display, occlusions)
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
        if (!displayCapture) {
            val windowId = requireNotNull(chosen.window).id
            val projected = captureProjected
            if (projected == null) source.capture(windowId, receive)
            else projected { result ->
                val bitmap = result.getOrNull()
                // On Android 34/35 an app cannot tell an edge-to-edge app projection
                // from a display projection of the same size. Use only that window's pixels.
                val displaySized = bitmap != null && (
                    (bitmap.width == chosen.display.width() && bitmap.height == chosen.display.height()) ||
                        (bitmap.width == chosen.display.height() && bitmap.height == chosen.display.width())
                    )
                if (bitmap != null && displaySized) {
                    bitmap.recycle()
                    if (!closed && pending == requestId && inspectTarget().sameSourceAs(chosen) && generation == requestedGeneration) {
                        source.capture(windowId, receive)
                    } else receive(Result.failure(CaptureFailure("应用窗口已切换")))
                } else receive(result)
            }
            return
        }
        displayHidden = true
        hideForDisplayCapture(true)
        handler.postDelayed({
            if (pending != requestId) return@postDelayed
            if (closed || !mayCaptureDisplay() || !inspectTarget().sameSourceAs(chosen) || generation != requestedGeneration) {
                pending = null
                revealCaptureOverlay()
            } else source.captureDisplay(receive)
        }, DISPLAY_SETTLE_MILLIS)
    }

    private fun switchToDisplay(chosen: FrameTarget): Boolean {
        if (chosen.scope != null || !source.supportsDisplayCapture) return false
        preferDisplay = true
        unavailable("窗口截图不完整 · 正在读取屏幕画面")
        return true
    }

    private fun revealCaptureOverlay() {
        if (!displayHidden) return
        displayHidden = false
        hideForDisplayCapture(false)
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
        lastCompleteWindow = null
        revealCaptureOverlay()
        source.removeListener(listener)
        handler.removeCallbacks(poll)
        updateOcclusions(emptyList())
    }

    private companion object { const val DISPLAY_SETTLE_MILLIS = 50L }
}

internal data class CaptureWindow(val id: Int, val type: Int, val layer: Int, val active: Boolean,
                                  val focused: Boolean, val bounds: Rect,
                                  val region: Region? = null, val parentId: Int? = null,
                                  val packageName: String? = null, val rootBounds: Rect? = null)

private data class FrameTarget(val window: CaptureWindow?, val display: Rect, val content: Rect, val scope: String?,
                               val covered: List<Rect>)

private fun FrameTarget?.sameSourceAs(other: FrameTarget?): Boolean =
    this?.window?.id == other?.window?.id && this?.window?.bounds == other?.window?.bounds &&
        this?.window?.rootBounds == other?.window?.rootBounds && this?.window?.packageName == other?.window?.packageName &&
        this?.display == other?.display && this?.content == other?.content && this?.scope == other?.scope

private fun excludedBars(display: Rect, content: Rect): List<Rect> = listOf(
    Rect(display.left, display.top, display.right, content.top),
    Rect(display.left, content.bottom, display.right, display.bottom),
    Rect(display.left, content.top, content.left, content.bottom),
    Rect(content.right, content.top, display.right, content.bottom),
).filterNot { it.isEmpty }

internal interface WindowCaptureSource {
    val connected: Boolean
    val settingsVisible: Boolean
    val locked: Boolean
    val supportsDisplayCapture: Boolean get() = false
    val activeWindowId: Int? get() = null
    val ownPackage: String? get() = null
    fun windows(): List<CaptureWindow>
    fun displayBounds(): Rect
    fun contentBounds(display: Rect): Rect = Rect(display)
    fun capture(windowId: Int, callback: (Result<Bitmap>) -> Unit)
    fun captureDisplay(callback: (Result<Bitmap>) -> Unit) = callback(Result.failure(CaptureFailure("无法读取屏幕画面")))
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
    override val supportsDisplayCapture = true
    override val ownPackage get() = service.packageName
    override var activeWindowId: Int? = null
        private set
    override fun addListener(listener: ScreenAccessService.Listener) = service.addListener(listener)
    override fun removeListener(listener: ScreenAccessService.Listener) = service.removeListener(listener)
    private val metrics get() = visualContext.getSystemService(WindowManager::class.java).maximumWindowMetrics
    override fun displayBounds(): Rect = Rect(metrics.bounds)

    override fun contentBounds(display: Rect): Rect {
        val insets = metrics.windowInsets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        return Rect(display.left + insets.left, display.top + insets.top,
            display.right - insets.right, display.bottom - insets.bottom).takeUnless { it.isEmpty } ?: Rect(display)
    }

    override fun windows(): List<CaptureWindow> {
        // Only root identity and geometry are read. OCR still uses screenshot pixels.
        val activeRoot = runCatching { service.rootInActiveWindow }.getOrNull()
        activeWindowId = activeRoot?.windowId?.takeIf { it >= 0 }
        return service.windows.filter { it.displayId == Display.DEFAULT_DISPLAY }.map { window ->
            val region = Region().also(window::getRegionInScreen)
            val application = window.type == AccessibilityWindowInfo.TYPE_APPLICATION
            val root = if (application) {
                activeRoot?.takeIf { activeWindowId == window.id } ?: runCatching { window.getRoot(0) }.getOrNull()
            } else null
            val parent = if (application && (window.isFocused || window.isActive)) {
                runCatching { window.parent?.id }.getOrNull()
            } else null
            CaptureWindow(window.id, window.type, window.layer, window.isActive, window.isFocused, region.bounds,
                region, parent, root?.packageName?.toString(), root?.let { Rect().also(it::getBoundsInScreen) })
        }
    }

    override fun capture(windowId: Int, callback: (Result<Bitmap>) -> Unit) = screenshot(windowId, callback)
    override fun captureDisplay(callback: (Result<Bitmap>) -> Unit) = screenshot(null, callback)

    private fun screenshot(windowId: Int?, callback: (Result<Bitmap>) -> Unit) {
        try {
            val receiver = object : AccessibilityService.TakeScreenshotCallback {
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
                    callback(result.recoverCatching { throw CaptureFailure("无法处理系统截图", canFallback = windowId != null) })
                }
                override fun onFailure(errorCode: Int) {
                    val message = when (errorCode) {
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> "当前页面禁止截图，无法翻译"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "随屏翻无障碍权限已失效，请重新开启"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW -> "目标窗口已切换，正在重新读取"
                        AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "系统截图频率受限，稍后重试"
                        else -> "当前应用未提供窗口截图，请切换页面或重新开启"
                    }
                    val fallback = errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INVALID_WINDOW ||
                        errorCode == AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR
                    callback(Result.failure(CaptureFailure(message, canFallback = windowId != null && fallback)))
                }
            }
            if (windowId == null) service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor, receiver)
            else service.takeScreenshotOfWindow(windowId, service.mainExecutor, receiver)
        } catch (error: Exception) {
            callback(Result.failure(CaptureFailure("无法读取窗口，请确认随屏翻无障碍服务已开启",
                canFallback = windowId != null && error !is SecurityException)))
        }
    }
}

internal class CaptureFailure(val userMessage: String, val canFallback: Boolean = false) : Exception(userMessage)

internal object WindowFrameComposer {
    data class Frame(val bitmap: Bitmap, val occlusions: List<Rect>)

    fun compose(window: Bitmap, bounds: Rect, display: Rect, occlusions: List<Rect> = emptyList()): Bitmap =
        composeWithOcclusion(window, bounds, display, occlusions).bitmap

    /** Some vendor window screenshots return their chrome but leave the entire content area blank. */
    fun hasOnlyEdgeContent(bitmap: Bitmap, darkCenterOnly: Boolean): Boolean {
        val center = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
        if (darkCenterOnly && Color.red(center) + Color.green(center) + Color.blue(center) > 36) return false
        fun differs(pixel: Int): Boolean = kotlin.math.abs(Color.red(pixel) - Color.red(center)) +
            kotlin.math.abs(Color.green(pixel) - Color.green(center)) + kotlin.math.abs(Color.blue(pixel) - Color.blue(center)) > 48
        var edgeContent = false
        for (row in 0 until 40) {
            val y = ((row + .5) * bitmap.height / 40).toInt()
            for (column in 0 until 24) {
                val x = ((column + .5) * bitmap.width / 24).toInt()
                if (!differs(bitmap.getPixel(x, y))) continue
                if (row in 8..31) return false
                edgeContent = true
            }
        }
        return edgeContent
    }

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
