package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.gestures.GestureActions
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private val SIDE_BAR = 5.dp
private val STRIP = 8.dp
private val STRIP_INSET = 24.dp
private val SIDE_STRIP_INSET = 40.dp
private val FINGER_HIT = 48.dp
private val MIN_THUMB = 72.dp
private const val STRIP_LENGTH = 0.7f
private val ROUND = RoundedCornerShape(50)

/**
 * Thin bars on the screen edges while the toolbar is open, and, while [active], a shorter strip
 * set in from each edge that scrolls the page when dragged or tapped: by a finger anywhere near
 * it, by the pen only on the strip itself.
 */
@Composable
fun ScrollIndicators(
    page: PageView,
    actions: GestureActions,
    active: Boolean,
    toolbarOpen: Boolean,
    onHoldChange: (Boolean) -> Unit,
) {
    val viewport by page.viewport.collectAsStateWithLifecycle()
    val contentHeight by page.contentHeight.collectAsStateWithLifecycle()
    val toolbarAtTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val width = with(density) { maxWidth.roundToPx() }
        val height = with(density) { maxHeight.roundToPx() }
        for (vertical in listOf(true, false)) {
            val geometry = ScrollGeometry(page, viewport, contentHeight, vertical, width, height)
            if (toolbarOpen && !active) geometry.thumb(0f)?.let { SideBar(vertical, toolbarAtTop, it) }
            if (active) {
                val strip = stripRect(vertical, width, height, density.density, toolbarAtTop)
                val stripLength = if (vertical) strip.height else strip.width
                val thumb = geometry.thumb(with(density) { MIN_THUMB.toPx() } / stripLength, onSheetAlways = true)
                if (thumb != null) {
                    Strip(vertical, strip, thumb, actions, viewport.zoom, onHoldChange)
                }
            }
        }
    }
}

@Composable
private fun SideBar(vertical: Boolean, toolbarAtTop: Boolean, thumb: Thumb) {
    val edge = when {
        vertical -> Alignment.TopEnd
        toolbarAtTop -> Alignment.BottomStart
        else -> Alignment.TopStart
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val length = if (vertical) maxHeight else maxWidth
        Box(
            Modifier
                .align(edge)
                .alongAxis(vertical, length * thumb.range.start, length * thumb.size, SIDE_BAR)
                .background(Color.Black)
        )
    }
}

@Composable
private fun Strip(
    vertical: Boolean,
    strip: IntRect,
    thumb: Thumb,
    actions: GestureActions,
    zoom: Float,
    onHoldChange: (Boolean) -> Unit,
) {
    val density = LocalDensity.current
    val hitPad = with(density) { ((FINGER_HIT - STRIP) / 2).roundToPx() }
    val hit = IntRect(
        strip.left - hitPad, strip.top - hitPad, strip.right + hitPad, strip.bottom + hitPad
    )
    val stripLength = (if (vertical) strip.height else strip.width).toFloat()
    val currentThumb by rememberUpdatedState(thumb)
    val currentZoom by rememberUpdatedState(zoom)
    val currentHold by rememberUpdatedState(onHoldChange)

    Box(
        Modifier
            .offset { IntOffset(hit.left, hit.top) }
            .size(with(density) { hit.width.toDp() }, with(density) { hit.height.toDp() })
            .stripScroll(
                vertical, hitPad.toFloat(), stripLength, { currentThumb }, { currentZoom },
                { currentHold(it) }, actions,
            )
    ) {
        val stripLengthDp = with(density) { stripLength.toDp() }
        Box(
            Modifier
                .align(Alignment.Center)
                .alongAxis(vertical, 0.dp, stripLengthDp, STRIP)
                .clip(ROUND)
                .background(Color.White)
        ) {
            Box(
                Modifier.alongAxis(
                    vertical, stripLengthDp * thumb.range.start, stripLengthDp * thumb.size, STRIP
                ).clip(ROUND).background(Color.Black)
            )
            Box(Modifier.matchParentSize().border(1.dp, Color.Black, ROUND))
        }
    }
}

/**
 * Scrolls the page with a drag along the strip, [pad] in from each side of the hit area, or a tap
 * off the [thumb]: by a finger anywhere in the hit area, by the pen only on the strip.
 */
private fun Modifier.stripScroll(
    vertical: Boolean,
    pad: Float,
    stripLength: Float,
    thumb: () -> Thumb,
    zoom: () -> Float,
    onHoldChange: (Boolean) -> Unit,
    actions: GestureActions,
) = pointerInput(vertical, pad, stripLength) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        val p = down.position
        val onStrip = p.x in pad..size.width - pad && p.y in pad..size.height - pad
        if (down.type != PointerType.Touch && !onStrip) return@awaitEachGesture
        down.consume()
        holdIndicator(vertical, actions, onHoldChange) { scroll ->
            val tapped = dragPastSlop(down.id, vertical) {
                scroll.pan(it * thumb().panPerPx(zoom(), stripLength))
            }
            if (!tapped) return@holdIndicator
            val at = ((axis(vertical, p) - pad) / stripLength).coerceIn(0f, 1f)
            thumb().tapScroll(at)?.let { scroll.jump(it * zoom()) }
        }
    }
}

