package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.fittedToSheet
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.gestures.GESTURE_REFRESH_SETTLE_MS
import com.ethran.notable.gestures.GestureActions

private val THIN = 5.dp
private val HANDLE_THICKNESS = 36.dp
private val HANDLE_LENGTH = 72.dp

/** The handle's distance from the screen edge, out of the way of the system's edge gestures. */
private val HANDLE_INSET = 20.dp
private val SIDE_HANDLE_INSET = 36.dp
private val GAP = 8.dp

/**
 * The scroll indicators: vertical on the right, horizontal on the edge opposite the toolbar.
 * [active] is [EditorViewModel.scrollIndicatorsActive]. [onHoldChange] gets true when a finger
 * touches a handle and false when it lifts.
 */
@Composable
fun ScrollHandleIndicators(
    page: PageView,
    actions: GestureActions,
    active: Boolean,
    toolbarOpen: Boolean,
    onHoldChange: (Boolean) -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        IndicatorTrack(vertical = true, page, actions, active, toolbarOpen, onHoldChange)
        IndicatorTrack(vertical = false, page, actions, active, toolbarOpen, onHoldChange)
    }
}

/**
 * A thin bar on the screen edge showing the part of the sheet on the screen, or, on a page without
 * one, the scroll of [PageView.viewport] (vertically against [PageView.contentHeight],
 * horizontally against [PageView.viewWidth]). While [active] a small handle next to it can be
 * dragged with a finger to scroll.
 */
@Composable
private fun IndicatorTrack(
    vertical: Boolean,
    page: PageView,
    actions: GestureActions,
    active: Boolean,
    toolbarOpen: Boolean,
    onHoldChange: (Boolean) -> Unit,
) {
    val viewport by page.viewport.collectAsStateWithLifecycle()
    val contentHeight by page.contentHeight.collectAsStateWithLifecycle()
    val reach = remember(active, page.currentPageId) { Reach() }
    if (!active && !toolbarOpen) return
    val toolbarAtTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
    val edge = edgeOf(vertical, toolbarAtTop)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val trackDp = if (vertical) maxHeight else maxWidth
        val trackPx = with(LocalDensity.current) { trackDp.toPx() }
        val scroll = if (vertical) viewport.scroll.y else viewport.scroll.x
        // The view's length in page units.
        val visible = trackPx / viewport.zoom
        val sheetLength = sheetLengthAlong(page, vertical)
        // Without a sheet: the content's length, or more where the view reaches, or has reached
        // while [active], past its end.
        val content = if (vertical) contentHeight else page.viewWidth
        val total = sheetLength?.toFloat()
            ?: maxOf(content.toFloat(), scroll + visible, reach.end).also { reach.end = it }
        barAlong(sheetLength != null, total, visible, scroll)?.let {
            EdgeBar(vertical, trackDp, it, Modifier.align(edge))
        }

        // Without a sheet the page has no width beyond the view's, so a horizontal handle has
        // nowhere to go.
        if (!active || (!vertical && sheetLength == null)) return@BoxWithConstraints
        val scale = handleScale(sheetLength != null, total, visible, scroll, viewport.zoom)
            ?: return@BoxWithConstraints
        val (startPad, endPad) = handlePads(vertical, toolbarAtTop, toolbarOpen)
        ScrollHandle(
            vertical = vertical,
            scale = scale,
            startPad = startPad,
            range = trackDp - startPad - endPad - HANDLE_LENGTH,
            inset = insetFrom(vertical, edge),
            onHoldChange = onHoldChange,
            actions = actions,
            modifier = Modifier.align(edge),
        )
    }
}

/** The vertical indicator is on the right, the horizontal one on the edge opposite the toolbar. */
private fun edgeOf(vertical: Boolean, toolbarAtTop: Boolean) = when {
    vertical -> Alignment.TopEnd
    toolbarAtTop -> Alignment.BottomStart
    else -> Alignment.TopStart
}

/**
 * The sheet's length along the indicator's axis; null on a page without one, and vertically on an
 * endless sheet, which is measured like a page without a sheet.
 */
