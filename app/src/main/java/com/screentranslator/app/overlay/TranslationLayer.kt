package com.screentranslator.app.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.LineBreaker
import android.os.LocaleList
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.view.WindowInsets
import com.screentranslator.app.core.NormalizedCaptureRegion
import com.screentranslator.app.core.ScreenText
import com.screentranslator.app.core.TextAlignment
import com.screentranslator.app.core.TextGeometry
import com.screentranslator.app.core.EraseSpan
import com.screentranslator.app.core.TranslationTextPolicy
import com.screentranslator.app.core.WritingDirection
import com.screentranslator.app.core.TextContrast
import com.screentranslator.app.core.RenderingStatus
import com.screentranslator.app.core.RenderingSummary
import kotlin.math.min
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

/** Places translated text in the original text's local (possibly rotated) rectangle. */
class TranslationLayer(context: Context) : View(context) {
    private var blocks: List<ScreenText> = emptyList()
    private var sourceWidth = 1
    private var sourceHeight = 1
    private var blackPanelEmbedding = false
    private var captureRegion: NormalizedCaptureRegion? = null
    private var captureClip: RectF? = null
    private var captureOcclusion: List<Rect> = emptyList()
    private val screenLocation = IntArray(2)
    private var prepared: List<TranslatedTextBlock> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var lastRenderingSummary: RenderingSummary = RenderingSummary()
        private set
    var lastRenderingStatuses: List<RenderingStatus> = emptyList()
        private set
    var onRenderingSummaryChanged: ((RenderingSummary) -> Unit)? = null

    fun show(items: List<ScreenText>, width: Int, height: Int, blackPanel: Boolean = false,
        region: NormalizedCaptureRegion? = null) {
        blocks = items
        blackPanelEmbedding = blackPanel
        captureRegion = region
        sourceWidth = width.coerceAtLeast(1)
        sourceHeight = height.coerceAtLeast(1)
        prepare()
        invalidate()
    }

    fun clear() { blocks = emptyList(); prepared = emptyList(); updateRenderingStatuses(emptyList()); invalidate() }

    internal fun setCaptureOcclusion(rectangles: List<Rect>) {
        if (captureOcclusion == rectangles) return
        captureOcclusion = rectangles.map(::Rect)
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { prepare() }

    private fun prepare() {
        captureClip = null
        if (width == 0 || height == 0) {
            prepared = emptyList()
            updateRenderingStatuses(blocks.map {
                when {
                    it.translated.isBlank() -> RenderingStatus.NO_TRANSLATION
                    TranslationTextPolicy.isUnchanged(it) -> RenderingStatus.UNCHANGED
                    else -> RenderingStatus.PENDING_LAYOUT
                }
            })
            return
        }
        val metrics = context.getSystemService(WindowManager::class.java).maximumWindowMetrics
        val screen = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars())
        val location = IntArray(2)
        getLocationOnScreen(location)
        var placement = CapturePlacement.fit(
            sourceWidth, sourceHeight,
            RectF(0f, 0f, screen.width().toFloat(), screen.height().toFloat()),
            RectF(insets.left.toFloat(), insets.top.toFloat(),
                (screen.width() - insets.right).toFloat(), (screen.height() - insets.bottom).toFloat()),
            location[0].toFloat(), location[1].toFloat()
        )
        val panelFontSize = if (blackPanelEmbedding) {
            val safeInsets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            placement = placement.copy(viewport = RectF(safeInsets.left - location[0].toFloat(),
                safeInsets.top - location[1].toFloat(), screen.width() - safeInsets.right - location[0].toFloat(),
                screen.height() - safeInsets.bottom - location[1].toFloat()))
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, resources.displayMetrics)
        } else null
        captureRegion?.let { region ->
            val bounds = region.bounds(sourceWidth, sourceHeight)
            val clip = RectF(
                placement.offsetX + bounds.left * placement.scale,
                placement.offsetY + bounds.top * placement.scale,
                placement.offsetX + bounds.right * placement.scale,
                placement.offsetY + bounds.bottom * placement.scale
            )
            placement.viewport?.let { if (!clip.intersect(it)) clip.setEmpty() }
            captureClip = clip
            placement = placement.copy(viewport = clip)
        }
        val decisions = if (panelFontSize == null) {
            blocks.map { TranslatedTextBlock.prepareWithStatus(it, placement) }
        } else {
            BlackPanelPlacement.arrange(blocks, placement, panelFontSize) { index, widthLimit ->
                TranslatedTextBlock.prepareWithStatus(blocks[index], placement, panelFontSize, widthLimit)
            }
        }
        prepared = decisions.mapNotNull { it.prepared }
        updateRenderingStatuses(decisions.map { it.status })
    }

    private fun updateRenderingStatuses(statuses: List<RenderingStatus>) {
        val changed = statuses != lastRenderingStatuses
        lastRenderingStatuses = statuses.toList()
        val summary = RenderingSummary.from(statuses)
        if (changed || summary != lastRenderingSummary) {
            lastRenderingSummary = summary
            onRenderingSummaryChanged?.invoke(summary)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val checkpoint = canvas.save()
        try {
            captureClip?.let { if (!canvas.clipRect(it)) return }
            if (captureOcclusion.isNotEmpty()) {
                getLocationOnScreen(screenLocation)
                for (rect in captureOcclusion) {
                    if (!canvas.clipOutRect(rect.left - screenLocation[0], rect.top - screenLocation[1],
                            rect.right - screenLocation[0], rect.bottom - screenLocation[1])) return
                }
            }
            // An annotation mask can extend into a neighbor's layout. Finish every
            // source cleanup before drawing any target text, regardless of block order.
            prepared.forEach { it.drawSourceCleanup(canvas, paint) }
            prepared.forEach { it.drawPanel(canvas, paint) }
            prepared.forEach { it.drawInk(canvas) }
        } finally { canvas.restoreToCount(checkpoint) }
    }
}

