package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.CacheDrawScope
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.ui.toolbar.TOOLBAR_HEIGHT
import com.ethran.notable.gestures.GestureActions

private val HANDLE_THICKNESS = 36.dp
private val HANDLE_LENGTH = 72.dp

/** How far beyond its picture a handle can be touched, toward the page and along its track. */
private val TOUCH_MARGIN = 24.dp

/** The touch area is rounded, roughly like the picture. */
private val TOUCH_SHAPE = RoundedCornerShape(HANDLE_THICKNESS)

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
 * one, the scroll of [PageView.restingViewport] (vertically against [PageView.contentHeight],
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
    val viewport by page.restingViewport.collectAsStateWithLifecycle()
    val contentHeight by page.contentHeight.collectAsStateWithLifecycle()
    val reach = remember(active, page.currentPageId) { Reach() }
    var held by remember { mutableStateOf(false) }
    if (!active && !toolbarOpen) return
    val toolbarAtTop = toolbarAtTop()
    val edge = edgeOf(vertical, toolbarAtTop)

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val trackDp = if (vertical) maxHeight else maxWidth
        val geometry = with(LocalDensity.current) {
            scrollGeometry(
                page, viewport, contentHeight, vertical, maxWidth.roundToPx(), maxHeight.roundToPx(),
                reach.end,
            )
        }
        SideEffect { reach.end = geometry.length }
        geometry.thumb(0f)?.let { SideBar(vertical, toolbarAtTop, it) }

        // Without a sheet the page has no width beyond the view's, so a horizontal handle has
        // nowhere to go.
        if (!active || (!vertical && !geometry.onSheet)) return@BoxWithConstraints
        val scale = geometry.handle(held) ?: return@BoxWithConstraints
        val (startPad, endPad) = handlePads(vertical, toolbarAtTop, toolbarOpen)
        ScrollIndicatorRefreshEffect()
        ScrollHandle(
            vertical = vertical,
            scale = scale,
            startPad = startPad,
            range = trackDp - startPad - endPad - HANDLE_LENGTH,
            edge = edge,
            onHoldChange = {
                held = it
                onHoldChange(it)
            },
            actions = actions,
            modifier = Modifier.align(edge),
        )
    }
}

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

/**
 * A handle that scrolls the page with a finger: [HandleScale.spanPx] screen pixels when dragged
 * across its [range].
 */
@Composable
private fun ScrollHandle(
    vertical: Boolean,
    scale: HandleScale,
    startPad: Dp,
    range: Dp,
    edge: Alignment,
    onHoldChange: (Boolean) -> Unit,
    actions: GestureActions,
    modifier: Modifier = Modifier,
) {
    if (range <= 0.dp) return

    val rangePx by rememberUpdatedState(with(LocalDensity.current) { range.toPx() })
    val currentScale by rememberUpdatedState(scale)
    // While dragged, it follows the finger: the page, and so [scale], catch up only once drawn.
    var dragProgress by remember { mutableStateOf<Float?>(null) }
    val origin = remember { HandleOrigin() }
    HandleOnTrack(
        vertical = vertical,
        edge = edge,
        startPad = startPad,
        range = range,
        progress = dragProgress ?: scale.progress,
        modifier = modifier,
        touchModifier = Modifier
            .onGloballyPositioned { origin.inRoot = it.positionInRoot() }
            .dragToScroll(vertical, origin, { currentScale }, { rangePx }, onHoldChange, actions) {
                dragProgress = it
            },
    )
}

/**
 * How a handle looks and where it is: a white pill with a black outline and an arrow toward each
 * end, [insetOf] off the [edge] and [range] free to move from [startPad], at [progress] along it.
 * [touchModifier] covers its touch area ([touchPadding]).
 */
