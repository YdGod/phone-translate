package com.screentranslator.app.capture

import android.graphics.Rect
import android.graphics.Region
import android.graphics.RegionIterator
import android.view.accessibility.AccessibilityWindowInfo
import kotlin.math.abs
import kotlin.math.ln

internal object CaptureWindowSelection {
    sealed interface Resolution
    data class Selection(val target: CaptureWindow, val occlusions: List<Rect>) : Resolution
    enum class Unavailable : Resolution { NO_WINDOW, OBSCURED }

    fun resolve(windows: List<CaptureWindow>, screen: Rect, previousTargetId: Int? = null,
                activeWindowId: Int? = null, content: Rect = screen): Resolution {
        val apps = windows.mapNotNull { window ->
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) return@mapNotNull null
            applicationBounds(window, screen)?.let { ApplicationWindow(window, it) }
        }
        val foreground = apps.filter { it.window.id == activeWindowId || it.window.focused || it.window.active }
            .maxWithOrNull(compareBy<ApplicationWindow> { it.window.id == activeWindowId }
                .thenBy { it.window.focused }.thenBy { it.window.active }.thenBy { it.window.layer })
        val target = if (foreground == null) {
            if (windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD &&
                    (it.focused || it.active || it.id == activeWindowId) && it.occupiedRegion().op(screen, Region.Op.INTERSECT) }) {
                return Unavailable.OBSCURED
            }
            apps.singleOrNull { isCredibleMainWindow(it.bounds, screen) } ?: return Unavailable.NO_WINDOW
        } else {
            val hosts = apps.filter { isAuxiliaryOf(foreground, it, screen, previousTargetId) }
            hosts.firstOrNull { it.window.id == foreground.window.parentId }
                ?: hosts.firstOrNull { it.window.id == previousTargetId }
                ?: hosts.singleOrNull()
                ?: foreground
        }

        val covered = Region()
        val obstruction = Region()
        for (other in windows) {
            if (other.id == target.window.id || other.layer <= target.window.layer ||
                other.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val overlap = other.occupiedRegion().apply { op(target.bounds, Region.Op.INTERSECT) }
            if (overlap.isEmpty) continue
            if (other.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) return Unavailable.OBSCURED
            covered.op(overlap, Region.Op.UNION)
            if (!isSystemBar(other, screen)) obstruction.op(overlap, Region.Op.UNION)
        }
        val occlusions = rectangles(covered)
        val appContent = target.bounds.clippedTo(content) ?: target.bounds
        obstruction.op(appContent, Region.Op.INTERSECT)
        if (rectangles(obstruction).sumOf(::area) > area(appContent) / COVERAGE_DIVISOR) return Unavailable.OBSCURED
        return Selection(target.window, occlusions)
    }

    private fun isSystemBar(window: CaptureWindow, screen: Rect): Boolean {
        if (window.type != AccessibilityWindowInfo.TYPE_SYSTEM) return false
        val bounds = window.bounds.clippedTo(screen) ?: return false
        val horizontal = bounds.width() >= screen.width() * .9f && bounds.height() <= screen.height() * .1f &&
            (bounds.top == screen.top || bounds.bottom == screen.bottom)
        val vertical = bounds.height() >= screen.height() * .9f && bounds.width() <= screen.width() * .12f &&
            (bounds.left == screen.left || bounds.right == screen.right)
        return horizontal || vertical
    }

    private fun isAuxiliaryOf(child: ApplicationWindow, host: ApplicationWindow, screen: Rect,
                              previousTargetId: Int?): Boolean {
        val window = child.window
        val main = host.window
        if (window.id == main.id || window.layer <= main.layer || !isCredibleMainWindow(host.bounds, screen)) return false
        if (area(child.bounds) > area(host.bounds) / COVERAGE_DIVISOR &&
            (windowPlacementIsContentSized(child.bounds, screen) || area(child.bounds) * 3 > area(host.bounds))) return false
        val related = window.parentId == main.id || (window.packageName != null && window.packageName == main.packageName)
        if (!related) {
            // An unknown small floating window can keep the previously visible host only if it
            // fits wholly inside it. Never replace a disjoint, independently focused pane.
            return main.id == previousTargetId && host.bounds.contains(child.bounds) &&
                (window.packageName == null || main.packageName == null)
        }
        if (Rect.intersects(child.bounds, host.bounds)) return true
        // Related chrome may have its own narrow rectangle immediately above the content window.
        val aligned = minOf(child.bounds.right, host.bounds.right) - maxOf(child.bounds.left, host.bounds.left)
        val gap = maxOf(child.bounds.top - host.bounds.bottom, host.bounds.top - child.bounds.bottom)
        return child.bounds.height() * 5 <= screen.height() && aligned * 2 >= child.bounds.width() &&
            gap <= screen.height() / 20
    }

    private data class ApplicationWindow(val window: CaptureWindow, val bounds: Rect)

    private fun isCredibleMainWindow(bounds: Rect, screen: Rect): Boolean =
        windowPlacementIsContentSized(bounds, screen) && area(bounds) >= area(screen) / 6

    private fun CaptureWindow.occupiedRegion(): Region = region?.let(::Region) ?: Region(bounds)

    private fun rectangles(region: Region): List<Rect> = buildList {
        val iterator = RegionIterator(region)
        val rectangle = Rect()
        while (iterator.next(rectangle)) add(Rect(rectangle))
    }.sortedWith(compareBy<Rect> { it.top }.thenBy { it.left }.thenBy { it.bottom }.thenBy { it.right })

    private const val COVERAGE_DIVISOR = 10
}

