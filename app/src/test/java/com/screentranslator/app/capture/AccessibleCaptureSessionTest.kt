package com.screentranslator.app.capture

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Region
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.screentranslator.app.ScreenAccessService
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.LooperMode
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class AccessibleCaptureSessionTest {
    private lateinit var source: FakeSource
    private lateinit var session: AccessibleCaptureSession
    private val frames = mutableListOf<Bitmap>()
    private val errors = mutableListOf<String>()
    private val occlusionUpdates = mutableListOf<List<Rect>>()
    private val frameOcclusionUpdates = mutableListOf<List<Rect>>()
    private var changes = 0
    private var disconnected = false
    private var invalidateOnScroll = true

    @Before fun setUp() {
        source = FakeSource()
        session = AccessibleCaptureSession(source, { frames += it }, { changes++ }, { errors += it }, { disconnected = true },
            shouldInvalidateOnTargetScroll = { invalidateOnScroll }, onOcclusionChanged = { occlusionUpdates += it },
            onFrameOcclusion = {
                assertEquals(frames.size, frameOcclusionUpdates.size)
                frameOcclusionUpdates += it
            })
        session.start()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @After fun cleanUp() {
        session.close()
        frames.forEach { if (!it.isRecycled) it.recycle() }
    }

    @Test fun pollsDoNotStartAnotherScreenshotUntilCurrentOneReturns() {
        advance(1_500)
        assertEquals(listOf(1), source.requests)
        source.succeed(0)
        assertEquals(1, frames.size)
        advance(500)
        assertEquals(listOf(1, 1), source.requests)
    }

    @Test fun scrollInvalidatesInFlightFrameAndDoesNotReadEventText() {
        val before = changes
        source.listener!!.onWindowEvent(1, AccessibilityEvent.TYPE_VIEW_SCROLLED)
        val old = source.succeed(0)
        assertTrue(old.isRecycled)
        assertEquals(before + 1, changes)
        assertTrue(frames.isEmpty())
        advance(500)
        source.succeed(1)
        assertEquals(1, frames.size)
    }

    @Test fun changingFocusedWindowRejectsPreviousWindowScreenshot() {
        source.items = listOf(window(2))
        val old = source.succeed(0)
        assertTrue(old.isRecycled)
        assertTrue(frames.isEmpty())
        advance(500)
        assertEquals(listOf(1, 2), source.requests)
        source.succeed(1)
        assertEquals(1, frames.size)
    }

    @Test fun scrollCanLeaveTheScreenshotAvailableForRegionSampling() {
        invalidateOnScroll = false
        val before = changes
        source.listener!!.onWindowEvent(1, AccessibilityEvent.TYPE_VIEW_SCROLLED)
        source.succeed(0)
        assertEquals(before, changes)
        assertEquals(1, frames.size)
    }

    @Test fun overlayWindowEventsDoNotInvalidateUnchangedSource() {
        val before = changes
        source.items = source.items + window(9).copy(type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, layer = 99)
        source.listener!!.onWindowEvent(9, AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        source.succeed(0)
        assertEquals(before, changes)
        assertEquals(1, frames.size)
    }

    @Test fun movingPopupMasksLatestPixelsWithoutInvalidatingTheInFlightMainWindow() {
        val first = Rect(16, 42, 61, 87)
        val second = Rect(89, 42, 139, 87)
        val main = window(1)
        val originalChanges = changes
        source.items = listOf(main, popup(2, first))
        source.listener!!.onWindowEvent(2, AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        source.items = listOf(main.copy(focused = false, active = false), popup(2, second, focused = true, parent = 1))
        source.listener!!.onWindowEvent(2, AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
        assertTrue(frameOcclusionUpdates.isEmpty())
        source.succeed(0)

        assertEquals(originalChanges, changes)
        assertEquals(listOf(listOf(first), listOf(second)), occlusionUpdates)
        assertEquals(listOf(listOf(second)), frameOcclusionUpdates)
        assertTrue(errors.isEmpty())
        assertEquals(1, frames.size)
        assertEquals(Color.WHITE, frames.single().getPixel(first.centerX(), first.centerY()))
        assertEquals(Color.rgb(240, 240, 240), frames.single().getPixel(second.centerX(), second.centerY()))

        advance(500)
        assertEquals(listOf(1, 1), source.requests)
        source.items = listOf(main.copy(layer = 3))
        source.listener!!.onWindowEvent(2, AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        source.succeed(1)
        assertEquals(originalChanges, changes)
        assertEquals(emptyList<Rect>(), occlusionUpdates.last())
        assertEquals(emptyList<Rect>(), frameOcclusionUpdates.last())
        assertEquals(Color.WHITE, frames.last().getPixel(second.centerX(), second.centerY()))
    }

    @Test fun settingsAndLockSuppressPendingScreenshots() {
        source.settingsVisible = true
        assertTrue(source.succeed(0).isRecycled)
        advance(500)
        assertEquals(1, source.requests.size)
        source.settingsVisible = false
        source.locked = true
        advance(500)
        assertEquals(1, source.requests.size)
        assertTrue(frames.isEmpty())
    }

    @Test fun closeDetachesListenerAndRecyclesLateResult() {
        session.close()
        assertNull(source.listener)
        assertTrue(source.succeed(0).isRecycled)
        advance(1_000)
        assertEquals(1, source.requests.size)
        assertTrue(frames.isEmpty())
    }

    @Test fun disconnectStopsPollingAndSignalsOwner() {
        source.connected = false
        source.listener!!.onDisconnected()
        assertTrue(disconnected)
        assertNull(source.listener)
        advance(1_000)
        assertEquals(1, source.requests.size)
        assertTrue(source.succeed(0).isRecycled)
    }

    @Test fun secureWindowFailureDoesNotCreateFallbackScreenshot() {
        source.callbacks[0](Result.failure(CaptureFailure("当前页面禁止截图，无法翻译")))
        assertEquals(listOf("当前页面禁止截图，无法翻译"), errors)
        assertTrue(frames.isEmpty())
        assertEquals(1, source.requests.size)
    }

    @Test fun missingWindowAndKeyboardObstructionHaveDifferentStatuses() {
        source.items = emptyList()
        source.listener!!.onWindowEvent(1, AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        assertEquals("系统暂未提供可读取的应用窗口 · 正在重试", errors.last())
        val keyboard = popup(2, Rect(0, 500, 400, 800)).copy(type = AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        source.items = listOf(window(1), keyboard)
        source.listener!!.onWindowEvent(2, AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        assertEquals("页面被键盘或其他窗口遮挡 · 移开后继续", errors.last())
    }

    @Test fun windowImageKeepsScreenOffsetAndDoesNotStretchIntoSystemBars() {
        val bitmap = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        val composed = WindowFrameComposer.compose(bitmap, Rect(50, 100, 250, 400), Rect(0, 0, 400, 800))
        try {
            assertEquals(400, composed.width)
            assertEquals(800, composed.height)
            assertEquals(Color.BLUE, composed.getPixel(50, 100))
            assertEquals(Color.BLUE, composed.getPixel(249, 399))
            assertNotEquals(Color.BLUE, composed.getPixel(49, 100))
            assertNotEquals(Color.BLUE, composed.getPixel(50, 400))
        } finally { composed.recycle(); bitmap.recycle() }
    }

    @Test fun absoluteOcclusionKeepsItsOffsetInTheComposedFrame() {
        val bitmap = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.BLUE)
        val frame = WindowFrameComposer.composeWithOcclusion(bitmap, Rect(150, 300, 350, 600), Rect(100, 200, 500, 1000),
            listOf(Rect(170, 340, 190, 360)))
        val composed = frame.bitmap
        try {
            assertEquals(listOf(Rect(70, 140, 90, 160)), frame.occlusions)
            assertEquals(Color.rgb(240, 240, 240), composed.getPixel(70, 140))
            assertEquals(Color.rgb(240, 240, 240), composed.getPixel(89, 159))
            assertEquals(Color.BLUE, composed.getPixel(69, 140))
            assertEquals(Color.BLUE, composed.getPixel(90, 159))
        } finally { composed.recycle(); bitmap.recycle() }
    }

    @Test fun obscuringKeyboardIsRejectedButAccessibilityOverlayIsIgnored() {
        val app = window(1)
        val overlay = window(2).copy(type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, layer = 50)
        assertEquals(app, selected(listOf(app, overlay), app.bounds).target)
        val keyboard = overlay.copy(type = AccessibilityWindowInfo.TYPE_INPUT_METHOD, bounds = Rect(0, 500, 400, 800))
        assertEquals(CaptureWindowSelection.Unavailable.OBSCURED,
            CaptureWindowSelection.resolve(listOf(app, overlay, keyboard), app.bounds))
    }

    @Test fun aLowCoveragePopupUsesItsRealRegionAndKeepsTheMainWindow() {
        val main = window(1)
        val left = Rect(12, 25, 42, 50)
        val right = Rect(320, 25, 355, 50)
        val visible = Region(left).apply { op(right, Region.Op.UNION) }
        // Its bounding rectangle is a poor model for the two separate visible areas.
        val popup = popup(2, Rect(12, 25, 355, 150)).copy(region = visible)
        val selection = selected(listOf(popup, main), main.bounds)
        assertEquals(main, selection.target)
        assertEquals(listOf(left, right), selection.occlusions)
    }

    @Test fun coverageIsTheUnionOfPopupsRatherThanABoundingBoxOrADoubleCount() {
        val main = window(1)
        val first = popup(2, Rect(0, 0, 200, 100))
        val overlapping = popup(3, Rect(100, 0, 300, 100))
        val adjoining = popup(3, Rect(200, 0, 400, 100))
        val allowed = listOf(first, main, overlapping)
        assertEquals(listOf(Rect(0, 0, 300, 100)), selected(allowed, main.bounds).occlusions)
        assertEquals(CaptureWindowSelection.resolve(allowed, main.bounds), CaptureWindowSelection.resolve(allowed.reversed(), main.bounds))
        assertEquals(CaptureWindowSelection.Unavailable.OBSCURED,
            CaptureWindowSelection.resolve(listOf(first, main, adjoining), main.bounds))
    }

    @Test fun focusedSmallWindowsCanRecoverTheirMainAppWithoutSwitchingOverAnIndependentPane() {
        val main = window(1).copy(active = false, focused = false)
        val childBounds = Rect(140, 120, 218, 173)
        val child = popup(2, childBounds, focused = true, parent = 1)
        assertEquals(main, selected(listOf(main, child), main.bounds).target)
        val system = child.copy(type = AccessibilityWindowInfo.TYPE_SYSTEM, parentId = null)
        assertEquals(main, selected(listOf(main, system), main.bounds).target)
        assertEquals(main, selected(listOf(main, child.copy(parentId = null)), main.bounds, previous = 1).target)

        val left = main.copy(bounds = Rect(0, 0, 200, 800), active = true)
        val right = window(3).copy(bounds = Rect(200, 0, 400, 800), layer = 3)
        assertEquals(right, selected(listOf(left, right), main.bounds, previous = 1).target)
    }

    @Test fun systemPopupInTheStatusBarKeepsAnInsetAppEvenWhenItTakesFocus() {
        val screen = window(1).bounds
        val main = window(1).copy(bounds = Rect(0, 64, 400, 752), active = false, focused = false)
        val popup = popup(2, Rect(140, 8, 260, 54), focused = true).copy(type = AccessibilityWindowInfo.TYPE_SYSTEM)
        val selection = selected(listOf(main, popup), screen)
        assertEquals(main, selection.target)
        assertTrue(selection.occlusions.isEmpty())

        val shade = popup.copy(bounds = Rect(0, 0, 400, 480))
        assertEquals(CaptureWindowSelection.Unavailable.OBSCURED,
            CaptureWindowSelection.resolve(listOf(main, shade), screen, previousTargetId = main.id))
    }

    private fun selected(windows: List<CaptureWindow>, screen: Rect, previous: Int? = null) =
        CaptureWindowSelection.resolve(windows, screen, previous) as CaptureWindowSelection.Selection

    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private class FakeSource : WindowCaptureSource {
        override var connected = true
        override var settingsVisible = false
        override var locked = false
        var items = listOf(window(1))
        val requests = mutableListOf<Int>()
        val callbacks = mutableListOf<(Result<Bitmap>) -> Unit>()
        var listener: ScreenAccessService.Listener? = null
        override fun windows() = items
        override fun displayBounds() = Rect(0, 0, 400, 800)
        override fun capture(windowId: Int, callback: (Result<Bitmap>) -> Unit) {
            requests += windowId
            callbacks += callback
        }
        override fun addListener(listener: ScreenAccessService.Listener) { this.listener = listener }
        override fun removeListener(listener: ScreenAccessService.Listener) { if (this.listener === listener) this.listener = null }
        fun succeed(index: Int): Bitmap {
            val bitmap = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE)
            callbacks[index](Result.success(bitmap))
            return bitmap
        }
    }

    companion object {
        private fun window(id: Int) = CaptureWindow(id, AccessibilityWindowInfo.TYPE_APPLICATION, 1, true, true, Rect(0, 0, 400, 800))

        private fun popup(id: Int, bounds: Rect, focused: Boolean = false, parent: Int? = null) = CaptureWindow(
            id, AccessibilityWindowInfo.TYPE_APPLICATION, 2, focused, focused, bounds, parentId = parent,
        )
    }
}