/** Projection may supply the whole display or only the app area excluding system bars. */
internal data class CapturePlacement(val scale: Float, val offsetX: Float, val offsetY: Float,
                                    val displayShortEdge: Float = 0f,
                                    val viewport: RectF? = null) {
    companion object {
        fun fit(sourceWidth: Int, sourceHeight: Int, full: RectF, app: RectF,
                viewX: Float = 0f, viewY: Float = 0f): CapturePlacement {
            val sourceAspect = sourceWidth.toFloat() / sourceHeight
            fun aspectError(rect: RectF): Float = if (rect.width() > 0 && rect.height() > 0)
                abs(rect.width() / rect.height() - sourceAspect) else Float.MAX_VALUE
            // Compare both candidates instead of a fixed tolerance that can mistake
            // a tall app capture for the whole display and shift every translated line.
            val area = if (aspectError(full) <= aspectError(app)) full else app
            val scale = min(area.width() / sourceWidth, area.height() / sourceHeight)
            return CapturePlacement(scale,
                area.left + (area.width() - sourceWidth * scale) / 2 - viewX,
                area.top + (area.height() - sourceHeight * scale) / 2 - viewY,
                minOf(full.width(), full.height()), RectF(full).apply { offset(-viewX, -viewY) })
        }
    }
}

internal data class RenderDecision(
    val prepared: TranslatedTextBlock?,
    val status: RenderingStatus,
    val minimumGlyphHeightPx: Float = 0f,
    val actualTextSizePx: Float? = null,
    val usedHorizontalFallback: Boolean = false,
    val usedSoftLineReflow: Boolean = false,
    val usedExpandedBounds: Boolean = false,
    val usedOpaqueBacking: Boolean = false,
)

