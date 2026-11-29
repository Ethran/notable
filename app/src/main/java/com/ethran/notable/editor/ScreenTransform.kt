package com.ethran.notable.editor

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs

/** Bounds the zoom is kept within. */
const val MIN_ZOOM = 0.1f
const val MAX_ZOOM = 10.0f

/**
 * A zoom that ends within this ratio of the fit's zoom or of 100% snaps to it. Small, so a small
 * intentional pinch away from either is kept.
 */
const val ZOOM_SNAP_RATIO = 0.04f

/**
 * One input sample of a two-finger gesture, in screen pixels: the content moves by [pan], then zooms
 * by [scaleFactor] about [zoomPivotPx], the page point there staying there.
 */
data class ScreenTransform(
    val pan: Offset = Offset.Zero,
    val scaleFactor: Float = 1f,
    val zoomPivotPx: Offset = Offset.Zero,
)

/**
 * [viewport] after [transform], its zoom kept within [MIN_ZOOM] to [MAX_ZOOM]: at a limit the zoom
 * stops, the page point at the pivot still staying there.
 */
fun applyScreenTransform(viewport: PageViewport, transform: ScreenTransform): PageViewport {
    val panned = viewport.scroll - transform.pan / viewport.zoom
    val zoom = (viewport.zoom * transform.scaleFactor).coerceIn(MIN_ZOOM, MAX_ZOOM)
    val pivot = transform.zoomPivotPx
    return PageViewport(panned + pivot / viewport.zoom - pivot / zoom, zoom)
}

/** [zoom], snapped to [fitZoom] or to 100% if within [ZOOM_SNAP_RATIO] of it. */
fun snappedZoom(zoom: Float, fitZoom: Float): Float =
    listOf(fitZoom, 1f)
        .filter { abs(zoom / it - 1f) < ZOOM_SNAP_RATIO }
        .minByOrNull { abs(zoom / it - 1f) } ?: zoom
