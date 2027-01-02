package com.ethran.notable.editor

import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

// Two zooms within this of each other are the same zoom: a fitted zoom is a division.
private const val ZOOM_APPROX_EPSILON = 0.01f

// How far, in page pixels, a view may be from framing its sheet and still count as framed.
private const val FRAMED_SLACK_PX = 0.5f

/** What the toolbar shows of a [PageView]: the page's [sheet], the [fit] in force, and whether the view [isOffFit]. */
data class ViewFit(val sheet: SheetSize?, val fit: FitMode, val isOffFit: Boolean)

/**
 * Where a view is on the page it shows: its [viewport], and what that goes by, the page's sheet, the view's [size] and
 * the fit in force. It knows nothing of the page's content or of what is drawn. Its [PageView] moves it, on the main
 * thread; it can be read from any.
 *
 * @param openPage the page shown.
 */
internal class ViewportController(private val openPage: StateFlow<OpenPage>, viewWidth: Int, viewHeight: Int) {
    private val sizeFlow = MutableStateFlow(IntSize(viewWidth, viewHeight))
    val size: IntSize get() = sizeFlow.value

    private val viewportFlow = MutableStateFlow(PageViewport())
    val viewport: StateFlow<PageViewport> = viewportFlow.asStateFlow()

    // The fit in force follows the view, not the page: it is read when the view is made, resized, or given another
    // fit ([applySavedFit]).
    private val fitFlow = MutableStateFlow(savedFit())

    // Pages this view has shown and left, with the viewport they had. Read off the main thread too, as a page is
    // prepared.
    private val leftPages = ConcurrentHashMap<String, LeftViewport>()

    private val sheet: SheetSize? get() = openPage.value.sheet

    /** Whether this view is wider than tall, read from its own size rather than the device's. */
    val isLandscape: Boolean get() = size.width > size.height

    /* ---------------- pages ---------------- */

    /** The viewport [page] opens at in this view: the one it was left at, or else its saved scroll at the fit. */
    fun openingViewport(page: OpenPage): PageViewport = openingViewport(
        left = leftPages[page.pageId],
        saved = Offset((page.record?.positionX ?: 0).toFloat(), (page.record?.positionY ?: 0).toFloat()),
        zoom = fitZoomFor(fitFlow.value, page.sheet, size.width),
        sheet = page.sheet,
        viewWidth = size.width,
        viewHeight = size.height,
    )

    /** Page [pageId] is shown at [viewport] from now on. */
    @MainThread
    fun show(pageId: String, viewport: PageViewport) {
        leftPages.remove(pageId)
        viewportFlow.value = viewport
    }

    /** Page [pageId], shown until now, comes back at the viewport it has. */
    @MainThread
    fun leave(pageId: String) {
        leftPages[pageId] = LeftViewport(viewport.value, size.width, size.height)
    }

    /* ---------------- moves ---------------- */

    /** Moves the view to [target], kept [withinLimits]. Returns where that is. */
    @MainThread
    fun moveTo(target: PageViewport): PageViewport = withinLimits(target).also { viewportFlow.value = it }

    /** [target], or the nearest to it that panning and zooming may reach. */
    fun withinLimits(target: PageViewport): PageViewport = fittedToSheet(target, sheet, size.width, size.height)

    /** [start] after [samples], each applied, then fitted to the sheet, in the order the fingers made them. */
    fun afterSamples(start: PageViewport, samples: List<ScreenTransform>): PageViewport =
        samples.fold(start) { viewport, sample -> withinLimits(applyScreenTransform(viewport, sample)) }

    /**
     * Where a transform ends whose last [samples] move the view from [start]: a zoom close to the fit's or to 100%
     * snaps to it about [snapPivotPx] (null: no snap).
     */
    fun settled(start: PageViewport, samples: List<ScreenTransform>, snapPivotPx: Offset?): PageViewport {
        val moved = afterSamples(start, samples)
        val zoom = if (snapPivotPx != null) snappedZoom(moved.zoom, fitZoom) else moved.zoom
        if (snapPivotPx == null || zoom == moved.zoom) return moved
        val snap = ScreenTransform(scaleFactor = zoom / moved.zoom, zoomPivotPx = snapPivotPx)
        // The snapped zoom exactly, not as rounded through the factor.
        return applyScreenTransform(moved, snap).copy(zoom = zoom)
    }