/** Maps window pixels to screen coordinates only when their measured geometry agrees. */
internal fun windowPlacement(window: CaptureWindow, width: Int, height: Int, display: Rect, content: Rect): Rect? {
    if (width <= 0 || height <= 0 || display.isEmpty) return null
    val root = rootBoundsFor(window, display)
    val touch = window.bounds.clippedTo(display)
    val areas = listOfNotNull(Rect(display), content.clippedTo(display)).distinct().filter { windowPlacementIsContentSized(it, display) }
    val windowBounds = listOfNotNull(root, touch).distinct().filter { windowPlacementIsContentSized(it, display) }

    // Native-sized pixels provide more reliable geometry than a narrow reported touch region.
    (windowBounds + areas).firstOrNull { abs(it.width() - width) <= 2 && abs(it.height() - height) <= 2 }?.let { return it }

    val possibleFullWindow = windowBounds.any { bounds -> areas.any { area(bounds) >= area(it) * .8 } }
    return (windowBounds + areas.filter { possibleFullWindow }).distinct().mapNotNull { candidate ->
        val xScale = candidate.width().toDouble() / width
        val yScale = candidate.height().toDouble() / height
        if (xScale !in .5..2.0 || yScale !in .5..2.0) return@mapNotNull null
        val aspectError = abs(ln(xScale / yScale))
        if (aspectError > .08) return@mapNotNull null
        candidate to (aspectError * 2 + abs(ln((xScale + yScale) * .5)))
    }.minByOrNull { it.second }?.first
}

private fun applicationBounds(window: CaptureWindow, screen: Rect): Rect? =
    listOfNotNull(rootBoundsFor(window, screen), window.bounds.clippedTo(screen)).maxByOrNull(::area)

private fun rootBoundsFor(window: CaptureWindow, screen: Rect): Rect? =
    window.rootBounds?.clippedTo(screen)?.takeIf { window.bounds.isEmpty || Rect.intersects(it, window.bounds) }

private fun Rect.clippedTo(screen: Rect): Rect? = Rect(this).takeIf { it.intersect(screen) }

private fun windowPlacementIsContentSized(bounds: Rect, screen: Rect): Boolean {
    val width = bounds.width().toDouble() / screen.width()
    val height = bounds.height().toDouble() / screen.height()
    return width >= .125 && height >= .125 && !(width >= .6 && height < .18 || height >= .6 && width < .18)
}

private fun area(bounds: Rect): Long = bounds.width().toLong() * bounds.height()
