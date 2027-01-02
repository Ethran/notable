package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.ui.graphics.toAndroidRect
import androidx.compose.ui.graphics.toComposeIntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.R
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.FirstPaint
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.largestContentBounds
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

// A page that was added is asked for within this, and is shown by that alone.
private val CHANGES_DELAY = 300.milliseconds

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

    /**
     * The strip to show [pageId] in, or null if it is shown by itself: the one shown, if it has the page, as it follows its
     * notebook ([changes]). Any other is read from the database.
     */
    suspend fun stripFor(pageId: String): NotebookStrip? = when {
        !GlobalAppSettings.current.verticalNotebooks -> null
        else -> strip?.takeIf { pageId in it } ?: NotebookStrip.of(pageId, appRepository)
    }

    /**
     * What the notebook shown makes by now, after changes to it or its pages, which often come several at a time. Null if
     * that is no strip any more.
     */
    @OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
    val changes: Flow<NotebookStrip?> = shown.map { it?.notebookId }.distinctUntilChanged().flatMapLatest { notebookId ->
        if (notebookId == null) emptyFlow() else NotebookStrip.changes(notebookId, appRepository).debounce(CHANGES_DELAY)
    }

    /** The pages drawn with what is on them, themselves or as their previews. Of the others only the paper shows. */
    val pageIdsWithContent: Set<String> @MainThread get() = nearby.loadedPageIds + nearby.previews.keys

    /**
     * The message that says why the strip's pages can't be changed now, or null if they can be, or if none is shown. Tools look
     * at every page in view and those next to them, whose ink may run over: all of them have to be loaded.
     */
    @get:StringRes
    val readOnlyReason: Int?
        @MainThread get() {
            val needed = view?.pagesToDraw() ?: return null
            return when {
                needed.size > MAX_PAGES -> R.string.zoom_in_to_edit
                nearby.loadedPageIds.containsAll(needed.map { it.pageId }) -> null
                else -> R.string.page_still_loading
            }
        }

    /** Where a view of [size], with [fit] in force, shows [next]: at page [pageId], or, if that is null, where it is now. */
    @MainThread
    fun viewOn(next: NotebookStrip, pageId: String?, fit: FitMode, size: IntSize): StripViewport {
        val now = view?.takeIf { strip?.notebookId == next.notebookId }
        return when {
            now == null -> next.viewOpenedAt(pageId ?: next.layout.pages.first().pageId, fit, size)
            pageId == null -> next.viewStayingAt(now)
            else -> next.viewTurnedTo(pageId, now)
        }
    }

    /**
     * Before [strip] is shown as [view]: checks the backgrounds of the pages there, and returns the previews of those whose
     * ink isn't ready, to show them at once and not blank first.
     */
    suspend fun prepareToShow(strip: NotebookStrip, view: StripViewport): Map<String, Bitmap> = withContext(Dispatchers.IO) {
        val visible = view.visiblePages().map { it.pageId }
        visible.forEach(reader::checkBackground)
        visible.filterNot { reader.isReady(it, view) }.take(MAX_PAGES)
            .map { pageId -> async { reader.readPreview(strip.page(pageId))?.let { pageId to it } } }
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
