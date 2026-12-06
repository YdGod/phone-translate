package com.screentranslator.app.overlay

import android.content.Context
import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.util.Log
import com.screentranslator.app.VoiceSetupActivity
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.RenderingSummary
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.data.captureRegionLabel
import com.screentranslator.app.ui.AppAppearance
import com.screentranslator.app.ui.CaptureAppPicker
import com.screentranslator.app.ui.StyleSurfaces
import kotlin.math.abs

class OverlayController(serviceContext: Context, private val callbacks: Callbacks) {
    interface Callbacks {
        fun translateOnce()
        fun toggleAuto()
        fun openSettings()
        fun stop()
        fun onPanelChanged(open: Boolean)
        fun onRegionSelected(region: NormalizedCaptureRegion?) = Unit
        fun onCaptureAppSelected(packageName: String?) = Unit
        fun onOutsideTouch() = Unit
        fun onRenderingSummary(summary: RenderingSummary) = Unit
    }

    private val service = serviceContext as? AccessibilityService
        ?: error("请先开启随屏翻的无障碍屏幕翻译服务")
    // AccessibilityService overrides this factory to retain its system-issued overlay token.
    // Creating a generic application window context would lose that token and fail on devices.
    private val context = service.createWindowContext(
        service.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            ?: error("当前没有可用显示屏，请解锁后重试"),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, null
    )
    private val wm = context.getSystemService(WindowManager::class.java)
    private val settings = SettingsRepository(context)
    private val density = context.resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val appearance = AppAppearance
    private val layer = TranslationLayer(context)
    private val bubble = Bubble(context)
    private var panel: View? = null
    private var regionSelector: RegionSelectionOverlay? = null
    private var status = "等待画面稳定"
    private var auto = true
    private var original = false
    private var blocks: List<ScreenText> = emptyList()
    private var sourceW = 1
    private var sourceH = 1
    private var sourceRegion: NormalizedCaptureRegion? = null
    private var attached = false
    private var liveStatus: TextView? = null
    private var transcript: Transcript? = null
    private var displayCaptureAlphas: Pair<Float, Float>? = null
    val renderingSummary: RenderingSummary get() = layer.lastRenderingSummary
    init {
        layer.onRenderingSummaryChanged = { summary ->
            liveStatus?.text = panelStatus(summary)
            refreshBubbleLabel()
            callbacks.onRenderingSummary(summary)
        }
    }
    private val bubbleParams = params(dp(48), dp(48), false).apply {
        flags = flags or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        x = wm.maximumWindowMetrics.bounds.width() - dp(54)
        y = dp(180)
    }

