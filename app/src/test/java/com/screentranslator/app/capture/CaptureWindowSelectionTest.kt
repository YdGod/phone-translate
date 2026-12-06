package com.screentranslator.app.capture

import android.graphics.Rect
import android.graphics.Region
import android.view.accessibility.AccessibilityWindowInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptureWindowSelectionTest {
    private val display = Rect(0, 0, 400, 800)
    private val content = Rect(0, 24, 400, 776)

    @Test fun aFocusedToolbarDoesNotReplaceItsRelatedContentWindow() {
        val app = window(1, Rect(0, 96, 400, 776), owner = "example.reader")
        val toolbar = window(2, Rect(0, 24, 400, 93), focused = true, layer = 3, owner = "example.reader")

        val selection = selected(listOf(toolbar, app), activeWindowId = toolbar.id)

        assertEquals(app, selection.target)
        assertEquals(emptyList<Rect>(), selection.occlusions)
    }

    @Test fun oneVisibleMainWindowSurvivesLossOfFocusButTwoIndependentPanesDoNotGuess() {
        val left = window(1, Rect(0, 24, 198, 776))
        val right = window(2, Rect(202, 24, 400, 776), layer = 3)
        val ownOverlay = window(3, Rect(display), focused = true, layer = 4)
            .copy(type = AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY)

        assertEquals(left, selected(listOf(left, ownOverlay)).target)
        assertEquals(CaptureWindowSelection.Unavailable.NO_WINDOW,
            CaptureWindowSelection.resolve(listOf(left, right, ownOverlay), display))
        assertEquals(right.id, selected(listOf(left, right.copy(focused = true)), previous = left.id).target.id)
        assertEquals(right, selected(listOf(left, right), activeWindowId = right.id).target)
    }

    @Test fun anUnrelatedFocusedPopupDoesNotInheritThePreviousAppsIdentity() {
        val app = window(1, Rect(content), owner = "example.reader")
        val other = window(2, Rect(120, 140, 270, 280), focused = true, layer = 3, owner = "example.other")

        assertEquals(other, selected(listOf(app, other), previous = app.id).target)
    }

    @Test fun modestRealCoverageIsMaskedButKeyboardAndLargeCoverageStopCapture() {
        val app = window(1, Rect(content), focused = true)
        val chip = Rect(200, 35, 273, 73)
        val popup = window(2, Rect(display), layer = 2).copy(
            type = AccessibilityWindowInfo.TYPE_SYSTEM, region = Region(chip),
        )
        assertEquals(listOf(chip), selected(listOf(app, popup)).occlusions)
        val keyboard = popup.copy(type = AccessibilityWindowInfo.TYPE_INPUT_METHOD)
        assertEquals(CaptureWindowSelection.Unavailable.OBSCURED,
            CaptureWindowSelection.resolve(listOf(app, keyboard), display))
        val shade = popup.copy(region = Region(Rect(0, 0, 400, 300)))
        assertEquals(CaptureWindowSelection.Unavailable.OBSCURED,
            CaptureWindowSelection.resolve(listOf(app, shade), display))
    }

    @Test fun statusBarDoesNotMakeAnAppsOwnSmallPopupLookLikeLargeObstruction() {
        val app = window(1, Rect(display), layer = -1, owner = "example.reader")
        val popup = window(2, Rect(0, 60, 400, 130), focused = true, layer = 0, owner = "example.reader")
        val statusBar = window(3, Rect(0, 0, 400, 60), layer = 1)
            .copy(type = AccessibilityWindowInfo.TYPE_SYSTEM)
        val windows = listOf(app, popup, statusBar)
        val selection = selected(windows, previous = app.id, activeWindowId = popup.id)
        assertEquals(app.id, selection.target.id)
        assertEquals(listOf(Rect(0, 0, 400, 130)), selection.occlusions)
        assertEquals(selection, CaptureWindowSelection.resolve(windows, display, app.id, popup.id, Rect(0, 60, 400, 770)))
    }

    @Test fun aNativeFullFrameDoesNotShrinkIntoATouchableToolbarAndARealToolbarFrameIsRejected() {
        val toolbar = window(1, Rect(0, 27, 400, 91), focused = true)

        assertEquals(display, windowPlacement(toolbar, 400, 800, display, content))
        assertEquals(content, windowPlacement(toolbar, 400, 752, display, content))
        assertNull(windowPlacement(toolbar, 400, 64, display, content))
    }

    @Test fun rootGeometryPreservesASplitPanesOffsetAndSupportsUniformPixelScaling() {
        val pane = Rect(209, 36, 398, 756)
        val app = window(1, Rect(209, 36, 398, 87)).copy(rootBounds = pane)

        assertEquals(pane, windowPlacement(app, 189, 720, display, content))
        assertEquals(pane, windowPlacement(app, 378, 1_440, display, content))
        assertNull(windowPlacement(app, 189, 51, display, content))
    }

    private fun selected(windows: List<CaptureWindow>, previous: Int? = null, activeWindowId: Int? = null) =
        CaptureWindowSelection.resolve(windows, display, previous, activeWindowId) as CaptureWindowSelection.Selection

    private fun window(id: Int, bounds: Rect, focused: Boolean = false, layer: Int = 1, owner: String? = null) =
        CaptureWindow(id, AccessibilityWindowInfo.TYPE_APPLICATION, layer, focused, focused, bounds, packageName = owner)
}
