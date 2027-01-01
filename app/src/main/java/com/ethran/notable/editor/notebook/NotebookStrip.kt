package com.ethran.notable.editor.notebook

import androidx.annotation.VisibleForTesting
import androidx.lifecycle.asFlow
import com.ethran.notable.data.AppRepository
import com.ethran.notable.editor.Extent
import com.ethran.notable.editor.OpenPage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import java.util.concurrent.ConcurrentHashMap

// How many ids one query takes: SQLite before 3.32 (Android 11 and older) stops at 999.
private const val IDS_PER_QUERY = 900

/**
 * A notebook shown as one vertical strip: its pages, and where each of them lies ([layout]). Which pages
 * those are is decided here alone: by [of], and by [newPageIds] once they change.
 */
internal class NotebookStrip @VisibleForTesting constructor(
    val notebookId: String,
    val pageIds: List<String>,
    pages: List<OpenPage>,
) {
    val layout = NotebookLayout(pages.map { it.pageId to checkNotNull(it.sheet) })

    // Read by the pages' loads too.
    private val pages = pages.associateByTo(ConcurrentHashMap()) { it.pageId }

    operator fun contains(pageId: String): Boolean = pages.containsKey(pageId)

    fun page(pageId: String): OpenPage = pages.getValue(pageId)

    fun placed(pageId: String): PlacedPage = checkNotNull(layout[pageId]) { "Page $pageId is not in the strip" }

    /** Keeps [page] as it was read again. Its sheet stays as laid out. */
    fun replace(page: OpenPage) {
        if (page.record != null && pages[page.pageId]?.sheet == page.sheet) pages[page.pageId] = page
    }

    /** What a view moves over that has page [pageId] in focus. */
    fun extentFrom(pageId: String): Extent =
        placed(pageId).let { Extent(it.sheet, whole = layout.areaFrom(it), framed = layout.frameFrom(it)) }

    /**
     * The pages its notebook lists by now, each time those aren't its [pageIds], or a sync has brought one of them
     * that wasn't here yet; none if the notebook is gone.
     */
    fun newPageIds(appRepository: AppRepository): Flow<List<String>> {
        val listed = appRepository.bookRepository.getByIdLive(notebookId).asFlow().map { it?.pageIds.orEmpty() }
        val missing = pageIds.filterNot { it in this }
        if (missing.isEmpty()) return listed.filter { it != pageIds }
        val here = appRepository.pageRepository.getIdsFlow(notebookId)
        return combine(listed, here) { ids, brought -> ids.takeIf { it != pageIds || missing.any(brought::contains) } }
            .filterNotNull()
    }

    /** [pageId] if it is one of those [left] of this strip's pages, or else the one after it, or before it. */
    fun nearest(pageId: String, left: List<String>): String? {
        val at = pageIds.indexOf(pageId)
        return (pageIds.drop(at) + pageIds.take(at).asReversed()).firstOrNull { it in left && it in this }
    }

    /** Whether this is [other] with pages added at its end: all of its pages keep their numbers and places. */
    fun goesOnFrom(other: NotebookStrip): Boolean = pageIds.take(other.pageIds.size) == other.pageIds &&
        layout.pages.take(other.layout.pages.size) == other.layout.pages

    companion object {
        /**
         * The strip [pageId]'s notebook makes; [shown], if it still is that. Null if it makes none: a
         * page in no notebook, or a notebook with a page that can't be laid out (without a sheet) or
         * doesn't scroll (a cover image).
         */
        suspend fun of(pageId: String, appRepository: AppRepository, shown: NotebookStrip?): NotebookStrip? {
            val record = appRepository.pageRepository.getById(pageId) ?: return null
            val notebookId = record.notebookId ?: return null
            // Asked at every page turn: most notebooks without paper are told by this page alone.
            if (!OpenPage(pageId, record).fitsStrip) return null
            val pageIds = appRepository.bookRepository.getById(notebookId)?.pageIds.orEmpty()
            // A first sync lists every page before it brings them one by one: there may be more by now.
            if (shown != null && shown.notebookId == notebookId && shown.pageIds == pageIds && pageIds.all { it in shown })
                return shown
            val records = pageIds.chunked(IDS_PER_QUERY)
                .flatMap { appRepository.pageRepository.getByIds(it) }
                .associateBy { it.id }
            // A page listed without a record is left out, the others keep their numbers.
            val pages = pageIds.mapIndexedNotNull { number, id -> records[id]?.let { OpenPage(id, it, number) } }
            val fits = pages.any { it.pageId == pageId } && pages.all { it.fitsStrip }
            return if (fits) NotebookStrip(notebookId, pageIds, pages) else null
        }

        private val OpenPage.fitsStrip: Boolean get() = sheet != null && isTransformationAllowed
    }
}
