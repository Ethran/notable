package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.graphics.toAndroidRect
import androidx.compose.ui.graphics.toComposeIntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.FirstPaint
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.largestContentBounds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

// TODO: temporary, a page by itself should become a strip of one page. Then there is always a strip here, and one way to
//  show, load, hold and draw pages instead of two.
/**
 * The notebook that a view shows as one vertical strip, or none while it shows a page by itself ([strip] is null). It
 * keeps the pages near the view loaded ([NearbyPages]) and knows where a page change takes the view.
 *
 * @param contentPainter draws the view's ink. That of the loaded pages is prepared before they scroll into view.
 * @param onPageRead there is more to draw of a page on the screen or next to it: its preview, or its data. Main thread.
 */
internal class StripSession(
    scope: CoroutineScope,
    private val pageDataManager: PageDataManager,
    pageLeases: PageLeases,
    private val appRepository: AppRepository,
    firstPaint: FirstPaint,
    contentPainter: ContentPainter,
    onPageRead: (pageId: String) -> Unit,
) {
    private val shown = MutableStateFlow<NotebookStrip?>(null)

    /** The strip shown, or null. Changes on the main thread. */
    val strips: StateFlow<NotebookStrip?> = shown.asStateFlow()
    val strip: NotebookStrip? get() = shown.value

    // Where the view is on it. Written on the main thread, and read by the pages' loads.
    @Volatile
    private var view: StripViewport? = null

    private val reader = StripPageReader(
        pageDataManager, firstPaint, contentPainter,
        pageOf = { pageId -> strip?.takeIf { pageId in it }?.page(pageId) }, currentView = { view },
    )
    private val nearby = NearbyPages(scope, pageLeases, reader, onPageRead)

    /** The strip to show [pageId] in, or null if it is shown by itself. Reads the database. */
    suspend fun stripFor(pageId: String): NotebookStrip? =
        if (GlobalAppSettings.current.verticalNotebooks) NotebookStrip.of(pageId, appRepository) else null

    /** The pages drawn with what is on them, themselves or as their previews. Of the others only the paper shows. */
    val pageIdsWithContent: Set<String>
        @MainThread get() = if (strip == null) emptySet() else nearby.loadedPageIds + nearby.previews.keys

    /** Where a change to page [pageId] of [next] takes a view of [size], with [fit] in force. */
    @MainThread
    fun viewAfterChange(next: NotebookStrip, pageId: String, fit: FitMode, size: IntSize): StripViewport {
        val now = view?.takeIf { strip?.notebookId == next.notebookId }
        return if (now != null) next.viewTurnedTo(pageId, now) else next.viewOpenedAt(pageId, fit, size)
    }

    /**
     * Before [strip] is shown as [view]: checks the backgrounds of the pages there, and returns the previews of those whose
     * ink isn't ready, to show them at once and not blank first.
     */
    suspend fun prepareToShow(strip: NotebookStrip, view: StripViewport): Map<String, Bitmap> = withContext(Dispatchers.IO) {
        val shown = view.pagesToLoad(MAX_PAGES).filter(view::isOnScreen).map { it.pageId }
        shown.forEach(reader::checkBackground)
        shown.filterNot { reader.isReady(it, view) }
            .map { pageId -> async { reader.readPreview(strip.page(pageId), view.viewport.zoom)?.let { pageId to it } } }
            .awaitAll().filterNotNull().toMap()
    }

    /** The view shows [strip] from now on, as [firstView], and is going to stay there. [previews] are from [prepareToShow]. */
    @MainThread
    fun show(strip: NotebookStrip, firstView: StripViewport, previews: Map<String, Bitmap>) {
        shown.value = strip
        view = firstView
        nearby.show(firstView, scrolled = false, previews)
    }

    /** The view shows a page by itself from now on, or nothing: every page of the strip is let go. */
    @MainThread
    fun clear() {
        shown.value = null
        view = null
        nearby.clear()
    }

    /** The strip shown has moved to [newView]: has the pages there loaded ([NearbyPages.show]). */
    @MainThread
    fun onViewMoved(newView: StripViewport) {
        view = newView
        nearby.show(newView, scrolled = true)
    }

    /** The strip shown, to be drawn as [view] shows it. */
    @MainThread
    fun toDraw(view: StripViewport) = StripToDraw(checkNotNull(strip), view, nearby.loadedPageIds, nearby.previews)

    /** Where on the screen [view] shows something of the page [pageId]: its sheet, or ink running over from it. Null if it doesn't. */
    fun visibleAreaOf(pageId: String, view: StripViewport): Rect? {
        val page = view.layout[pageId] ?: return null
        val content = pageDataManager.getContent(pageId)
        val ink = content.takeUnless { it.isEmpty }?.let { view.viewportOf(page).toScreen(largestContentBounds(it)).toComposeIntRect() }
        return view.visibleAreaOf(page, ink)?.toAndroidRect()
    }
}