    private fun params(w: Int, h: Int, passThrough: Boolean) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            (if (passThrough) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0),
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.LEFT
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        // Accessibility windows are trusted under FLAG_NOT_TOUCHABLE. Keep masks fully
        // opaque instead of blending the source text through an application overlay.
        alpha = 1f
    }

    fun attach() {
        if (attached) return
        wm.addView(layer, params(-1, -1, true))
        try { wm.addView(bubble, bubbleParams) } catch (e: Exception) {
            wm.removeView(layer)
            throw e
        }
        attached = true
        var startX = 0f
        var startY = 0f
        var originX = 0
        var originY = 0
        var dragging = false
        bubble.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_OUTSIDE -> { callbacks.onOutsideTouch(); false }
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX; startY = event.rawY
                    originX = bubbleParams.x; originY = bubbleParams.y; dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(event.rawX - startX) + abs(event.rawY - startY) > dp(8)) dragging = true
                    if (dragging) {
                        closePanel()
                        val bounds = wm.maximumWindowMetrics.bounds
                        bubbleParams.x = (originX + event.rawX - startX).toInt().coerceIn(0, maxOf(0, bounds.width() - dp(48)))
                        bubbleParams.y = (originY + event.rawY - startY).toInt().coerceIn(dp(32), maxOf(dp(32), bounds.height() - dp(100)))
                        wm.updateViewLayout(bubble, bubbleParams)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) view.performClick() else {
                        val width = wm.maximumWindowMetrics.bounds.width()
                        bubbleParams.x = if (bubbleParams.x < width / 2) dp(4) else width - dp(52)
                        wm.updateViewLayout(bubble, bubbleParams)
                    }
                    true
                }
                else -> true
            }
        }
        bubble.setOnClickListener { if (panel == null) showMenu() else closePanel() }
        bubble.contentDescription = "随屏翻悬浮球，点击展开，拖动移动"
    }

    fun setStatus(value: String, autoEnabled: Boolean) {
        status = value; auto = autoEnabled
        liveStatus?.text = panelStatus(renderingSummary)
        bubble.active = autoEnabled
        refreshBubbleLabel()
    }

    private fun refreshBubbleLabel() {
        bubble.label = when {
            status.startsWith("正在") -> "…"
            status.contains("失败") || status.contains("未识别") || status.contains("无法") -> "!"
            original -> "原"
            renderingSummary.unshown > 0 -> "!"
            !auto -> "Ⅱ"
            else -> "译"
        }
        bubble.invalidate()
    }

    private fun panelStatus(summary: RenderingSummary) =
        "$status${summary.statusSuffix}\n截屏模式 · ${CaptureAppPicker.modeLabel(context, settings.captureAppPackage)}" +
            "\n翻译范围 · ${captureRegionLabel(settings.captureRegion)}"

    fun show(items: List<ScreenText>, width: Int, height: Int, region: NormalizedCaptureRegion? = null) {
        blocks = items; sourceW = width; sourceH = height; sourceRegion = region
        if (!original) renderTranslation()
        updateTranscript()
    }

    internal fun updateBlackPanelPositions(items: List<ScreenText>, width: Int, height: Int, region: NormalizedCaptureRegion) {
        if (!settings.blackPanelEmbedding || region != sourceRegion || width != sourceW || height != sourceH) return
        val relocated = relocateBlackPanelBlocks(blocks, items) ?: return
        show(relocated, width, height, region)
    }

    private fun renderTranslation() = layer.show(blocks, sourceW, sourceH, settings.blackPanelEmbedding, sourceRegion)

    internal fun setCaptureOcclusion(rectangles: List<Rect>) = layer.setCaptureOcclusion(rectangles)

    internal fun setDisplayCaptureHidden(hidden: Boolean) {
        if (hidden) {
            if (displayCaptureAlphas != null) return
            displayCaptureAlphas = layer.alpha to bubble.alpha
            layer.alpha = 0f
            bubble.alpha = 0f
        } else {
            val alphas = displayCaptureAlphas ?: return
            displayCaptureAlphas = null
            layer.alpha = alphas.first
            bubble.alpha = alphas.second
        }
    }

    fun clear() { blocks = emptyList(); layer.clear(); updateTranscript() }

    fun showTranslation() {
        if (!original) return
        original = false
        renderTranslation()
        refreshBubbleLabel()
    }

    private fun showMenu() {
        transcript = null
        val content = container()
        addHeader(content, "随屏翻", if (auto) "自动翻译" else "手动模式")
        addLiveStatus(content)
        addButton(content, "翻译一次", primary = true) { showTranslation(); closePanel(); callbacks.translateOnce() }
        addButton(content, "应用模式 · 选择应用") { showCaptureAppPicker() }
        if (settings.captureAppPackage != null) addButton(content, "切换全屏模式") { selectCaptureApp(null) }
        addButton(content, "框选翻译区域") { showRegionSelector() }
        if (settings.captureRegion != "full") addButton(content, "恢复整幅画面") {
            callbacks.onRegionSelected(null)
            closePanel()
        }
        addButton(content, if (auto) "暂停自动翻译" else "开启自动翻译") { closePanel(); callbacks.toggleAuto() }
        addButton(content, if (original) "显示译文" else "查看原文") {
            original = !original
            if (original) layer.clear() else renderTranslation()
            refreshBubbleLabel()
            closePanel()
        }
        val blackPanel = settings.blackPanelEmbedding
        addButton(content, if (blackPanel) "切换为原位嵌入" else "切换为黑框嵌入") {
            settings.blackPanelEmbedding = !blackPanel
            closePanel()
            if (!original) renderTranslation()
        }
        addButton(content, "查看完整译文") { showTranscript() }
        divider(content)
        addButton(content, "语音翻译", quiet = true) {
            closePanel()
            runCatching { service.startActivity(VoiceSetupActivity.launchIntent(service, startImmediately = true)) }.onFailure {
                Toast.makeText(service, "未能打开语音翻译，请从随屏翻首页进入。", Toast.LENGTH_LONG).show()
            }
        }
        addButton(content, "设置 / 更换模型", quiet = true) { closePanel(); callbacks.openSettings() }
        addButton(content, "结束屏幕翻译", quiet = true, destructive = true) { closePanel(); callbacks.stop() }
        addButton(content, "收起", quiet = true) { closePanel() }
        showPanel(content)
    }

    private fun showCaptureAppPicker() {
        val content = container()
        addHeader(content, "选择翻译应用", "应用模式")
        val selected = settings.captureAppPackage
        val apps = CaptureAppPicker.apps(context)
        if (apps.isEmpty()) content.addView(label("没有可选的可启动应用", 13f))
        for (app in apps) {
            addButton(content, app.label, primary = app.packageName == selected) { selectCaptureApp(app.packageName) }
        }
        addButton(content, "返回", quiet = true) { showMenu() }
        showPanel(content)
    }

    private fun selectCaptureApp(packageName: String?) {
        if (settings.captureAppPackage != packageName) callbacks.onCaptureAppSelected(packageName)
        closePanel()
    }

    private fun showTranscript() {
        val content = container()
        val count = addHeader(content, "完整译文", "")
        addLiveStatus(content)
        addButton(content, "返回", quiet = true) { showMenu() }
        addButton(content, "收起", quiet = true) { closePanel() }
        val entries = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        content.addView(entries, LinearLayout.LayoutParams(-1, -2))
        transcript = Transcript(content, count, entries)
        updateTranscript(resize = false)
        showPanel(content)
    }

    private fun addLiveStatus(content: LinearLayout) {
        liveStatus = label(panelStatus(renderingSummary), 13f).apply {
            setTextColor(appearance.secondary)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(appearance.surfaceAlt, appearance.buttonRadius)
        }.also { content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
    }

    private data class Transcript(val content: LinearLayout, val count: TextView, val entries: LinearLayout)

    private fun updateTranscript(resize: Boolean = true) {
        val current = transcript ?: return
        current.count.text = "识别 ${blocks.size} 处"
        current.entries.removeAllViews()
        blocks.forEachIndexed { index, block ->
            val entry = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = rounded(appearance.surfaceAlt, appearance.buttonRadius)
            }
            entry.addView(label(block.translated.ifBlank { "等待译文" }, 16f))
            val displayNote = when (layer.lastRenderingStatuses.getOrNull(index)) {
                RenderingStatus.DISPLAYED_ADAPTED -> "已在画面适配显示，也可在这里放大阅读"
                RenderingStatus.INVALID_GEOMETRY -> "文字坐标无效，请重新识别；完整译文保留在这里"
                RenderingStatus.PANEL_NOT_PLACED -> "原处周围空间不足，可在这里阅读译文"
                else -> null
            }
            displayNote?.let { entry.addView(label(it, 12f).apply { setTextColor(appearance.secondary) }) }
            entry.addView(label(block.text, 12f).apply {
                setTextColor(appearance.secondary)
                setPadding(0, dp(8), 0, 0)
            })
            current.entries.addView(entry, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        if (resize) {
            val scroll = panel ?: return
            val layout = scroll.layoutParams as WindowManager.LayoutParams
            val height = layout.height
            sizePanel(current.content, layout)
            if (layout.height != height) wm.updateViewLayout(scroll, layout)
        }
    }

    private fun container() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(14))
    }

    private fun label(text: String, size: Float) = TextView(context).apply {
        this.text = text; textSize = size; setTextColor(appearance.foreground)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun addHeader(parent: LinearLayout, title: String, badge: String): TextView {
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label(title, 22f).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val count = label(badge, 11f).apply {
            setTextColor(appearance.accent)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(appearance.accentSurface, appearance.buttonRadius)
        }
        header.addView(count)
        parent.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
        return count
    }

    private fun divider(parent: LinearLayout) {
        parent.addView(View(context).apply { setBackgroundColor(appearance.border) },
            LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { topMargin = dp(14); bottomMargin = dp(5) })
    }

    private fun rounded(color: Int, radius: Int): Drawable =
        StyleSurfaces.surface(context, color, radius)

    private fun addButton(parent: LinearLayout, text: String, primary: Boolean = false,
                          quiet: Boolean = false, destructive: Boolean = false, action: () -> Unit) {
        parent.addView(Button(context).apply {
            this.text = text; isAllCaps = false; textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(when { destructive -> appearance.danger; primary -> appearance.onAccent; else -> appearance.foreground })
            val fill = when {
                primary -> appearance.accent
                quiet -> appearance.surface
                else -> appearance.surfaceAlt
            }
            background = StyleSurfaces.control(context, fill, if (primary) null else appearance.border)
            minHeight = dp(if (primary) 54 else 48)
            minimumWidth = 0
            setPadding(dp(12), dp(10), dp(12), dp(10))
            stateListAnimator = null
            elevation = 0f
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (quiet) 2 else 7) })
    }

    private fun showPanel(view: View) {
        // Replacing a panel must not momentarily resume the capture pipeline.
        panel?.let { runCatching { wm.removeView(it) } }
        callbacks.onPanelChanged(true)
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            background = rounded(appearance.surface, appearance.radius)
            clipToOutline = true
            addView(view, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        panel = scroll
        wm.addView(scroll, params(0, 0, false).also { sizePanel(view, it) })
    }

    private fun sizePanel(view: View, layout: WindowManager.LayoutParams) {
        val metrics = wm.maximumWindowMetrics
        val bounds = metrics.bounds
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val width = minOf(dp(320), bounds.width() - bars.left - bars.right - dp(24)).coerceAtLeast(1)
        val maxHeight = (bounds.height() - bars.top - bars.bottom - dp(24)).coerceAtLeast(1)
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        layout.width = width
        layout.height = minOf(view.measuredHeight, maxHeight)
        layout.x = bars.left + (bounds.width() - bars.left - bars.right - width) / 2
        layout.y = bubbleParams.y.coerceIn(bars.top + dp(12), maxOf(bars.top + dp(12), bounds.height() - bars.bottom - dp(12) - layout.height))
    }

    private fun closePanel(notify: Boolean = true) {
        val existing = panel ?: return
        panel = null
        liveStatus = null
        transcript = null
        runCatching { wm.removeView(existing) }
        if (notify) callbacks.onPanelChanged(false)
    }

    private fun showRegionSelector() {
        if (regionSelector != null) return
        // Keep translation paused while the menu is replaced with the selection window.
        closePanel(notify = false)
        val selector = RegionSelectionOverlay(context, wm, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY)
        regionSelector = selector
        layer.visibility = View.INVISIBLE
        bubble.visibility = View.INVISIBLE
        try {
            selector.show(NormalizedCaptureRegion.decode(settings.captureRegion), onConfirmed = { selected ->
                try { callbacks.onRegionSelected(selected) } finally { closeRegionSelector() }
            }, onCancelled = ::closeRegionSelector)
        } catch (error: Exception) {
            closeRegionSelector()
            Log.w("OverlayController", "Could not open translation region selector", error)
            Toast.makeText(service, "无法打开翻译选框，请重试。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun closeRegionSelector() {
        val selector = regionSelector ?: return
        regionSelector = null
        selector.dismiss()
        layer.visibility = View.VISIBLE
        bubble.visibility = View.VISIBLE
        callbacks.onPanelChanged(false)
    }

    fun onConfigurationChanged() {
        closeRegionSelector()
        closePanel()
        clear()
        val bounds = wm.maximumWindowMetrics.bounds
        bubbleParams.x = bounds.width() - dp(52)
        bubbleParams.y = bubbleParams.y.coerceIn(dp(32), maxOf(dp(32), bounds.height() - dp(100)))
        if (attached) wm.updateViewLayout(bubble, bubbleParams)
    }

    fun detach() {
        closeRegionSelector()
        closePanel()
        setDisplayCaptureHidden(false)
        if (attached) {
            runCatching { wm.removeView(bubble) }; runCatching { wm.removeView(layer) }
            attached = false
        }
    }

    private class Bubble(context: Context) : View(context) {
        var active = true
        var label = "译"
        private val appearance = AppAppearance
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
        override fun onDraw(canvas: Canvas) {
            paint.style = Paint.Style.FILL
            paint.color = appearance.surface
            canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
            paint.color = if (active) appearance.accent else appearance.surfaceAlt
            canvas.drawCircle(width / 2f, height / 2f, width * .425f, paint)
            paint.color = if (active) appearance.onAccent else appearance.foreground
            paint.textSize = width * .38f; paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.DEFAULT
            val baseline = height / 2f - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
            canvas.drawText(label, width / 2f, baseline, paint)
        }
    }
}

/** Reuses translations only when a new OCR frame has the same original blocks in the same order. */
internal fun relocateBlackPanelBlocks(previous: List<ScreenText>, observed: List<ScreenText>): List<ScreenText>? {
    if (previous.size != observed.size || previous.indices.any { previous[it].text != observed[it].text }) return null
    var moved = false
    val relocated = previous.mapIndexed { index, old ->
        val latest = observed[index]
        val x = abs(latest.bounds.exactCenterX() - old.bounds.exactCenterX())
        val y = abs(latest.bounds.exactCenterY() - old.bounds.exactCenterY())
        // Keep the previous center through small OCR fluctuations across otherwise stable frames.
        if (maxOf(x, y) <= 4f) old else {
            moved = true
            latest.copy(translated = old.translated, targetLanguageTag = old.targetLanguageTag)
        }
    }
    return relocated.takeIf { moved }
}
