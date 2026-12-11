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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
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
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.gestures.GESTURE_REFRESH_SETTLE_MS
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
    val panPerPx by rememberUpdatedState(-thumb.pagePerFraction * zoom / stripLength)
    val currentZoom by rememberUpdatedState(zoom)
    val currentHold by rememberUpdatedState(onHoldChange)
    fun along(d: Float) = if (vertical) Offset(0f, d) else Offset(d, 0f)
    fun axis(o: Offset) = if (vertical) o.y else o.x

    Box(
        Modifier
            .offset { IntOffset(hit.left, hit.top) }
            .size(with(density) { hit.width.toDp() }, with(density) { hit.height.toDp() })
            .pointerInput(vertical) {
                val pad = hitPad.toFloat()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val p = down.position
                    val onStrip = p.x in pad..size.width - pad && p.y in pad..size.height - pad
                    if (down.type != PointerType.Touch && !onStrip) return@awaitEachGesture
                    down.consume()
                    currentHold(true)
                    var token: Int? = null
                    var refresh: EpdRefreshArbiter.Handle? = null
                    try {
                        var pending = 0f
                        while (true) {
                            val change = awaitPointerEvent().changes
                                .firstOrNull { it.id == down.id } ?: break
                            if (!change.pressed) {
                                if (token == null) {
                                    val at = ((axis(p) - pad) / stripLength).coerceIn(0f, 1f)
                                    val th = currentThumb
                                    if (at !in th.range) {
                                        val center = (th.range.start + th.range.endInclusive) / 2
                                        val target = (th.scroll + (at - center) * th.pagePerFraction)
                                            .coerceIn(th.tapScrollRange)
                                        refresh = EpdRefreshArbiter.acquire("scroll-indicator-tap")
                                        actions.requestScroll(along((th.scroll - target) * currentZoom))
                                    }
                                }
                                break
                            }
                            pending += axis(change.positionChange())
                            change.consume()
                            if (token == null) {
                                if (abs(pending) < viewConfiguration.touchSlop) continue
                                refresh = EpdRefreshArbiter.acquire("scroll-indicator")
                                token = actions.beginTransform()
                            }
                            actions.requestTransform(token, along(pending * panPerPx), 1f, Offset.Zero)
                            pending = 0f
                        }
                    } finally {
                        token?.let(actions::settleTransform)
                        refresh?.releaseAfterMillis(GESTURE_REFRESH_SETTLE_MS)
                        currentHold(false)
                    }
                }
            }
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
