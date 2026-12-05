package com.screentranslator.app.overlay

import android.hardware.display.DisplayManager
import android.os.Looper
import android.view.Display
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import com.screentranslator.app.core.NormalizedCaptureRegion
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class RegionSelectionOverlayTest {
    private val app = RuntimeEnvironment.getApplication()
    private val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    private val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private val context = app.createDisplayContext(display).createWindowContext(type, null)
    private val windows = context.getSystemService(WindowManager::class.java)
    private val selector = RegionSelectionOverlay(context, windows, type)

    @After fun detach() = selector.dismiss()

    @Test fun movingAndResizingChangesOnlyConfirmedBounds() {
        val initial = NormalizedCaptureRegion(.20f, .36f, .60f, .62f)
        val confirmed = mutableListOf<NormalizedCaptureRegion>()
        var cancellations = 0
        val confirm = { region: NormalizedCaptureRegion ->
            assertTrue(overlayViews().isEmpty())
            confirmed.add(region)
            Unit
        }
        val cancel = {
            assertTrue(overlayViews().isEmpty())
            cancellations++
            Unit
        }
        selector.show(initial, confirm, cancel)
        advanceFrames()
        val view = overlayViews().single()

        drag(view, .40f, .49f, .50f, .61f)
        drag(view, .70f, .74f, .82f, .84f)
        button(view, "使用此范围").apply {
            assertTrue(isEnabled)
            performClick()
        }

        val result = confirmed.single()
        assertEquals(.30f, result.left, .005f)
        assertEquals(.48f, result.top, .005f)
        assertEquals(.82f, result.right, .005f)
        assertEquals(.84f, result.bottom, .005f)

        selector.show(result, confirm, cancel)
        advanceFrames()
        val reopened = overlayViews().single()
        drag(reopened, .56f, .66f, .46f, .54f)
        button(reopened, "取消").performClick()
        assertEquals(1, cancellations)
        assertEquals(listOf(result), confirmed)
    }

    private fun drag(view: View, fromX: Float, fromY: Float, toX: Float, toY: Float) {
        val displayBounds = windows.maximumWindowMetrics.bounds
        val location = IntArray(2).also(view::getLocationOnScreen)
        val xOffset = displayBounds.left - location[0]
        val yOffset = displayBounds.top - location[1]
        val down = android.os.SystemClock.uptimeMillis()
        fun dispatch(action: Int, time: Long, x: Float, y: Float) {
            val event = MotionEvent.obtain(down, down + time, action,
                xOffset + x * displayBounds.width(), yOffset + y * displayBounds.height(), 0)
            try { assertTrue(view.dispatchTouchEvent(event)) } finally { event.recycle() }
        }
        dispatch(MotionEvent.ACTION_DOWN, 0, fromX, fromY)
        dispatch(MotionEvent.ACTION_MOVE, 16, toX, toY)
        dispatch(MotionEvent.ACTION_UP, 32, toX, toY)
    }

    private fun button(root: View, label: String): Button {
        fun descendants(view: View): Sequence<View> = sequence {
            yield(view)
            if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(descendants(view.getChildAt(index)))
        }
        return descendants(root).filterIsInstance<Button>().single { it.text.toString() == label }
    }

    private fun overlayViews(): List<View> = Shadow.extract<ShadowWindowManagerImpl>(windows).views.filter {
        (it.layoutParams as? WindowManager.LayoutParams)?.type == type
    }

    private fun advanceFrames() = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
}
