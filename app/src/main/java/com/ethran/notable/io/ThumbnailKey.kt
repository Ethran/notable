package com.ethran.notable.io

import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.getBackgroundType
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import java.io.File

/**
 * Names a page's thumbnail file; the thumbnail is current while the page's key is the same.
 * - [revision]: Page.updatedAt, changed by every edit, a background choice included.
 * - [background]: a stamp of the background file's page, date and size, null without a file. It
 *   changes when the file is rewritten or a notebook reorder moves an automatic PDF page, neither
 *   of which touches updatedAt.
 * - [top]: where an infinite page was left scrolled to ([thumbnailTop]); 0 for a sheet.
 */
data class ThumbnailKey(val revision: Long, val background: String?, val top: Int = 0) {
    /** The key as it is written in a file name. */
    val stem: String
        get() = (if (background == null) "$revision" else "$revision-$background") + if (top != 0) "@$top" else ""

    companion object {
        /**
         * The key of a page at [revision] whose background is page [filePage] of the file at
         * [backgroundPath] (-1 for an image), or has no file if [filePage] is null.
         */
        fun of(revision: Long, filePage: Int?, backgroundPath: String, top: Int = 0): ThumbnailKey {
            if (filePage == null) return ThumbnailKey(revision, null, top)
            val file = File(backgroundPath)
            var stamp = filePage.toLong()
            stamp = stamp * STAMP_PRIME + file.lastModified()
            stamp = stamp * STAMP_PRIME + file.length()
            return ThumbnailKey(revision, (stamp and Long.MAX_VALUE).toString(STAMP_RADIX), top)
        }

        private const val STAMP_PRIME = 31
        private const val STAMP_RADIX = 36
    }
}

/** The revision in a thumbnail's file name stem ([ThumbnailKey.stem]); null for any other name. */
internal fun revisionOfStem(stem: String): Long? = stem.substringBefore('-').substringBefore('@').toLongOrNull()

/**
 * Where the thumbnail of a page with [sheet], last left scrolled to [positionY], starts on the page:
 * the top of its sheet, or on an infinite page that scroll.
 */
fun thumbnailTop(sheet: SheetSize?, positionY: Int): Int = if (sheet == null) positionY.coerceAtLeast(0) else 0

/**
 * [page]'s key now. An automatic PDF page shows the PDF page of its place in its notebook, as the
 * editor and the renderer pick it. Reads the disk: off the main thread.
 */
suspend fun thumbnailKeyOf(page: Page, bookRepository: BookRepository): ThumbnailKey =
    thumbnailKeyAt(page, notebookIndexOf(page, bookRepository))

/**
 * [page]'s place in its notebook, by which an automatic PDF page picks its PDF page: -1 if its
 * notebook doesn't list it, null outside a notebook or for any other background, which doesn't
 * depend on it. Reads the disk: off the main thread.
 */
suspend fun notebookIndexOf(page: Page, bookRepository: BookRepository): Int? {
    if (page.getBackgroundType() != BackgroundType.AutoPdf) return null
    return page.notebookId?.let { bookRepository.getById(it)?.pageIds?.indexOf(page.id) ?: -1 }
}

/** [page]'s key at [notebookIndex], its place in its notebook ([notebookIndexOf]). */
fun thumbnailKeyAt(page: Page, notebookIndex: Int?): ThumbnailKey =
    ThumbnailKey.of(
        page.updatedAt.time,
        page.getBackgroundType().filePage(page.background, notebookIndex ?: 0),
        page.background,
        thumbnailTop(page.sheet, page.positionY),
    )