internal data class TranslatedTextBlock(
    val centerX: Float,
    val centerY: Float,
    val width: Float,
    val height: Float,
    val rotationDegrees: Float,
    val background: Int,
    val maskMargin: Float,
    val layout: StaticLayout,
    val inkBounds: RectF,
    val textOffsetX: Float,
    val textOffsetY: Float,
    val preciseMask: PositionedEraseMask? = null,
    val verticalLayout: VerticalTextLayout? = null,
    val sourceBacking: RectF? = null,
    val drawLayoutBacking: Boolean = preciseMask == null,
    val panelColor: Int? = null,
    val panelCornerRadius: Float = 0f,
) {
    fun draw(canvas: Canvas, paint: Paint) {
        drawBackground(canvas, paint)
        drawInk(canvas)
    }

    fun drawBackground(canvas: Canvas, paint: Paint) {
        drawSourceCleanup(canvas, paint)
        drawPanel(canvas, paint)
    }

    fun drawSourceCleanup(canvas: Canvas, paint: Paint) {
        // Source annotations can be outside the new text box. Restore only their
        // classified pixels before applying the narrower translation layout clip.
        // A transparent background remains the supported ink-only measurement mode.
        if (Color.alpha(background) == 0) return
        preciseMask?.draw(canvas, paint)
        val bounds = sourceBacking ?: return
        val originalColor = paint.color
        val originalStyle = paint.style
        val originalAntiAlias = paint.isAntiAlias
        try {
            paint.color = background or 0xff000000.toInt()
            paint.style = Paint.Style.FILL
            paint.isAntiAlias = false
            canvas.drawRect(bounds, paint)
        } finally {
            paint.color = originalColor
            paint.style = originalStyle
            paint.isAntiAlias = originalAntiAlias
        }
    }

    fun drawPanel(canvas: Canvas, paint: Paint) {
        val color = panelColor ?: (background or 0xff000000.toInt())
        if (!drawLayoutBacking || (panelColor == null && Color.alpha(background) == 0)) return
        val checkpoint = canvas.save()
        val originalColor = paint.color
        val originalStyle = paint.style
        try {
            paint.color = color
            paint.style = Paint.Style.FILL
            canvas.translate(centerX, centerY)
            canvas.rotate(rotationDegrees)
            canvas.translate(-width / 2, -height / 2)
            canvas.drawRoundRect(-maskMargin, -maskMargin, width + maskMargin, height + maskMargin,
                panelCornerRadius, panelCornerRadius, paint)
            if (panelColor != null) {
                // Keep the rim translucent, but stop underlying original glyphs showing through translated text.
                paint.color = color or 0xff000000.toInt()
                canvas.drawRect(
                    (textOffsetX + minOf(0f, inkBounds.left)).coerceAtLeast(0f),
                    (textOffsetY + minOf(0f, inkBounds.top)).coerceAtLeast(0f),
                    (textOffsetX + maxOf(layout.width.toFloat(), inkBounds.right)).coerceAtMost(width),
                    (textOffsetY + maxOf(layout.height.toFloat(), inkBounds.bottom)).coerceAtMost(height),
                    paint,
                )
            }
        } finally {
            paint.color = originalColor
            paint.style = originalStyle
            canvas.restoreToCount(checkpoint)
        }
    }

    fun drawInk(canvas: Canvas) {
        val checkpoint = canvas.save()
        try {
            canvas.translate(centerX, centerY)
            canvas.rotate(rotationDegrees)
            canvas.translate(-width / 2, -height / 2)
            canvas.clipRect(0f, 0f, width, height)
            // Keep the font's native proportions. The target clip is independent
            // from potentially wider source-glyph/annotation cleanup spans.
            if (verticalLayout != null) verticalLayout.draw(canvas) else {
                canvas.translate(textOffsetX, textOffsetY)
                layout.draw(canvas)
            }
        } finally {
            canvas.restoreToCount(checkpoint)
        }
    }

    companion object {
        fun prepare(block: ScreenText, placement: CapturePlacement): TranslatedTextBlock? =
            prepareWithStatus(block, placement).prepared

        fun prepareWithStatus(block: ScreenText, placement: CapturePlacement, panelFontSize: Float? = null,
                              maxPanelWidth: Float? = null): RenderDecision {
            if (block.translated.isBlank()) return RenderDecision(null, RenderingStatus.NO_TRANSLATION)
            if (TranslationTextPolicy.isUnchanged(block)) return RenderDecision(null, RenderingStatus.UNCHANGED)
            if (!placement.scale.isFinite() || placement.scale <= 0f || !placement.offsetX.isFinite() || !placement.offsetY.isFinite())
                return RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
            placement.viewport?.let {
                if (it.width() < 1f || it.height() < 1f || !it.left.isFinite() || !it.top.isFinite() ||
                    !it.right.isFinite() || !it.bottom.isFinite()) return RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
            }
            val verticalSource = block.writingDirection == WritingDirection.VERTICAL
            val surface = block.surface?.takeIf { verticalSource || abs(block.geometry.rotationDegrees) < .5f }
            fun valid(geometry: TextGeometry): Boolean = geometry.width > 0f && geometry.height > 0f &&
                geometry.width.isFinite() && geometry.height.isFinite() && geometry.centerX.isFinite() &&
                geometry.centerY.isFinite() && geometry.rotationDegrees.isFinite()
            val sourceGeometry = (if (verticalSource) TextGeometry.fromBounds(block.bounds) else block.geometry)
                .takeIf(::valid) ?: TextGeometry.fromBounds(block.bounds).takeIf(::valid)
            val sourceBacking = block.bounds.takeUnless { it.isEmpty }?.let { bounds ->
                RectF(
                    floor(placement.offsetX + bounds.left * placement.scale),
                    floor(placement.offsetY + bounds.top * placement.scale),
                    ceil(placement.offsetX + bounds.right * placement.scale),
                    ceil(placement.offsetY + bounds.bottom * placement.scale),
                ).takeIf { rect -> rect.left.isFinite() && rect.top.isFinite() && rect.right.isFinite() && rect.bottom.isFinite() &&
                    (placement.viewport?.let { rect.intersect(it) } ?: true) }
            }
            val preciseMask = surface?.let { PositionedEraseMask(it.eraseSpans, placement) }
            if (panelFontSize != null) {
                return BlackPanelLayout.prepare(block, placement, sourceGeometry, sourceBacking, preciseMask,
                    surface?.requiresSourceBacking == true, panelFontSize, maxPanelWidth)
            }
            val analyzedGeometry = surface?.layoutBounds?.takeUnless { it.isEmpty }?.let(TextGeometry::fromBounds)?.takeIf(::valid)
            val geometry = analyzedGeometry ?: sourceGeometry ?: return RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
            val width = geometry.width * placement.scale
            val height = geometry.height * placement.scale
            val centerX = placement.offsetX + geometry.centerX * placement.scale
            val centerY = placement.offsetY + geometry.centerY * placement.scale
            if (!width.isFinite() || !height.isFinite() || !centerX.isFinite() || !centerY.isFinite())
                return RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
            val sourceGlyphHeight = block.lineHeight.takeIf { it.isFinite() && it > 0f }
                ?: (if (verticalSource) block.bounds.width().toFloat() else block.bounds.height().toFloat()) /
                    block.lineCount.coerceAtLeast(1)
            val preferredGlyphHeight = ReadableTextPolicy.minimumGlyphHeight(sourceGlyphHeight, placement)
            val foreground = TextContrast.readable(block.foreground, block.background)
            val useVertical = verticalSource && VerticalTextLayout.supports(block.translated, block.targetLanguageTag)
            val envelope = AdaptiveDisplayBounds.envelope(centerX, centerY, width, height, geometry.rotationDegrees)
            if (!envelope.left.isFinite() || !envelope.top.isFinite() || !envelope.right.isFinite() || !envelope.bottom.isFinite())
                return RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
            val softReflow = SoftLineReflow.reflow(block.translated).takeIf { it != block.translated }

            fun attempt(cx: Float, cy: Float, w: Float, h: Float, angle: Float, floor: Float,
                        adapted: Boolean, backing: Boolean, reflowAllowed: Boolean,
                        expanded: Boolean = false, forceText: String? = null): RenderDecision? {
                if (w < 1f || h < 1f) return null
                fun vertical(text: String) = VerticalTextLayout.fit(text, w, h, foreground,
                    sourceGlyphHeight * placement.scale, block.targetLanguageTag, floor)
                fun horizontal(text: String, reflowed: Boolean) = TranslationTextFitter.fitReadableParagraph(text, w, h,
                    foreground, block.alignment, sourceGlyphHeight * placement.scale,
                    if (verticalSource || reflowed) 1 else block.lineCount, block.targetLanguageTag, floor)
                val text = forceText ?: block.translated
                val reflow = if (reflowAllowed && forceText == null) softReflow else null
                var reflowed = text != block.translated
                val verticalLayout = if (useVertical) {
                    vertical(text) ?: reflow?.let { vertical(it)?.also { reflowed = true } } ?: return null
                } else null
                val paragraph = if (useVertical) null else {
                    horizontal(text, reflowed) ?: reflow?.let { horizontal(it, true)?.also { reflowed = true } } ?: return null
                }
                // The fitting rectangle can be smaller or shifted at the viewport edge.
                // Retain any known source spans and cover the OCR box when erasure is uncertain.
                val coverSource = surface?.requiresSourceBacking == true ||
                    (backing && surface?.eraseSpans.isNullOrEmpty()) || (surface == null && abs(angle) < .5f)
                val prepared = TranslatedTextBlock(cx, cy, w, h, angle, block.background,
                    if (backing || surface != null) 0f else placement.scale.coerceIn(.5f, 2f),
                    verticalLayout?.layout ?: paragraph!!.layout,
                    verticalLayout?.inkBounds ?: paragraph!!.inkBounds,
                    paragraph?.offsetX ?: 0f, paragraph?.offsetY ?: 0f,
                    preciseMask, verticalLayout, sourceBacking?.takeIf { coverSource },
                    drawLayoutBacking = backing || preciseMask == null)
                return RenderDecision(prepared,
                    if (adapted) RenderingStatus.DISPLAYED_ADAPTED else RenderingStatus.DISPLAYED,
                    floor, prepared.layout.paint.textSize, verticalSource && !useVertical, reflowed,
                    expanded, backing)
            }

            val hasSafeLayout = surface == null || analyzedGeometry != null
            val sourceGeometryRecovered = !valid(block.geometry) && sourceGeometry != null
            if (hasSafeLayout && AdaptiveDisplayBounds.inside(envelope, placement.viewport)) {
                attempt(centerX, centerY, width, height, geometry.rotationDegrees, preferredGlyphHeight,
                    adapted = sourceGeometryRecovered, backing = false,
                    reflowAllowed = surface?.layoutExpanded == true && surface.cleanupMode == "closed-flat-bubble")?.let { return it }
                // Reading comfort is a preference, never a reason to discard translated content.
                val compact = ReadableTextPolicy.compactGlyphHeight(sourceGlyphHeight, placement)
                attempt(centerX, centerY, width, height, geometry.rotationDegrees, compact,
                    adapted = true, backing = false, reflowAllowed = true)?.let { return it }
            }

            // Rejected/empty surface analysis still has a valid OCR anchor. Allow a limited
            // opaque local panel as explicitly requested, instead of silently retaining the source.
            val localBounds = AdaptiveDisplayBounds.candidates(envelope, sourceGlyphHeight * placement.scale, placement)
            val compact = ReadableTextPolicy.compactGlyphHeight(sourceGlyphHeight, placement)
            for (bounds in localBounds) {
                attempt(bounds.centerX(), bounds.centerY(), bounds.width(), bounds.height(), 0f, compact,
                    adapted = true, backing = true, reflowAllowed = true,
                    expanded = bounds != envelope)?.let { return it }
            }
            val largest = localBounds.last()
            // Very long responses may sacrifice legibility, but use real font sizes and
            // complete shaping. This is not the old invisible .05px-success shortcut.
            for (floor in listOf(4f, 2f, 1f, .75f, .5f)) {
                attempt(largest.centerX(), largest.centerY(), largest.width(), largest.height(), 0f, floor,
                    adapted = true, backing = true, reflowAllowed = true, expanded = largest != envelope)?.let { return it }
            }
            // Preserve every non-whitespace character if excessive hard paragraph breaks
            // alone consume the local panel. Original formatting remains in the transcript.
            val compactText = block.translated.replace(Regex("[\\r\\n]+"), " ")
            for (floor in listOf(4f, 2f, 1f, .75f, .5f)) {
                attempt(largest.centerX(), largest.centerY(), largest.width(), largest.height(), 0f, floor,
                    adapted = true, backing = true, reflowAllowed = false, expanded = largest != envelope,
                    forceText = compactText)?.let { return it }
            }
            // A viewport below one drawable pixel, or text with no drawable characters,
            // has no meaningful geometry. Ordinary space/reading thresholds never reach here.
            return RenderDecision(null, RenderingStatus.INVALID_GEOMETRY)
        }
    }
}

