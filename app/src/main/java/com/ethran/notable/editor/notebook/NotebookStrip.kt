package com.ethran.notable.editor.notebook

import androidx.compose.ui.unit.IntRect
import com.ethran.notable.data.AppRepository
import com.ethran.notable.editor.OpenPage
import java.util.concurrent.ConcurrentHashMap

// How many ids one query takes: SQLite before 3.32 (Android 11 and older) stops at 999.
private const val IDS_PER_QUERY = 900

/** A notebook shown as one vertical strip: its pages, and where each of them lies ([layout]). */
internal class NotebookStrip private constructor(
    private val notebookId: String,
    private val pageIds: List<String>,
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

    /** The whole strip, in [pageId]'s coordinates. */
    fun areaFrom(pageId: String): IntRect = layout.areaFrom(placed(pageId))

    /** What fitting a view to [pageId] frames, in its coordinates: its sheet's width, all along the strip. */
    fun frameFrom(pageId: String): IntRect =
        areaFrom(pageId).let { IntRect(0, it.top, placed(pageId).sheet.width, it.bottom) }

    companion object {
        /**
         * The strip [pageId]'s notebook makes; [shown], if it still is that. Null if it makes none: a
         * page in no notebook, or a notebook with a page that can't be laid out (without a sheet) or
         * doesn't scroll (a cover image).
         */
        suspend fun of(pageId: String, appRepository: AppRepository, shown: NotebookStrip?): NotebookStrip? {
            val notebookId = appRepository.pageRepository.getById(pageId)?.notebookId ?: return null
            val pageIds = appRepository.bookRepository.getById(notebookId)?.pageIds.orEmpty()
            // A first sync lists every page before it brings them one by one: [pageId] may be new.
            if (shown != null && shown.notebookId == notebookId && shown.pageIds == pageIds && pageId in shown)
                return shown
            val records = pageIds.chunked(IDS_PER_QUERY)
                .flatMap { appRepository.pageRepository.getByIds(it) }
                .associateBy { it.id }
            // A page listed without a record is left out, the others keep their numbers.
            val pages = pageIds.mapIndexedNotNull { number, id -> records[id]?.let { OpenPage(id, it, number) } }
            val fits = pages.any { it.pageId == pageId } &&
                pages.all { it.sheet != null && it.isTransformationAllowed }
            return if (fits) NotebookStrip(notebookId, pageIds, pages) else null
        }
    }
}