/**
 * Passes [onMove] each move of pointer [id] along the axis once it has gone past the touch slop.
 * True when it lifts without having gone past it.
 */
private suspend fun AwaitPointerEventScope.dragPastSlop(
    id: PointerId,
    vertical: Boolean,
    onMove: (Float) -> Unit,
): Boolean {
    var pending = 0f
    var dragging = false
    while (true) {
        val change = awaitPointerEvent().changes.firstOrNull { it.id == id } ?: return false
        if (!change.pressed) return !dragging
        pending += axis(vertical, change.positionChange())
        change.consume()
        dragging = dragging || abs(pending) >= viewConfiguration.touchSlop
        if (dragging) {
            onMove(pending)
            pending = 0f
        }
    }
}

private fun Modifier.alongAxis(vertical: Boolean, start: Dp, length: Dp, thickness: Dp) =
    if (vertical) offset(y = start).height(length).width(thickness)
    else offset(x = start).width(length).height(thickness)

/**
 * The strip's rect in view pixels: [STRIP_LENGTH] of the screen, centred, [SIDE_STRIP_INSET] in
 * from the right edge, or, horizontally, [STRIP_INSET] from the edge away from the toolbar.
 */
fun stripRect(vertical: Boolean, width: Int, height: Int, density: Float, toolbarAtTop: Boolean): IntRect {
    val inset = ((if (vertical) SIDE_STRIP_INSET else STRIP_INSET).value * density).roundToInt()
    val thickness = (STRIP.value * density).roundToInt()
    return if (vertical) {
        val margin = (height * (1 - STRIP_LENGTH) / 2).roundToInt()
        IntRect(width - inset - thickness, margin, width - inset, height - margin)
    } else {
        val margin = (width * (1 - STRIP_LENGTH) / 2).roundToInt()
        val top = if (toolbarAtTop) height - inset - thickness else inset
        IntRect(margin, top, width - margin, top + thickness)
    }
}

/** The strips' rects in view pixels, for those the page can scroll along. */
fun scrollStripRects(page: PageView, width: Int, height: Int, density: Float): List<IntRect> {
    val toolbarAtTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
    return listOf(true, false).filter {
        ScrollGeometry(page, page.viewport.value, page.contentHeight.value, it, width, height)
            .thumb(0f, onSheetAlways = true) != null
    }.map { stripRect(it, width, height, density, toolbarAtTop) }
}

/**
 * [range] as fractions of the track; the page moves [pagePerFraction] page units per track. The view
 * is at [scroll], and a tap moves it within [tapScrollRange], so it stays on the page.
 */
private class Thumb(
    val range: ClosedFloatingPointRange<Float>,
    val pagePerFraction: Float,
    val scroll: Float,
    val tapScrollRange: ClosedFloatingPointRange<Float>,
) {
    val size get() = range.endInclusive - range.start

    /** Page units a drag of one pixel along a track [trackPx] long scrolls, at [zoom]. */
    fun panPerPx(zoom: Float, trackPx: Float) = -pagePerFraction * zoom / trackPx

    /**
     * Page units a tap at [at] along the track scrolls, to bring the thumb's centre there; null on
     * the thumb.
     */
    fun tapScroll(at: Float): Float? {
        if (at in range) return null
        val center = (range.start + range.endInclusive) / 2
        return scroll - (scroll + (at - center) * pagePerFraction).coerceIn(tapScrollRange)
    }
}

/**
 * The part of the page the view shows along one axis: of the sheet, or, without one or vertically
 * on an endless sheet, of the content ([PageView.contentHeight] vertically, [PageView.viewWidth]
 * horizontally).
 */
private class ScrollGeometry(
    page: PageView,
    viewport: PageViewport,
    contentHeight: Int,
    vertical: Boolean,
    viewWidth: Int,
    viewHeight: Int,
) {
    private val sheetLength =
        page.sheet?.let { if (!vertical) it.width else if (it.isEndless) null else it.height }
    private val scroll = if (vertical) viewport.scroll.y else viewport.scroll.x
    private val visible = (if (vertical) viewHeight else viewWidth) / viewport.zoom
    private val end = sheetLength?.toFloat() ?: (if (vertical) contentHeight else page.viewWidth).toFloat()
    private val length = if (sheetLength != null) end else max(end, scroll + visible)

    /**
     * Null when the view shows all of it, except on a sheet with [onSheetAlways], where it then fills
     * the track. Never shorter than [minSize], stretching the mapping; cut where the view reaches
     * past the page's ends.
     */
    fun thumb(minSize: Float, onSheetAlways: Boolean = false): Thumb? {
        val keep = onSheetAlways && sheetLength != null
        if (!keep && scroll <= 0f && scroll + visible >= length) return null
        val start = scroll / length
        val size = visible / length
        val stretch = if (size >= minSize || minSize >= 1f) 1f else (1f - size) / (1f - minSize)
        val from = start / stretch
        val to = from + if (stretch == 1f) size else minSize
        return Thumb(
            from.coerceIn(0f, 1f)..to.coerceIn(0f, 1f), length * stretch,
            scroll, 0f..(end - visible).coerceAtLeast(0f),
        )
    }
}