/** Managed span data only; no per-snapshot bitmap or persistent native path to dispose. */
internal data class PositionedEraseMask(val spans: List<EraseSpan>, val placement: CapturePlacement) {
    fun draw(canvas: Canvas, paint: Paint) {
        val checkpoint = canvas.save()
        val originalColor = paint.color
        val originalStyle = paint.style
        val originalAntiAlias = paint.isAntiAlias
        try {
            canvas.translate(placement.offsetX, placement.offsetY)
            canvas.scale(placement.scale, placement.scale)
            paint.style = Paint.Style.FILL
            // Spans represent actual pixel coverage. Edge antialiasing would touch
            // neighboring protected pixels and soften gaps between adjacent rows.
            paint.isAntiAlias = false
            spans.forEach { span ->
                if (span.endX > span.startX) {
                    paint.color = span.color
                    canvas.drawRect(span.startX.toFloat(), span.y.toFloat(),
                        span.endX.toFloat(), span.y + 1f, paint)
                }
            }
        } finally {
            paint.color = originalColor
            paint.style = originalStyle
            paint.isAntiAlias = originalAntiAlias
            canvas.restoreToCount(checkpoint)
        }
    }
}

/** Measures the actual translation, including wrapping and fallback font metrics. */
internal object TranslationTextFitter {
    data class Paragraph(val layout: StaticLayout, val inkBounds: RectF,
                         val offsetX: Float, val offsetY: Float)