@Composable
private fun HandleOnTrack(
    vertical: Boolean,
    edge: Alignment,
    startPad: Dp,
    range: Dp,
    progress: Float,
    modifier: Modifier = Modifier,
    touchModifier: Modifier = Modifier,
) {
    val before = minOf(TOUCH_MARGIN, range * progress)
    val after = minOf(TOUCH_MARGIN, range * (1f - progress))
    val along = startPad + range * progress - before
    val shape = RoundedCornerShape(HANDLE_THICKNESS / 2)
    Box(
        modifier
            .offset(x = if (vertical) 0.dp else along, y = if (vertical) along else 0.dp)
            .clip(TOUCH_SHAPE) // touches outside it go to the page
            .then(touchModifier)
            .padding(touchPadding(edge, before, after))
            .size(
                width = if (vertical) HANDLE_THICKNESS else HANDLE_LENGTH,
                height = if (vertical) HANDLE_LENGTH else HANDLE_THICKNESS,
            )
            .background(Color.White, shape)
            .border(1.5.dp, Color.Black, shape)
            .drawWithCache {
                val arrows = arrows(vertical)
                onDrawBehind { arrows.forEach { drawPath(it, Color.Black) } }
            }
    )
}

/**
 * The touch area around a handle at [edge]: all the way to the screen edge, [TOUCH_MARGIN] toward
 * the page, and [before] and [after] it along its track, where they end with its range, so the
 * toolbar and the other handle stay free.
 */
private fun touchPadding(edge: Alignment, before: Dp, after: Dp) = when (edge) {
    Alignment.TopEnd ->
        PaddingValues(start = TOUCH_MARGIN, top = before, end = SIDE_HANDLE_INSET, bottom = after)
    Alignment.BottomStart ->
        PaddingValues(start = before, top = TOUCH_MARGIN, end = after, bottom = HANDLE_INSET)
    else ->
        PaddingValues(start = before, top = HANDLE_INSET, end = after, bottom = TOUCH_MARGIN)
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
    awaitEachGesture {
        val down = awaitFirstDown()
        // Fingers only: the pen still draws here.
        if (down.type != PointerType.Touch) return@awaitEachGesture
        down.consume()
        holdIndicator(vertical, actions, onHoldChange) { scroll ->
            val start = scale()
            var progress = start.progress
            // The handle moves as the page scrolls, so the finger is followed in root coordinates.
            val from = origin.inRoot + down.position
            try {
                drag(down.id) { change ->
                    change.consume()
                    val moved = axis(vertical, origin.inRoot + change.position - from) / rangePx()
                    val to = (start.progress + moved).coerceIn(0f, 1f)
                    val pan = -(to - progress) * start.spanPx
                    progress = to
                    if (pan == 0f) return@drag
                    onDrag(to)
                    scroll.pan(pan)
                }
            } finally {
                onDrag(null)
            }
        }
    }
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

@Preview(name = "Toolbar at the top", showBackground = true, widthDp = 500, heightDp = 600)
@Composable
private fun HandlesToolbarTopPreview() = HandlesPreview(toolbarAtTop = true)

@Preview(name = "Toolbar at the bottom", showBackground = true, widthDp = 500, heightDp = 600)
@Composable
private fun HandlesToolbarBottomPreview() = HandlesPreview(toolbarAtTop = false)

/** Both handles at the start, the middle and the end of their tracks, their touch areas in red. */
@Composable
private fun HandlesPreview(toolbarAtTop: Boolean) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        Box(
            Modifier
                .align(if (toolbarAtTop) Alignment.TopStart else Alignment.BottomStart)
                .fillMaxWidth()
                .height(TOOLBAR_HEIGHT)
                .border(1.dp, Color.Black)
        )
        for (vertical in listOf(true, false)) {
            val edge = edgeOf(vertical, toolbarAtTop)
            val (startPad, endPad) = handlePads(vertical, toolbarAtTop, toolbarOpen = true)
            val track = if (vertical) maxHeight else maxWidth
            for (progress in listOf(0f, 0.5f, 1f)) {
                HandleOnTrack(
                    vertical = vertical,
                    edge = edge,
                    startPad = startPad,
                    range = track - startPad - endPad - HANDLE_LENGTH,
                    progress = progress,
                    modifier = Modifier.align(edge),
                    touchModifier = Modifier.border(1.dp, Color.Red, TOUCH_SHAPE),
                )
            }
        }
    }
}
