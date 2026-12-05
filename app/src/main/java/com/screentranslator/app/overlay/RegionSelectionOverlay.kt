package com.screentranslator.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.ui.AppAppearance
import com.screentranslator.app.ui.StyleSurfaces
import kotlin.math.abs
import kotlin.math.roundToInt

internal class RegionSelectionOverlay(
    private val context: Context,
    private val windowManager: WindowManager,
    private val windowType: Int,
) {
    private var view: SelectionView? = null

    fun show(
        initial: NormalizedCaptureRegion?,
        onConfirmed: (NormalizedCaptureRegion) -> Unit,
        onCancelled: () -> Unit,
    ) {
        dismiss()
        val selector = SelectionView(context, windowManager, initial) { finished, region ->
            if (view === finished) {
                dismiss()
                if (region == null) onCancelled() else onConfirmed(region)
            }
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            windowType,
            // Preserve the target app's window focus while the touchable selector is open.
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            setFitInsetsTypes(0)
            title = "随屏翻 · 选择翻译范围"
        }
        windowManager.addView(selector, params)
        view = selector
    }

    fun dismiss() {
        val attached = view ?: return
        view = null
        runCatching { windowManager.removeViewImmediate(attached) }
    }

    private class SelectionView(
        context: Context,
        private val windowManager: WindowManager,
        private val initial: NormalizedCaptureRegion?,
        onFinish: (SelectionView, NormalizedCaptureRegion?) -> Unit,
    ) : FrameLayout(context) {
        private enum class Edge { START, END }

        private data class Drag(
            val pointerId: Int,
            val x: Float,
            val y: Float,
            val origin: RectF,
            val horizontalEdge: Edge?,
            val verticalEdge: Edge?,
        )

        private val theme = AppAppearance
        private val density = resources.displayMetrics.density
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val selection = RectF()
        private val viewport = RectF()
        private val updatedViewport = RectF()
        private val display = Rect()
        private val screenLocation = IntArray(2)
        private var systemInsets = Insets.NONE
        private var drag: Drag? = null
        private val controls = LinearLayout(context)
        private val confirm = action("使用此范围", primary = true) {
            normalizedSelection()?.let { onFinish(this, it) }
        }

        init {
            setWillNotDraw(false)
            controls.apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = StyleSurfaces.surface(context)
                val padding = px(12)
                setPadding(padding, padding, padding, padding)
                setOnTouchListener { _, _ -> true }
                addView(TextView(context).apply {
                    text = "拖动框内移动，拖动边或角调整大小"
                    textSize = 14f
                    gravity = Gravity.CENTER
                    setTextColor(theme.foreground)
                }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8) })
                addView(LinearLayout(context).apply {
                    addView(action("取消") { onFinish(this@SelectionView, null) },
                        LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = px(8) })
                    addView(confirm, LinearLayout.LayoutParams(0, -2, 1f))
                }, LinearLayout.LayoutParams(-1, -2))
            }
            confirm.isEnabled = false
            addView(controls, LayoutParams(-2, -2))
        }

        private fun dp(value: Int) = value * density
        private fun px(value: Int) = dp(value).roundToInt()

        private fun action(label: String, primary: Boolean = false, click: () -> Unit) = Button(context).apply {
            text = label
            textSize = 14f
            isAllCaps = false
            setTextColor(if (primary) theme.onAccent else theme.foreground)
            val backgroundFill = if (primary) theme.accent else theme.surfaceAlt
            background = StyleSurfaces.control(context, backgroundFill)
            minHeight = px(48)
            minimumWidth = 0
            setPadding(px(8), px(6), px(8), px(6))
            elevation = 0f
            stateListAnimator = null
            setOnClickListener { click() }
        }

        override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
            val visibleBars = insets.getInsets(WindowInsets.Type.systemBars())
            val cutout = insets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
            val next = Insets.max(visibleBars, cutout)
            if (systemInsets != next) {
                systemInsets = next
                requestLayout()
            }
            return insets
        }

        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            val available = measuredWidth - systemInsets.left - systemInsets.right - px(24)
            controls.measure(MeasureSpec.makeMeasureSpec(available.coerceIn(1, px(360)), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            display.set(windowManager.maximumWindowMetrics.bounds)
            getLocationOnScreen(screenLocation)
            val (screenX, screenY) = screenLocation
            updatedViewport.set(
                maxOf(0, display.left + systemInsets.left - screenX).toFloat(),
                maxOf(0, display.top + systemInsets.top - screenY).toFloat(),
                minOf(width, display.right - systemInsets.right - screenX).toFloat(),
                minOf(height, display.bottom - systemInsets.bottom - screenY).toFloat(),
            )
            if (viewport != updatedViewport) {
                drag = null
                viewport.set(updatedViewport)
            }
            confirm.isEnabled = !viewport.isEmpty && !display.isEmpty
            if (!confirm.isEnabled) return
            if (selection.isEmpty) setInitialSelection()
            fitSelection()
            positionControls()
        }

        private fun setInitialSelection() {
            if (initial == null) {
                selection.set(viewport)
                selection.inset(viewport.width() * .12f, viewport.height() / 3f)
                return
            }
            val offsetX = (display.left - screenLocation[0]).toFloat()
            val offsetY = (display.top - screenLocation[1]).toFloat()
            selection.set(
                offsetX + initial.left * display.width(), offsetY + initial.top * display.height(),
                offsetX + initial.right * display.width(), offsetY + initial.bottom * display.height(),
            )
        }

        private fun minWidth() = minOf(dp(32), viewport.width())
        private fun minHeight() = minOf(dp(24), viewport.height())

        private fun fitSelection() {
            val width = selection.width().coerceIn(minWidth(), viewport.width())
            val height = selection.height().coerceIn(minHeight(), viewport.height())
            val x = (selection.centerX() - width / 2).coerceIn(viewport.left, viewport.right - width)
            val y = (selection.centerY() - height / 2).coerceIn(viewport.top, viewport.bottom - height)
            selection.set(x, y, x + width, y + height)
        }

        private fun positionControls() {
            if (viewport.isEmpty) return
            val top = viewport.top + dp(12)
            val bottom = maxOf(top, viewport.bottom - controls.height - dp(12))
            val moreSpaceAbove = selection.top - viewport.top >= viewport.bottom - selection.bottom
            controls.translationX = viewport.centerX() - controls.width / 2f - controls.left
            controls.translationY = (if (moreSpaceAbove) top else bottom) - controls.top
        }

        private fun normalizedSelection(): NormalizedCaptureRegion? {
            if (display.isEmpty || selection.isEmpty) return null
            val offsetX = (screenLocation[0] - display.left).toFloat()
            val offsetY = (screenLocation[1] - display.top).toFloat()
            return NormalizedCaptureRegion(
                ((selection.left + offsetX) / display.width()).coerceIn(0f, 1f),
                ((selection.top + offsetY) / display.height()).coerceIn(0f, 1f),
                ((selection.right + offsetX) / display.width()).coerceIn(0f, 1f),
                ((selection.bottom + offsetY) / display.height()).coerceIn(0f, 1f),
            )
        }

        override fun onDraw(canvas: Canvas) {
            if (selection.isEmpty) return
            val checkpoint = canvas.save()
            canvas.clipOutRect(selection)
            canvas.drawColor(0x95090f1c.toInt())
            canvas.restoreToCount(checkpoint)

            paint.style = Paint.Style.STROKE
            paint.color = 0xdc101827.toInt()
            paint.strokeWidth = dp(4)
            canvas.drawRect(selection, paint)
            paint.color = Color.WHITE
            paint.strokeWidth = dp(1)
            canvas.drawRect(selection, paint)

            val rect = selection
            drawHandle(canvas, rect.left, rect.top, dp(10), dp(10))
            drawHandle(canvas, rect.right, rect.top, dp(10), dp(10))
            drawHandle(canvas, rect.left, rect.bottom, dp(10), dp(10))
            drawHandle(canvas, rect.right, rect.bottom, dp(10), dp(10))
            drawHandle(canvas, rect.centerX(), rect.top, dp(16), dp(5))
            drawHandle(canvas, rect.centerX(), rect.bottom, dp(16), dp(5))
            drawHandle(canvas, rect.left, rect.centerY(), dp(5), dp(16))
            drawHandle(canvas, rect.right, rect.centerY(), dp(5), dp(16))
        }

        private fun drawHandle(canvas: Canvas, x: Float, y: Float, width: Float, height: Float) {
            val left = x - width / 2f
            val top = y - height / 2f
            val radius = minOf(width, height) / 2f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dp(2)
            paint.color = 0xdc101827.toInt()
            canvas.drawRoundRect(left, top, left + width, top + height, radius, radius, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            canvas.drawRoundRect(left, top, left + width, top + height, radius, radius, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> drag = startDrag(event)
                MotionEvent.ACTION_MOVE -> drag?.let { current ->
                    val index = event.findPointerIndex(current.pointerId)
                    if (index >= 0) updateSelection(current, event.getX(index), event.getY(index))
                }
                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> drag?.let { current ->
                    val index = event.actionIndex
                    if (event.getPointerId(index) == current.pointerId) {
                        updateSelection(current, event.getX(index), event.getY(index))
                        drag = null
                        positionControls()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    drag = null
                    positionControls()
                }
            }
            return true
        }

        private fun startDrag(event: MotionEvent): Drag? {
            if (viewport.isEmpty || selection.isEmpty) return null
            val rect = selection
            val x = event.x
            val y = event.y
            val xSlop = minOf(dp(22), rect.width() / 3f)
            val ySlop = minOf(dp(22), rect.height() / 3f)
            if (x < rect.left - xSlop || x > rect.right + xSlop || y < rect.top - ySlop || y > rect.bottom + ySlop) return null
            return Drag(event.getPointerId(0), x, y, RectF(rect),
                touchedEdge(x, rect.left, rect.right, xSlop), touchedEdge(y, rect.top, rect.bottom, ySlop))
        }

        private fun touchedEdge(point: Float, start: Float, end: Float, slop: Float): Edge? = when {
            abs(point - start) <= slop -> Edge.START
            abs(point - end) <= slop -> Edge.END
            else -> null
        }

        private fun updateSelection(current: Drag, x: Float, y: Float) {
            if (viewport.isEmpty) return
            val dx = x - current.x
            val dy = y - current.y
            val origin = current.origin
            selection.set(origin)
            if (current.horizontalEdge == null && current.verticalEdge == null) {
                selection.offset(dx, dy)
                fitSelection()
            } else {
                when (current.horizontalEdge) {
                    Edge.START -> selection.left = (origin.left + dx).coerceIn(viewport.left, maxOf(viewport.left, origin.right - minWidth()))
                    Edge.END -> selection.right = (origin.right + dx).coerceIn(minOf(viewport.right, origin.left + minWidth()), viewport.right)
                    null -> Unit
                }
                when (current.verticalEdge) {
                    Edge.START -> selection.top = (origin.top + dy).coerceIn(viewport.top, maxOf(viewport.top, origin.bottom - minHeight()))
                    Edge.END -> selection.bottom = (origin.bottom + dy).coerceIn(minOf(viewport.bottom, origin.top + minHeight()), viewport.bottom)
                    null -> Unit
                }
            }
            invalidate()
        }
    }
}