    // The part of a scroll step under a screen pixel, carried to the next step. Under half a pixel,
    // whatever is left over from another transform or page only nudges a later step.
    private var scrollRemainder = Offset.Zero

    /**
     * A scroll from [start] towards [target], at the same zoom, by whole screen pixels, as the screen moves; the rest
     * of it is carried to the next. Null if that is not a pixel yet.
     */
    @MainThread
    fun wholePixelStep(start: PageViewport, target: PageViewport): PageViewport? {
        val wanted = (target.scroll - start.scroll) * start.zoom + scrollRemainder
        val whole = Offset(wanted.x.roundToInt().toFloat(), wanted.y.roundToInt().toFloat())
        scrollRemainder = wanted - whole
        return if (whole == Offset.Zero) null else PageViewport(start.scroll + whole / start.zoom, start.zoom)
    }

    /* ---------------- size and fit ---------------- */

    /**
     * The view has another size, and with it the fit for that: a zoom chosen at the old size does not suit the new one,
     * which can be the other way round. The viewport stays until the view is moved ([atFit]).
     */
    @MainThread
    fun resize(width: Int, height: Int) {
        sizeFlow.value = IntSize(width, height)
        applySavedFit()
    }

    /** Puts this device's fit for the view's orientation, as saved now, in force. */
    @MainThread
    fun applySavedFit() {
        fitFlow.value = savedFit()
    }

    private fun savedFit(): FitMode = GlobalAppSettings.current.fitFor(isLandscape)

    /** The zoom the fit in force gives the shown page in this view. */
    private val fitZoom: Float
        get() = fitZoomFor(fitFlow.value, sheet, size.width)

    /** The viewport near [scroll] at the fit in force, framing the sheet. */
    fun atFit(scroll: Offset): PageViewport =
        framedOnSheet(PageViewport(scroll, fitZoom), sheet, size.width, size.height)

    /** The shown page's sheet, the fit in force, and whether the view is off it, as they change. */
    val viewFit: Flow<ViewFit> = combine(openPage, fitFlow, viewportFlow, sizeFlow) { page, fit, viewport, size ->
        ViewFit(page.sheet, fit, isOffFit = isOffFit(viewport, page.sheet, fit, size))
    }.distinctUntilChanged()

    /**
     * Whether [viewport] is away from where [fit] puts a page with [sheet] in a view of [size]: at
     * another zoom, or, panned, no longer framing the sheet ([framedOnSheet]).
     */
    private fun isOffFit(viewport: PageViewport, sheet: SheetSize?, fit: FitMode, size: IntSize): Boolean {
        val framed = framedOnSheet(viewport, sheet, size.width, size.height).scroll
        return abs(viewport.zoom - fitZoomFor(fit, sheet, size.width)) > ZOOM_APPROX_EPSILON ||
            (viewport.scroll - framed).getDistance() > FRAMED_SLACK_PX
    }

    /* ---------------- areas ---------------- */

    /** The part of the page that the view shows at [viewport], in page coordinates. */
    fun areaInView(viewport: PageViewport): Rect = viewport.toPage(Rect(0, 0, size.width, size.height))

    /** Where the shown page's sheet lies on the screen at [viewport]; the whole view for an infinite page. */
    fun sheetArea(viewport: PageViewport): IntRect = sheetAreaFor(sheet, viewport, size.width, size.height)

    /** Whether [area] of the screen is all of the view. */
    fun fillsView(area: IntRect): Boolean = area == wholeView(size)

    /** Whether the pen writes, and the page's content shows, on the strips around a sheet too. */
    val writeBesideSheet: Boolean
        get() = GlobalAppSettings.current.writeBesideSheet

    /** Where the pen writes on the screen now: the sheet's area, or the whole view ([writeBesideSheet]). */
    val penArea: IntRect
        get() = penArea(sheet, viewport.value, size)

    /**
     * [penArea] each time it moves: with the viewport, or with the page shown, which may be at an equal viewport.
     */
    val penAreas: Flow<IntRect> = combine(openPage, viewportFlow, sizeFlow) { page, viewport, size ->
        penArea(page.sheet, viewport, size)
    }.distinctUntilChanged()

    private fun penArea(sheet: SheetSize?, viewport: PageViewport, size: IntSize): IntRect =
        if (writeBesideSheet) wholeView(size) else sheetAreaFor(sheet, viewport, size.width, size.height)

    private fun wholeView(size: IntSize) = IntRect(0, 0, size.width, size.height)
}
