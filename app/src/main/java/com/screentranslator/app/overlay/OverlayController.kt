package com.screentranslator.app.overlay

import android.content.Context
import android.accessibilityservice.AccessibilityService
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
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
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.RenderingSummary
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.data.SettingsRepository
import com.screentranslator.app.ui.AppAppearance
import com.screentranslator.app.ui.StyleSurfaces
import kotlin.math.abs

class OverlayController(serviceContext: Context, private val callbacks: Callbacks) {
    interface Callbacks {
        fun translateOnce()
        fun toggleAuto()
        fun openSettings()
        fun stop()
        fun onPanelChanged(open: Boolean)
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
    private var appearance = AppAppearance.load(context)
    private val layer = TranslationLayer(context)
    private val bubble = Bubble(context)
    private var panel: View? = null
    private var status = "等待画面稳定"
    private var auto = true
    private var original = false
    private var blocks: List<ScreenText> = emptyList()
    private var sourceW = 1
    private var sourceH = 1
    private var attached = false
    private var liveStatus: TextView? = null
    val renderingSummary: RenderingSummary get() = layer.lastRenderingSummary
    init {
        layer.onRenderingSummaryChanged = { summary ->
            liveStatus?.text = status + summary.statusSuffix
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
        refreshAppearance()
        status = value; auto = autoEnabled
        liveStatus?.text = value + renderingSummary.statusSuffix
        bubble.active = autoEnabled
        refreshBubbleLabel()
    }

    private fun refreshAppearance() {
        val updated = AppAppearance.load(context)
        if (appearance.id != updated.id) {
            appearance = updated
            bubble.refreshAppearance()
        }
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

    fun show(items: List<ScreenText>, width: Int, height: Int) {
        blocks = items; sourceW = width; sourceH = height
        if (!original) layer.show(items, width, height, settings.blackPanelEmbedding)
    }

    fun clear() { blocks = emptyList(); layer.clear() }
    fun hideTranslation() { layer.clear() }

    fun showTranslation() {
        if (!original) return
        original = false
        layer.show(blocks, sourceW, sourceH, settings.blackPanelEmbedding)
        refreshBubbleLabel()
    }

    private fun showMenu() {
        refreshAppearance()
        val content = container()
        addHeader(content, "随屏翻", if (auto) "自动翻译" else "手动模式")
        liveStatus = label(status + renderingSummary.statusSuffix, 13f).apply {
            setTextColor(appearance.secondary)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = rounded(appearance.surfaceAlt, appearance.buttonRadius)
        }.also { content.addView(it, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) }) }
        addButton(content, "翻译一次", primary = true) { showTranslation(); closePanel(); callbacks.translateOnce() }
        addButton(content, if (auto) "暂停自动翻译" else "开启自动翻译", highlight = appearance.isNeo) { closePanel(); callbacks.toggleAuto() }
        addButton(content, if (original) "显示译文" else "查看原文") {
            original = !original
            if (original) layer.clear() else layer.show(blocks, sourceW, sourceH, settings.blackPanelEmbedding)
            refreshBubbleLabel()
            closePanel()
        }
        val blackPanel = settings.blackPanelEmbedding
        addButton(content, if (blackPanel) "切换为原位嵌入" else "切换为黑框嵌入") {
            settings.blackPanelEmbedding = !blackPanel
            closePanel()
            if (!original) layer.show(blocks, sourceW, sourceH, !blackPanel)
        }
        addButton(content, "查看完整译文") { showTranscript() }
        divider(content)
        addButton(content, "设置 / 更换模型", quiet = true) { closePanel(); callbacks.openSettings() }
        addButton(content, "结束屏幕翻译", quiet = true, destructive = true) { closePanel(); callbacks.stop() }
        addButton(content, "收起", quiet = true) { closePanel() }
        showPanel(content)
    }

    private fun showTranscript() {
        refreshAppearance()
        liveStatus = null
        val content = container()
        addHeader(content, "完整译文", "${blocks.size} 个区域")
        addButton(content, "返回", quiet = true) { showMenu() }
        addButton(content, "收起", quiet = true) { closePanel() }
        if (blocks.isEmpty()) content.addView(label("当前没有译文。请返回目标应用后点“翻译一次”。", 15f))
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
                else -> null
            }
            displayNote?.let { entry.addView(label(it, 12f).apply { setTextColor(appearance.secondary) }) }
            entry.addView(label(block.text, 12f).apply {
                setTextColor(appearance.secondary)
                setPadding(0, dp(8), 0, 0)
            })
            content.addView(entry, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        showPanel(content)
    }

