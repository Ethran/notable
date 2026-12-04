package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.gestures.GESTURE_REFRESH_SETTLE_MS
import com.ethran.notable.gestures.GestureActions
import kotlin.math.max

private val THIN = 5.dp
private val WIDE = 24.dp

/** The shortest the bar gets while wide, so a long page still leaves something to drag. */
private val MIN_BAR = 72.dp

/** Vertical scroll indicator (right side). */
@Composable
fun ScrollIndicator(viewModel: EditorViewModel, page: PageView, actions: GestureActions) {
    Row(Modifier.fillMaxSize()) {
        Spacer(Modifier.weight(1f))
        IndicatorTrack(vertical = true, viewModel, page, actions)
    }
}

/** Horizontal scroll indicator, on the edge opposite the toolbar. */
@Composable
fun HorizontalScrollIndicator(viewModel: EditorViewModel, page: PageView, actions: GestureActions) {
    val atBottom = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
    Column(Modifier.fillMaxSize()) {
        if (atBottom) Spacer(Modifier.weight(1f))
        IndicatorTrack(vertical = false, viewModel, page, actions)
    }
}

/**
 * Shows the part of the sheet on the screen, or, on a page without one, the scroll of
 * [PageView.viewport] (vertically against [PageView.contentHeight], horizontally against
 * [PageView.viewWidth]). While [EditorViewModel.scrollIndicatorsActive] it is wide, and dragging
 * or tapping it scrolls.
 */
@Composable
private fun IndicatorTrack(
    vertical: Boolean,
    viewModel: EditorViewModel,
    page: PageView,
    actions: GestureActions,
) {
    val toolbarState by viewModel.toolbarState.collectAsStateWithLifecycle()
    val active by viewModel.scrollIndicatorsActive.collectAsStateWithLifecycle()
    val viewport by page.viewport.collectAsStateWithLifecycle()
    val contentHeight by page.contentHeight.collectAsStateWithLifecycle()
    if (!active && !toolbarState.isToolbarOpen) return

    val thickness = if (active) WIDE else THIN
    BoxWithConstraints(
        if (vertical) Modifier.width(thickness).fillMaxHeight()
        else Modifier.height(thickness).fillMaxWidth()
    ) {
        val trackDp = if (vertical) maxHeight else maxWidth
        val trackPx = with(LocalDensity.current) { trackDp.toPx() }
        val scroll = if (vertical) viewport.scroll.y else viewport.scroll.x
        val content = if (vertical) contentHeight else page.viewWidth
        // Without a sheet, an approximation: scroll + trackPx keeps the bar showing near the end.
        val total = max(content, scroll.toInt() + trackPx.toInt()).toFloat()
        val sheetLength = page.sheet?.let { if (vertical) it.height else it.width }
        val trueBar = barAlong(sheetLength, total, trackPx.toInt(), scroll, viewport.zoom)
            ?: return@BoxWithConstraints
        val minBar = if (active) with(LocalDensity.current) { MIN_BAR.toPx() } / trackPx else 0f
        val trueSize = trueBar.endInclusive - trueBar.start
        // Too short, it is drawn at minBar, its start spread over the rest of the track; the
        // page then moves [stretch] times farther per length the bar moves.
        val short = trueSize < minBar && minBar < 1f
        val stretch = if (short) (1f - trueSize) / (1f - minBar) else 1f
        val bar = if (!short) trueBar
        else (trueBar.start / stretch).let { it..it + minBar }

        // Screen pixels the content moves per pixel the bar moves.
        val panPerTrackPx by rememberUpdatedState(
            -(sheetLength?.toFloat() ?: total) * viewport.zoom / trackPx * stretch
        )
        val currentBar by rememberUpdatedState(bar)
        fun along(d: Float) = if (vertical) Offset(0f, d) else Offset(d, 0f)

        val input = if (!active) Modifier else Modifier
            .background(Color.White)
            .border(1.dp, Color.Black)
            .pointerInput(vertical) {
                detectTapGestures { p ->
                    val length = (if (vertical) size.height else size.width).toFloat()
                    val at = (if (vertical) p.y else p.x) / length
                    if (at in currentBar) return@detectTapGestures
                    val center = (currentBar.start + currentBar.endInclusive) / 2
                    actions.requestScroll(along((at - center) * length * panPerTrackPx))
                }
            }
            .pointerInput(vertical) {
                var token: Int? = null
                var refreshHandle: EpdRefreshArbiter.Handle? = null
                fun settle() {
                    token?.let(actions::settleTransform)
                    token = null
                    refreshHandle?.releaseAfterMillis(GESTURE_REFRESH_SETTLE_MS)
                    refreshHandle = null
                    viewModel.setScrollIndicatorHeld(false)
                }
                try {
                    detectDragGestures(
                        onDragStart = {
                            viewModel.setScrollIndicatorHeld(true)
                            refreshHandle = EpdRefreshArbiter.acquire("scroll-indicator")
                            token = actions.beginTransform()
                        },
                        onDragEnd = ::settle,
                        onDragCancel = ::settle,
                    ) { change, drag ->
                        change.consume()
                        val t = token ?: return@detectDragGestures
                        val d = if (vertical) drag.y else drag.x
                        actions.requestTransform(t, along(d * panPerTrackPx), 1f, Offset.Zero)
                    }
                } finally {
                    if (token != null) settle()
                }
            }

        Box(Modifier.fillMaxSize().then(input)) {
            val start = trackDp * bar.start
            val size = trackDp * (bar.endInclusive - bar.start)
            Box(
                (if (vertical) Modifier.fillMaxWidth().offset(y = start).height(size)
                else Modifier.fillMaxHeight().offset(x = start).width(size))
                    .background(Color.Black)
            )
        }
    }
}

/**
 * Which part of the page the view shows along one axis, as fractions of the track; null when it
 * shows all of it. On a page with a sheet [sheetLength] long, the part of the sheet on the screen,
 * from [scroll] over [viewLength] screen pixels at [zoom]; otherwise the view's [viewLength] from
 * [scroll] in [total].
 */
private fun barAlong(sheetLength: Int?, total: Float, viewLength: Int, scroll: Float, zoom: Float): ClosedFloatingPointRange<Float>? {
    val length = sheetLength?.toFloat() ?: total
    val from = if (sheetLength != null) scroll.coerceAtLeast(0f) else scroll
    val to = if (sheetLength != null) (scroll + viewLength / zoom).coerceAtMost(length) else scroll + viewLength
    if (from <= 0f && to >= length) return null
    return from / length..to / length
}