private fun sheetLengthAlong(page: PageView, vertical: Boolean) =
    page.sheet?.let { if (!vertical) it.width else if (it.isEndless) null else it.height }

/** The handle's offset across its track: [insetOf] in from [edge]. */
private fun insetFrom(vertical: Boolean, edge: Alignment) =
    if (edge == Alignment.TopStart) insetOf(vertical) else -insetOf(vertical)

private fun insetOf(vertical: Boolean) = if (vertical) SIDE_HANDLE_INSET else HANDLE_INSET

/**
 * The room a handle leaves at the start and the end of its track: clear of the open toolbar on
 * one end, and of the other handle on the other.
 */
private fun handlePads(vertical: Boolean, toolbarAtTop: Boolean, toolbarOpen: Boolean): Pair<Dp, Dp> {
    val corner = insetOf(!vertical) + HANDLE_THICKNESS + GAP
    val toolbarEnd = if (toolbarOpen) TOOLBAR_HEIGHT + GAP else GAP
    return when {
        !vertical -> GAP to corner
        toolbarAtTop -> toolbarEnd to corner
        else -> corner to toolbarEnd
    }
}

/** The part of the track [bar] covers, drawn black on a [THIN] strip [trackDp] long. */
@Composable
private fun EdgeBar(
    vertical: Boolean,
    trackDp: Dp,
    bar: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier.then(
            if (vertical) Modifier.width(THIN).fillMaxHeight()
            else Modifier.height(THIN).fillMaxWidth()
        )
    ) {
        val start = trackDp * bar.start
        val size = trackDp * (bar.endInclusive - bar.start)
        Box(
            (if (vertical) Modifier.fillMaxWidth().offset(y = start).height(size)
            else Modifier.fillMaxHeight().offset(x = start).width(size))
                .background(Color.Black)
        )
    }
}

/**
 * A white pill with a black outline and an arrow toward each end, [inset] off the edge and [range]
 * free to move from [startPad], at [HandleScale.progress] along it. Dragged across its range, it
 * scrolls [HandleScale.spanPx] screen pixels.
 */
@Composable
private fun ScrollHandle(
    vertical: Boolean,
    scale: HandleScale,
    startPad: Dp,
    range: Dp,
    inset: Dp,
    onHoldChange: (Boolean) -> Unit,
    actions: GestureActions,
    modifier: Modifier = Modifier,
) {
    if (range <= 0.dp) return
    val rangePx by rememberUpdatedState(with(LocalDensity.current) { range.toPx() })
    val currentScale by rememberUpdatedState(scale)
    // While dragged, it follows the finger: the page, and so [scale], catch up only once drawn.
    var dragProgress by remember { mutableStateOf<Float?>(null) }
    val along = startPad + range * (dragProgress ?: scale.progress)
    val origin = remember { HandleOrigin() }
    val shape = RoundedCornerShape(HANDLE_THICKNESS / 2)
    Box(
        modifier
            .offset(x = if (vertical) inset else along, y = if (vertical) along else inset)
            .size(
                width = if (vertical) HANDLE_THICKNESS else HANDLE_LENGTH,
                height = if (vertical) HANDLE_LENGTH else HANDLE_THICKNESS,
            )
            .onGloballyPositioned { origin.inRoot = it.positionInRoot() }
            .dragToScroll(vertical, origin, { currentScale }, { rangePx }, onHoldChange, actions) {
                dragProgress = it
            }
            .background(Color.White, shape)
            .border(1.5.dp, Color.Black, shape)
            .drawWithCache {
                val arrows = arrows(vertical)
                onDrawBehind { arrows.forEach { drawPath(it, Color.Black) } }
            }
    )
}

/**
 * Moves the handle with a finger, from where it was touched, between the ends of its range
 * ([rangePx] long), and scrolls the page to match ([scale] at the touch). Tells [onDrag] where the
 * handle is, and null when the finger lifts. The handle is held from the first touch, so the
 * timeout can't take it away mid-gesture.
 */
