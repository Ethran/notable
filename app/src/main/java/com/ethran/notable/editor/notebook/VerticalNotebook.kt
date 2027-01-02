package com.ethran.notable.editor.notebook

import android.graphics.Rect
import androidx.annotation.MainThread
import androidx.compose.ui.graphics.toAndroidRect
import androidx.compose.ui.graphics.toComposeIntRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.contentBounds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The notebook that a view shows as one vertical strip, or none while it shows a page by itself ([strip] is null). It
 * keeps the pages near the view loaded ([NearbyPages]) and knows where a page change takes the view.
 *
 * @param contentPainter draws the view's ink. That of the loaded pages is prepared before they scroll into view.
 * @param onPageLoaded a page on the screen or next to it has loaded, and has to be drawn. Main thread.
 */
internal class VerticalNotebook(
    scope: CoroutineScope,
    private val pageDataManager: PageDataManager,
    pageLeases: PageLeases,
    private val appRepository: AppRepository,
    contentPainter: ContentPainter,
    onPageLoaded: (pageId: String) -> Unit,
) {
    private val shown = MutableStateFlow<NotebookStrip?>(null)

    /** The strip shown, or null. Changes on the main thread. */
    val strips: StateFlow<NotebookStrip?> = shown.asStateFlow()
    val strip: NotebookStrip? get() = shown.value

    // Where the view is on it. Written on the main thread, and read by the pages' loads.
    @Volatile
    private var view: StripViewport? = null

    private val reader = StripPageReader(
        pageDataManager, contentPainter,
        pageOf = { pageId -> strip?.takeIf { pageId in it }?.page(pageId) }, currentView = { view },
    )
    private val nearby = NearbyPages(scope, pageLeases, reader, onPageLoaded)

    /** The strip to show [pageId] in, or null if it is shown by itself. Reads the database. */
    suspend fun stripFor(pageId: String): NotebookStrip? =
        if (GlobalAppSettings.current.verticalNotebooks) NotebookStrip.of(pageId, appRepository, strip) else null

    /** Where a change to page [pageId] of [next] takes a view of [size], with [fit] in force. */
    @MainThread
    fun viewAfterChange(next: NotebookStrip, pageId: String, fit: FitMode, size: IntSize): StripViewport {
        val now = view?.takeIf { strip?.notebookId == next.notebookId }
        return if (now != null) next.viewTurnedTo(pageId, now) else next.viewOpenedAt(pageId, fit, size)
    }

    /** The view shows [strip] from now on. [onViewChanged] has to follow. */
    @MainThread
    fun show(strip: NotebookStrip) {
        shown.value = strip
    }

    /** The view shows a page by itself from now on, or nothing: every page of the strip is let go. */
    @MainThread
    fun clear() {
        shown.value = null
        view = null
        nearby.clear()
    }

    /** The strip shows as [newView] now, [scrolled] there or jumped: has the pages there loaded ([NearbyPages.show]). */
    @MainThread
    fun onViewChanged(newView: StripViewport, scrolled: Boolean) {
        view = newView
        nearby.show(newView, scrolled)
    }

    /** The strip shown, to be drawn as [view] shows it. */
    @MainThread
    fun toDraw(view: StripViewport) = StripToDraw(checkNotNull(strip), view, nearby.loadedPageIds)

    /** Where on the screen [view] shows something of the page [pageId]: its sheet, or ink running over from it. Null if it doesn't. */
    fun visibleAreaOf(pageId: String, view: StripViewport): Rect? {
        val page = view.layout[pageId] ?: return null
        val content = pageDataManager.getContent(pageId)
        val ink = content.takeUnless { it.isEmpty }?.let { view.viewportOf(page).toScreen(contentBounds(it)).toComposeIntRect() }
        return view.visibleAreaOf(page, ink)?.toAndroidRect()
    }
}