    private fun container() = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(20), dp(20), dp(20), dp(14))
    }

    private fun label(text: String, size: Float) = TextView(context).apply {
        this.text = text; textSize = size; setTextColor(appearance.foreground)
        typeface = Typeface.create(appearance.bodyFont, Typeface.NORMAL)
        setLineSpacing(dp(2).toFloat(), 1f)
    }

    private fun addHeader(parent: LinearLayout, title: String, badge: String) {
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(label(title, if (appearance.isNeo) 26f else 22f).apply {
            typeface = Typeface.create(if (appearance.id == "paper") "serif" else appearance.titleFont,
                if (appearance.isNeo) Typeface.BOLD else Typeface.NORMAL)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(label(badge, 11f).apply {
            setTextColor(appearance.accentText)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(if (appearance.isNeo) appearance.brandPink else appearance.surfaceAlt,
                if (appearance.isNeo) 0 else if (appearance.isVapor) 4 else 24)
        })
        parent.addView(header, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(16) })
    }

    private fun divider(parent: LinearLayout) {
        parent.addView(View(context).apply { setBackgroundColor(appearance.border) },
            LinearLayout.LayoutParams(-1, dp(if (appearance.isNeo) 3 else 1).coerceAtLeast(1)).apply { topMargin = dp(14); bottomMargin = dp(5) })
    }

    private fun rounded(color: Int, radius: Int, border: Boolean = false, shadow: Boolean = false): Drawable =
        StyleSurfaces.surface(context, appearance, fill = color, radius = radius,
            border = if (border) { if (appearance.isVapor) appearance.brandPink else appearance.border } else null, shadow = shadow)

    private fun addButton(parent: LinearLayout, text: String, primary: Boolean = false,
                          quiet: Boolean = false, destructive: Boolean = false, highlight: Boolean = false, action: () -> Unit) {
        parent.addView(Button(context).apply {
            this.text = text; isAllCaps = false; textSize = 14f
            typeface = Typeface.create(if (appearance.isNeo || appearance.isVapor) appearance.bodyFont else "sans-serif-medium",
                if (appearance.isNeo) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(when { destructive -> appearance.danger; primary -> appearance.onAccent; else -> appearance.foreground })
            val fill = when { primary -> if (appearance.isNeo) appearance.brandPink else appearance.accent; highlight -> appearance.accent; quiet -> appearance.surface; else -> appearance.surfaceAlt }
            val face = rounded(fill, appearance.buttonRadius, shadow = appearance.isNeo || !quiet)
            background = if (appearance.isNeo) face else RippleDrawable(ColorStateList.valueOf(appearance.border), face, null)
            minHeight = dp(if (primary) 54 else 48)
            minimumWidth = 0
            setPadding(dp(12), dp(10), dp(12), dp(10))
            stateListAnimator = null
            elevation = 0f
            setOnClickListener { action() }
            StyleSurfaces.bindPress(this, appearance)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (appearance.isNeo) 10 else if (quiet) 2 else 7) })
    }

    private fun showPanel(view: View) {
        // Replacing a panel must not momentarily resume the capture pipeline.
        panel?.let { runCatching { wm.removeView(it) } }
        callbacks.onPanelChanged(true)
        val metrics = wm.maximumWindowMetrics
        val bounds = metrics.bounds
        val bars = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val width = minOf(dp(320), bounds.width() - bars.left - bars.right - dp(24)).coerceAtLeast(1)
        val maxHeight = (bounds.height() - bars.top - bars.bottom - dp(24)).coerceAtLeast(1)
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val height = minOf(view.measuredHeight, maxHeight)
        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            background = rounded(appearance.surface, appearance.radius, border = true, shadow = true)
            clipToOutline = !appearance.isNeo && !appearance.isVapor
            elevation = if (appearance.isNeo || appearance.isVapor || appearance.isGhibli || appearance.isCorporate) 0f else dp(12).toFloat()
            addView(view, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        panel = scroll
        wm.addView(scroll, params(width, height, false).apply {
            x = bars.left + (bounds.width() - bars.left - bars.right - width) / 2
            y = bubbleParams.y.coerceIn(bars.top + dp(12), maxOf(bars.top + dp(12), bounds.height() - bars.bottom - dp(12) - height))
        })
    }

    private fun closePanel() {
        val existing = panel ?: return
        panel = null
        liveStatus = null
        runCatching { wm.removeView(existing) }
        callbacks.onPanelChanged(false)
    }

    fun onConfigurationChanged() {
        closePanel()
        clear()
        val bounds = wm.maximumWindowMetrics.bounds
        bubbleParams.x = bounds.width() - dp(52)
        bubbleParams.y = bubbleParams.y.coerceIn(dp(32), maxOf(dp(32), bounds.height() - dp(100)))
        if (attached) wm.updateViewLayout(bubble, bubbleParams)
    }

    fun detach() {
        closePanel()
        if (attached) {
            runCatching { wm.removeView(bubble) }; runCatching { wm.removeView(layer) }
            attached = false
        }
    }

    private class Bubble(context: Context) : View(context) {
        var active = true
        var label = "译"
        private var appearance = AppAppearance.load(context)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun refreshAppearance() { appearance = AppAppearance.load(context); invalidate() }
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
                    paint.color = if (active) appearance.accent else appearance.surfaceAlt
                    canvas.drawCircle(width / 2f, height / 2f, width * .375f, paint)
                }
                appearance.isVapor -> {
                    // Static neon rings: no recurring animation or capture-invalidating pulse.
                    paint.color = appearance.brandCyan
                    canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .44f, paint)
                    paint.color = appearance.brandPink
                    canvas.drawCircle(width / 2f, height / 2f, width * .415f, paint)
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .385f, paint)
                    paint.color = if (active) appearance.accent else appearance.surfaceAlt
                    canvas.drawCircle(width / 2f, height / 2f, width * .35f, paint)
                }
                appearance.isGhibli -> {
                    paint.color = appearance.border
                    canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .445f, paint)
                    paint.color = if (active) appearance.accent else appearance.surfaceAlt
                    canvas.drawCircle(width / 2f, height / 2f, width * .41f, paint)
                }
                else -> {
                    paint.color = appearance.surface
                    canvas.drawCircle(width / 2f, height / 2f, width * .47f, paint)
                    paint.color = if (active) appearance.accent else appearance.surfaceAlt
                    canvas.drawCircle(width / 2f, height / 2f, width * .425f, paint)
                }
            }
            paint.color = if (active) appearance.onAccent else appearance.foreground
            paint.textSize = width * .38f; paint.textAlign = Paint.Align.CENTER
            paint.typeface = Typeface.create(appearance.bodyFont, if (appearance.isNeo) Typeface.BOLD else Typeface.NORMAL)
            val baseline = height / 2f - (paint.fontMetrics.ascent + paint.fontMetrics.descent) / 2f
            canvas.drawText(label, width / 2f, baseline, paint)
        }
    }
}
