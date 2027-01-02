package com.ethran.notable.editor

import androidx.annotation.MainThread
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.notebook.NotebookStrip
import com.ethran.notable.editor.notebook.StripViewport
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

// How far, in screen pixels, a view may be from framing its sheet and still count as framed: a strip lies on whole ones.
private const val FRAMED_SLACK_PX = 1f

/** What the toolbar shows of a [PageView]: the page's [sheet], the [fit] in force, and whether the view [isOffFit]. */
data class ViewFit(val sheet: SheetSize?, val fit: FitMode, val isOffFit: Boolean)

/**
 * Where a view is on the page it shows: its [viewport], and what that goes by, the [area] it moves over, its [size] and
 * the fit in force. It knows nothing of the page's content or of what is drawn. Its [PageView] moves it, on the main
 * thread; it can be read from any.
 *
 * @param openPage the page shown, or the one of the strip in focus: the viewport is in its coordinates.
 * @param strip the notebook's strip shown, or null for a page by itself.
 */
internal class ViewportController(
    private val openPage: StateFlow<OpenPage>, private val strip: StateFlow<NotebookStrip?>, viewWidth: Int, viewHeight: Int,
) {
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

    /**
     * What the view moves over and a fit frames, in the coordinates of the page shown: its sheet, or the whole strip
     * around it; null for an infinite page.
     */
    val area: IntRect? get() = areaOf(openPage.value, strip.value)

    // For a moment the two can be of different notebooks, as another one is being shown.
    private fun areaOf(page: OpenPage, strip: NotebookStrip?): IntRect? =
        strip?.layout?.run { get(page.pageId)?.let(::areaSeenFrom) } ?: page.sheet?.area

    /** The strip as this view shows it with the page in focus at [at], or null for a page by itself. */
    fun stripAt(at: PageViewport = viewport.value): StripViewport? =
        strip.value?.let { StripViewport(it.layout, it.placedPage(openPage.value.pageId), at, size) }

    /** Whether this view is wider than tall, read from its own size rather than the device's. */
    val isLandscape: Boolean get() = size.width > size.height

    /* ---------------- pages ---------------- */

    /** The viewport [page] opens at in this view, by itself: the one it was left at, or else its saved scroll at the fit. */
    fun openingViewport(page: OpenPage): PageViewport = openingViewport(
        left = leftPages[page.pageId],
        saved = page.savedScroll,
        zoom = fitZoomFor(fit, page.sheet?.area, size.width),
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

    /**
     * Moves the view to [target], kept [withinLimits]. Returns where that is. A strip is drawn at whole pixels of the
     * screen, and the view goes there with it, but not for a step of a zoom ([isDrawn] false): that can be smaller.
     */
    @MainThread
    fun moveTo(target: PageViewport, isDrawn: Boolean = true): PageViewport {
        val allowed = withinLimits(target)
        val next = if (isDrawn) stripAt(allowed)?.roundedToPixels() ?: allowed else allowed
        viewportFlow.value = next
        return next
    }

    /** [target], or the nearest to it that panning and zooming may reach. */
    fun withinLimits(target: PageViewport): PageViewport = fittedToArea(target, area, size.width, size.height)

    /** [start] after [samples], each applied, then kept [withinLimits], in the order the fingers made them. */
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

    /** The fit in force. */
    val fit: FitMode get() = fitFlow.value

    /** The zoom the fit in force gives in this view: to the shown page, or to the widest one of the strip. */
    private val fitZoom: Float
        get() = fitZoomFor(fit, area, size.width)

    /** The viewport near [scroll] at the fit in force, framing the [area]. */
    fun atFit(scroll: Offset): PageViewport =
        framedOnArea(PageViewport(scroll, fitZoom), area, size.width, size.height)

    /** The shown page's sheet, the fit in force, and whether the view is off it, as they change. */
    val viewFit: Flow<ViewFit> = combine(openPage, strip, fitFlow, viewportFlow, sizeFlow) { page, strip, fit, viewport, size ->
        ViewFit(page.sheet, fit, isOffFit = isOffFit(viewport, areaOf(page, strip), fit, size))
    }.distinctUntilChanged()

    /**
     * Whether [viewport] is away from where [fit] puts [area] in a view of [size]: at another zoom, or,
     * panned, no longer framing it ([framedOnArea]).
     */
    private fun isOffFit(viewport: PageViewport, area: IntRect?, fit: FitMode, size: IntSize): Boolean {
        val framed = framedOnArea(viewport, area, size.width, size.height).scroll
        return abs(viewport.zoom - fitZoomFor(fit, area, size.width)) > ZOOM_APPROX_EPSILON ||
            (viewport.scroll - framed).getDistance() * viewport.zoom > FRAMED_SLACK_PX
    }

    /* ---------------- areas ---------------- */

    /** Where the shown page's sheet, or the whole strip, lies on the screen now; the whole view for an infinite page. */
    val sheetArea: IntRect get() = areaOnView(area, viewport.value, size.width, size.height)

    /** Whether [area] of the screen is all of the view. */
    fun fillsView(area: IntRect): Boolean = area == wholeView(size)

    /** Whether the pen writes, and the page's content shows, on the strips around a sheet too. */
    val writeBesideSheet: Boolean
        get() = GlobalAppSettings.current.writeBesideSheet

    /**
     * Where the pen writes on the screen now: the sheet's area, or the whole view ([writeBesideSheet]), but never below the
     * last page of a strip, where the button to add one is.
     */
    val penArea: IntRect
        get() {
            if (!writeBesideSheet) return sheetArea
            val end = stripAt()?.end?.y ?: size.height
            return wholeView(size).copy(bottom = end.coerceIn(0, size.height))
        }

    private fun wholeView(size: IntSize) = IntRect(0, 0, size.width, size.height)
}