    fun fitParagraph(text: String, width: Float, height: Float, foreground: Int,
                     alignment: TextAlignment = TextAlignment.START,
                     sourceLineHeight: Float = Float.NaN, sourceLineCount: Int = 1,
                     targetLanguageTag: String = ""): Paragraph = requireNotNull(fitBoundedParagraph(text, width, height,
        foreground, alignment, sourceLineHeight, sourceLineCount, targetLanguageTag, 0f))

    fun fitReadableParagraph(text: String, width: Float, height: Float, foreground: Int,
                     alignment: TextAlignment = TextAlignment.START,
                     sourceLineHeight: Float = Float.NaN, sourceLineCount: Int = 1,
                     targetLanguageTag: String = "", minimumGlyphHeightPx: Float): Paragraph? =
        fitBoundedParagraph(text, width, height, foreground, alignment, sourceLineHeight, sourceLineCount,
            targetLanguageTag, minimumGlyphHeightPx)

    private fun fitBoundedParagraph(text: String, width: Float, height: Float, foreground: Int,
                     alignment: TextAlignment, sourceLineHeight: Float, sourceLineCount: Int,
                     targetLanguageTag: String, minimumGlyphHeightPx: Float): Paragraph? {
        require(width >= 1f && height >= 1f && width.isFinite() && height.isFinite())
        require(minimumGlyphHeightPx.isFinite() && minimumGlyphHeightPx >= 0f)
        // The model's explicit paragraphs/lists/identifiers are content, not disposable
        // source line breaks. Keep all code points; StaticLayout handles additional wrapping.
        val flowingText = text
        val profile = TextLayoutPolicy.profile(flowingText, targetLanguageTag)
        val sourceLines = sourceLineCount.coerceAtLeast(1)
        val lineLimit = (height / sourceLines).coerceAtLeast(.05f)
        val visibleLineHeight = sourceLineHeight.takeIf { it.isFinite() && it > 0f }
            ?.coerceAtMost(lineLimit) ?: lineLimit

        // OCR reports the glyphs' visible height rather than the font's line box.
        // Calibrate with the main script, not an emoji or a single unusually tall accent.
        // Final ink measurement still accounts for every actual glyph and combining mark.
        val probe = naturalPaint(64f, foreground, profile)
        val glyphBounds = Rect()
        val reference = profile.calibrationText
        probe.getTextBounds(reference, 0, reference.length, glyphBounds)
        val probeHeight = glyphBounds.height().takeIf { it > 0 }?.toFloat()
            ?: (probe.fontMetrics.descent - probe.fontMetrics.ascent).coerceAtLeast(1f)
        val minimumSize = (64f * minimumGlyphHeightPx / probeHeight).coerceAtLeast(.05f)
        val naturalSize = (64f * visibleLineHeight / probeHeight).coerceAtLeast(minimumSize)
        val layoutWidth = width.toInt().coerceAtLeast(1)

        fun measure(size: Float): Pair<StaticLayout, RectF> {
            val layout = createLayout(flowingText, naturalPaint(size, foreground, profile), layoutWidth,
                alignment, LineBreaker.BREAK_STRATEGY_BALANCED, profile)
            return layout to measureInk(layout, fallbackToLayout = false)
        }
        fun fits(candidate: Pair<StaticLayout, RectF>): Boolean {
            val (layout, ink) = candidate
            return !ink.isEmpty && ink.width() <= width && ink.height() <= height &&
                (0 until layout.lineCount).all { layout.getLineMax(it) <= width + .01f }
        }

        var chosen = measure(naturalSize)
        if (!fits(chosen)) {
            // Only reduce a genuine font size. Never stretch X/Y or inflate a short
            // translation to consume the whole source block's width or multiple lines.
            // Very small fonts can rasterize to no ink. Search down from the natural
            // size instead of treating a tiny empty minimum as a valid lower bound.
            var lower = naturalSize
            var upper = naturalSize
            var feasible: Pair<StaticLayout, RectF>? = null
            while (lower > minimumSize && feasible == null) {
                upper = lower
                lower = maxOf(minimumSize, lower * .8f)
                measure(lower).takeIf(::fits)?.let { feasible = it }
            }
            chosen = feasible ?: return null
            for (step in 1..12) {
                val candidate = measure(lower + (upper - lower) * step / 13f)
                if (fits(candidate) && candidate.first.paint.textSize > chosen.first.paint.textSize) chosen = candidate
            }
        }
        if (!fits(chosen)) return null
        val (layout, ink) = chosen
        val offsetX = when (alignment) {
            TextAlignment.START -> -ink.left
            TextAlignment.CENTER -> (width - ink.width()) / 2f - ink.left
            TextAlignment.END -> width - ink.width() - ink.left
        }
        // A two-line source title translated to one line keeps its original top edge.
        // Small single-line controls retain the source line's vertical center.
        val offsetY = if (sourceLines == 1 && layout.lineCount == 1)
            (height - ink.height()) / 2f - ink.top else -ink.top
        return Paragraph(layout, ink, offsetX, offsetY)
    }

