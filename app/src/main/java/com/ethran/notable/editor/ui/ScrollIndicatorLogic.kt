package com.ethran.notable.editor.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.fittedToSheet
import com.ethran.notable.editor.utils.EpdRefreshArbiter
import com.ethran.notable.gestures.GestureActions

internal fun along(vertical: Boolean, d: Float) = if (vertical) Offset(0f, d) else Offset(d, 0f)

internal fun axis(vertical: Boolean, o: Offset) = if (vertical) o.y else o.x

internal fun toolbarAtTop() = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top

/** The vertical indicator is on the right, the horizontal one on the edge opposite the toolbar. */
internal fun edgeOf(vertical: Boolean, toolbarAtTop: Boolean) = when {
    vertical -> Alignment.TopEnd
    toolbarAtTop -> Alignment.BottomStart
    else -> Alignment.TopStart
}

/**
 * [range] as fractions of the track; the page moves [pagePerFraction] page units per track. The view
 * is at [scroll], and a tap moves it within [tapScrollRange], so it stays on the page.
 */
internal class Thumb(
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

/** Where a handle is along its range, from 0 to 1, and how many screen pixels its whole range scrolls. */
internal data class HandleScale(val progress: Float, val spanPx: Float)

/**
 * The part of the page the view shows along one axis: of the sheet, or in a strip of all its pages
 * ([PageView.panArea]), or, without one, of the content
 * ([PageView.contentHeight] vertically, [PageView.viewWidth] horizontally), or more where the view
 * reaches past its end, or up to [reach].
 */
internal fun scrollGeometry(
    page: PageView,
    viewport: PageViewport,
    contentHeight: Int,
    vertical: Boolean,
    viewWidth: Int,
    viewHeight: Int,
    reach: Float = 0f,
): ScrollGeometry {
    val area = page.panArea
    val sheetLength = area?.let { if (vertical) it.height else it.width }
    // A strip starts above the page in focus, which the scroll is measured from.
    val start = area?.let { if (vertical) it.top else it.left } ?: 0
    return ScrollGeometry(
        end = (sheetLength ?: if (vertical) contentHeight else page.viewWidth).toFloat(),
        onSheet = sheetLength != null,
        scroll = (if (vertical) viewport.scroll.y else viewport.scroll.x) - start,
        zoom = viewport.zoom,
        visible = (if (vertical) viewHeight else viewWidth) / viewport.zoom,
        reach = reach,
    )
}

internal class ScrollGeometry(
    private val end: Float,
    val onSheet: Boolean,
    private val scroll: Float,
    private val zoom: Float,
    private val visible: Float,
    reach: Float = 0f,
) {
    val length = if (onSheet) end else maxOf(end, scroll + visible, reach)
    private val showsAll = scroll <= 0f && scroll + visible >= length

    /**
     * Null when the view shows all of it, unless [held] on a sheet, where it then fills the track.
     * Never shorter than [minSize], stretching the mapping; cut where the view reaches past the
     * page's ends.
     */
    fun thumb(minSize: Float, held: Boolean = false): Thumb? {
        if (showsAll && !(held && onSheet)) return null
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

    /**
     * On a sheet the view's centre goes from one end of the sheet to the other ([fittedToSheet]);
     * without one the view's start goes from 0 to where its end meets [length]. Null when the view
     * shows all of it, unless [held] on a sheet.
     */
    fun handle(held: Boolean): HandleScale? {
        if (showsAll && !(held && onSheet)) return null
        val span = if (onSheet) length else length - visible
        if (span <= 0f) return null
        val at = if (onSheet) scroll + visible / 2 else scroll
        return HandleScale((at / span).coerceIn(0f, 1f), span * zoom)
    }
}

/** Keep fast refresh between a page scroll and grabbing a visible strip or handle. */
@Composable
internal fun ScrollIndicatorRefreshEffect() {
    LifecycleResumeEffect(Unit) {
        val refresh = EpdRefreshArbiter.acquire("scroll-indicator")
        onPauseOrDispose { refresh.release() }
    }
}

/** The page scroll of one gesture on a scroll indicator, made through [actions]. */
internal class IndicatorScroll(private val vertical: Boolean, private val actions: GestureActions) {
    private var token: Int? = null

    /** Pans the page [d] screen pixels along the axis, in one transform for the whole gesture. */
    fun pan(d: Float) {
        val t = token ?: actions.beginTransform().also { token = it }
        actions.requestTransform(t, along(vertical, d), 1f, Offset.Zero)
    }

    /** Scrolls the page [d] screen pixels along the axis at once. */
    fun jump(d: Float) {
        actions.requestScroll(along(vertical, d))
    }

    fun end() {
        token?.let(actions::settleTransform)
    }
}

/**
 * Runs [gesture] with the indicators held: [onHoldChange] gets true before it and false after,
 * and the scroll it made is settled.
 */
internal suspend fun AwaitPointerEventScope.holdIndicator(
    vertical: Boolean,
    actions: GestureActions,
    onHoldChange: (Boolean) -> Unit,
    gesture: suspend AwaitPointerEventScope.(IndicatorScroll) -> Unit,
) {
    onHoldChange(true)
    val scroll = IndicatorScroll(vertical, actions)
    try {
        gesture(scroll)
    } finally {
        scroll.end()
        onHoldChange(false)
    }
}
