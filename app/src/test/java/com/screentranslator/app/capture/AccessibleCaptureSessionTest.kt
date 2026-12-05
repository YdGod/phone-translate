package com.screentranslator.app.capture

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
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
    private var changes = 0
    private var disconnected = false
    private var invalidateOnScroll = true

    @Before fun setUp() {
        source = FakeSource()
        session = AccessibleCaptureSession(source, { frames += it }, { changes++ }, { errors += it }, { disconnected = true },
            shouldInvalidateOnTargetScroll = { invalidateOnScroll })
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

    @Test fun obscuringKeyboardIsRejectedButAccessibilityOverlayIsIgnored() {
        val app = window(1)
        val overlay = window(2).copy(type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, layer = 50)
        assertEquals(app, CaptureWindowSelection.select(listOf(app, overlay), Rect(0, 0, 400, 800)))
        val keyboard = overlay.copy(type = AccessibilityWindowInfo.TYPE_INPUT_METHOD, bounds = Rect(0, 500, 400, 800))
        assertNull(CaptureWindowSelection.select(listOf(app, overlay, keyboard), Rect(0, 0, 400, 800)))
    }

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
    }
}
