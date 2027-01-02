package com.ethran.notable.editor.notebook

import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.editor.OpenPage
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import java.util.concurrent.ConcurrentHashMap

// How many ids one query takes: SQLite before 3.32 (Android 11 and older) stops at 999.
private const val IDS_PER_QUERY = 900

/** A notebook shown as one vertical strip: its pages, and where each of them lies ([layout]). [of] decides which can be. */
internal class NotebookStrip(val notebookId: String, pages: List<OpenPage>) {
    val layout = NotebookLayout(pages.map { it.pageId to checkNotNull(it.sheet) })

    // Read by the pages' loads too.
    private val pages = pages.associateByTo(ConcurrentHashMap()) { it.pageId }

    operator fun contains(pageId: String): Boolean = pages.containsKey(pageId)

    fun page(pageId: String): OpenPage = pages.getValue(pageId)

    fun placedPage(pageId: String): PlacedPage = checkNotNull(layout[pageId]) { "Page $pageId is not in the strip" }

    /** Keeps [page] as it was read again. Its sheet stays as laid out. */
    fun replace(page: OpenPage) {
        if (page.record != null && pages[page.pageId]?.sheet == page.sheet) pages[page.pageId] = page
    }

    /** Whether [other] looks the same: the same pages in the same places, on the same backgrounds. */
    fun looksLike(other: NotebookStrip): Boolean = layout.pages == other.layout.pages && layout.pages.all {
        val [ours, theirs] = page(it.pageId) to other.page(it.pageId)
        ours.backgroundStyle == theirs.backgroundStyle && ours.pageNumber == theirs.pageNumber
    }

    companion object {
        private val log = ShipBook.getLogger("NotebookStrip")

        /**
         * The strip that [pageId]'s notebook makes, as its pages are now. Null if it
         * makes none: a page in no notebook, or a notebook with a page that can't be laid out (without a sheet) or doesn't
         * scroll (a cover image).
         */
        suspend fun of(pageId: String, appRepository: AppRepository): NotebookStrip? {
            val record = appRepository.pageRepository.getById(pageId) ?: return null
            val notebookId = record.notebookId ?: return null
            // Asked at every page turn outside a strip: most notebooks without paper are told by this page alone.
            if (!OpenPage(pageId, record).fitsStrip) return null
            val pageIds = appRepository.bookRepository.getById(notebookId)?.pageIds.orEmpty()
            val records = pageIds.chunked(IDS_PER_QUERY)
                .flatMap { appRepository.pageRepository.getByIds(it) }
                .associateBy { it.id }
            if (records.size < pageIds.size) log.w("Notebook $notebookId lists ${pageIds.size} pages, and has ${records.size}")
            return stripOf(notebookId, pageIds, records)?.takeIf { pageId in it }
        }

        /** What [of] gives for the notebook, after each change to it or to any page: deleted here, say, or brought by a sync. */
        fun changes(notebookId: String, appRepository: AppRepository): Flow<NotebookStrip?> = combine(
            appRepository.bookRepository.getByIdFlow(notebookId), appRepository.pageRepository.getByNotebookFlow(notebookId),
        ) { notebook, pages -> stripOf(notebookId, notebook?.pageIds.orEmpty(), pages.associateBy { it.id }) }

        private fun stripOf(notebookId: String, pageIds: List<String>, records: Map<String, Page>): NotebookStrip? {
            // A page listed without a record, as during a first sync, is left out, the others keep their numbers.
            val pages = pageIds.mapIndexedNotNull { number, id -> records[id]?.let { OpenPage(id, it, number) } }
            return if (pages.isNotEmpty() && pages.all { it.fitsStrip }) NotebookStrip(notebookId, pages) else null
        }

        private val OpenPage.fitsStrip: Boolean get() = sheet != null && isTransformationAllowed
    }
}