private fun Modifier.dragToScroll(
    vertical: Boolean,
    origin: HandleOrigin,
    scale: () -> HandleScale,
    rangePx: () -> Float,
    onHoldChange: (Boolean) -> Unit,
    actions: GestureActions,
    onDrag: (Float?) -> Unit,
) = pointerInput(vertical) {
    fun axis(o: Offset) = if (vertical) o.y else o.x
    awaitEachGesture {
        val down = awaitFirstDown()
        // Fingers only: the pen still draws here.
        if (down.type != PointerType.Touch) return@awaitEachGesture
        down.consume()
        onHoldChange(true)
        val start = scale()
        var progress = start.progress
        var token: Int? = null
        var refreshHandle: EpdRefreshArbiter.Handle? = null
        // The handle moves as the page scrolls, so the finger is followed in root coordinates.
        val from = origin.inRoot + down.position
        try {
            drag(down.id) { change ->
                change.consume()
                val moved = axis(origin.inRoot + change.position - from) / rangePx()
                val to = (start.progress + moved).coerceIn(0f, 1f)
                val pan = -(to - progress) * start.spanPx
                progress = to
                if (pan == 0f) return@drag
                onDrag(to)
                val t = token ?: actions.beginTransform().also {
                    token = it
                    refreshHandle = EpdRefreshArbiter.acquire("scroll-indicator")
                }
                actions.requestTransform(t, if (vertical) Offset(0f, pan) else Offset(pan, 0f), 1f, Offset.Zero)
            }
        } finally {
            token?.let(actions::settleTransform)
            refreshHandle?.releaseAfterMillis(GESTURE_REFRESH_SETTLE_MS)
            onDrag(null)
            onHoldChange(false)
        }
    }
}

/** Where a handle is along its range, from 0 to 1, and how many screen pixels its whole range scrolls. */
private data class HandleScale(val progress: Float, val spanPx: Float)

/**
 * The handle's [HandleScale] for a view [visible] page units long at [scroll] and [zoom]. On a
 * sheet [total] long the view's centre goes from one end of the sheet to the other
 * ([fittedToSheet]); without one the view's start goes from 0 to where its end meets [total].
 * Null when there is nothing to scroll.
 */
private fun handleScale(onSheet: Boolean, total: Float, visible: Float, scroll: Float, zoom: Float): HandleScale? {
    val span = if (onSheet) total else total - visible
    if (span <= 0f) return null
    val at = if (onSheet) scroll + visible / 2 else scroll
    return HandleScale((at / span).coerceIn(0f, 1f), span * zoom)
}

/**
 * The furthest end of the page the view has reached while the indicators are active, so the handle
 * keeps its scale when the view comes back within the content.
 */
private class Reach {
    var end = 0f
}

/** Where the handle is on the screen, updated on each layout; read by its drag. */
private class HandleOrigin {
    var inRoot = Offset.Zero
}

/** An arrow toward each end of the handle. */
private fun CacheDrawScope.arrows(vertical: Boolean): List<Path> {
    val length = if (vertical) size.height else size.width
    val middle = (if (vertical) size.width else size.height) / 2
    val half = 6.dp.toPx()
    val tip = 12.dp.toPx()
    val base = tip + 6.dp.toPx()
    fun point(a: Float, c: Float) = if (vertical) Offset(c, a) else Offset(a, c)
    return listOf(tip to base, length - tip to length - base).map { (tipAt, baseAt) ->
        Path().apply {
            point(tipAt, middle).let { moveTo(it.x, it.y) }
            point(baseAt, middle - half).let { lineTo(it.x, it.y) }
            point(baseAt, middle + half).let { lineTo(it.x, it.y) }
            close()
        }
    }
}

/**
 * Which part of the page a view [visible] page units long at [scroll] shows, as fractions of
 * [total]; null when it shows all of it. On a sheet ([onSheet]) the part of the sheet on the screen.
 */
private fun barAlong(onSheet: Boolean, total: Float, visible: Float, scroll: Float): ClosedFloatingPointRange<Float>? {
    val from = if (onSheet) scroll.coerceAtLeast(0f) else scroll
    val to = if (onSheet) (scroll + visible).coerceAtMost(total) else scroll + visible
    if (from <= 0f && to >= total) return null
    return from / total..to / total
}