    private fun naturalPaint(size: Float, foreground: Int, profile: TextLayoutProfile) =
        TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = foreground
            textSize = size
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            textScaleX = 1f
            letterSpacing = 0f
            textLocales = LocaleList(profile.locale)
        }

    /** Measure actual fallback-font glyphs, including accents and CJK metric padding. */
    internal fun measureInk(layout: StaticLayout, fallbackToLayout: Boolean = true): RectF {
        val padding = ceil(layout.paint.textSize * 1.5f).toInt().coerceAtLeast(3)
        val rasterScale = minOf(1f, 1536f / (layout.width + padding * 2),
            1536f / (layout.height + padding * 2).coerceAtLeast(1))
        val bitmap = Bitmap.createBitmap(ceil((layout.width + padding * 2) * rasterScale).toInt().coerceAtLeast(1),
            ceil((layout.height + padding * 2) * rasterScale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.scale(rasterScale, rasterScale)
            canvas.translate(padding.toFloat(), padding.toFloat())
            val previousColor = layout.paint.color
            try {
                layout.paint.color = Color.BLACK
                layout.draw(canvas)
            } finally { layout.paint.color = previousColor }
            val row = IntArray(bitmap.width)
            var left = bitmap.width
            var top = bitmap.height
            var right = -1
            var bottom = -1
            for (y in 0 until bitmap.height) {
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                for (x in row.indices) if (Color.alpha(row[x]) > 8) {
                    left = minOf(left, x); right = maxOf(right, x)
                    top = minOf(top, y); bottom = maxOf(bottom, y)
                }
            }
            if (right >= left && bottom >= top) {
                return RectF(left / rasterScale - padding, top / rasterScale - padding,
                    (right + 1) / rasterScale - padding, (bottom + 1) / rasterScale - padding)
            }
            return if (fallbackToLayout) RectF(0f, 0f, layout.width.toFloat().coerceAtLeast(1f), layout.height.toFloat().coerceAtLeast(1f))
                else RectF()
        } finally { bitmap.recycle() }
    }

    private fun createLayout(text: String, paint: TextPaint, width: Int, alignment: TextAlignment,
                             breakStrategy: Int = LineBreaker.BREAK_STRATEGY_HIGH_QUALITY,
                             profile: TextLayoutProfile = TextLayoutPolicy.profile(text, ""),
                             maxLines: Int? = null, additionalLineSpacing: Float = 0f): StaticLayout {
        paint.textLocales = LocaleList(profile.locale)
        val styled = profile.alignedText(text, alignment)
        return StaticLayout.Builder.obtain(styled, 0, styled.length, paint, width)
            .setAlignment(profile.alignmentFor(text, 0, text.length, alignment))
            .setTextDirection(profile.direction)
            .setIncludePad(false)
            .setUseLineSpacingFromFallbacks(true)
            .setBreakStrategy(breakStrategy)
            .setLineBreakConfig(profile.lineBreakConfig)
            .setHyphenationFrequency(profile.hyphenation)
            .apply {
                maxLines?.let { setMaxLines(it).setEllipsize(TextUtils.TruncateAt.END) }
                if (additionalLineSpacing > 0f) setLineSpacing(additionalLineSpacing, 1f)
            }
            .build()
    }

    fun panelParagraph(text: String, profile: TextLayoutProfile, width: Int, size: Float, maxLines: Int? = null): StaticLayout {
        val leadingSide = if (profile.direction.isRtl(text, 0, text.length)) TextAlignment.END else TextAlignment.START
        fun layout(lineSpacing: Float = 0f) = createLayout(text, naturalPaint(size, Color.WHITE, profile), width, leadingSide,
            LineBreaker.BREAK_STRATEGY_HIGH_QUALITY, profile, maxLines, lineSpacing)
        val initial = layout()
        val clearance = panelLineClearance(initial)
        return if (clearance > 0f) layout(clearance) else initial
    }

    private fun panelLineClearance(layout: StaticLayout): Float {
        if (layout.lineCount < 2) return 0f
        val ink = Rect()
        var previousBottom: Int? = null
        var extra = 0
        for (line in 0 until layout.lineCount) {
            val start = layout.getLineStart(line)
            val visibleEnd = layout.getLineVisibleEnd(line)
            val end = if (layout.getEllipsisCount(line) == 0) visibleEnd
                else minOf(visibleEnd, start + layout.getEllipsisStart(line))
            if (end <= start) continue
            layout.paint.getTextBounds(layout.text, start, end, ink)
            if (ink.isEmpty) continue
            val baseline = layout.getLineBaseline(line)
            val top = baseline + ink.top
            val bottom = baseline + ink.bottom
            previousBottom?.let { if (it > top) extra = maxOf(extra, it - top + 1) }
            previousBottom = maxOf(previousBottom ?: bottom, bottom)
        }
        return extra.toFloat()
    }

    fun fit(text: String, width: Float, height: Float, foreground: Int,
            alignment: TextAlignment = TextAlignment.START,
            breakStrategy: Int = LineBreaker.BREAK_STRATEGY_HIGH_QUALITY): StaticLayout {
        require(width >= 1f && height >= 1f)
        val layoutWidth = width.toInt().coerceAtLeast(1)
        fun measure(size: Float): StaticLayout {
            // Each candidate owns its paint so measuring the next size cannot mutate a
            // saved layout through a shared TextPaint reference.
            val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                color = foreground
                textSize = size
            }
            return createLayout(text, textPaint, layoutWidth, alignment, breakStrategy)
        }
        fun fits(layout: StaticLayout): Boolean = layout.height <= height &&
            (0 until layout.lineCount).all { layout.getLineMax(it) <= width + 0.01f }

        // Low-level shaping utility retained for legacy typography tests and diagrams.
        // The production overlay first tries a comfortable size, then adapts locally.
        var low = 0.05f
        var high = height * 2f + 1f
        var best = measure(low)
        repeat(15) {
            if (high - low > 0.05f) {
                val candidateSize = (low + high) / 2
                val candidate = measure(candidateSize)
                if (fits(candidate)) { low = candidateSize; best = candidate }
                else high = candidateSize
            }
        }
        return best
    }
}
