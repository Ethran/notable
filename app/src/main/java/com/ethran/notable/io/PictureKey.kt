package com.ethran.notable.io

import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.getBackgroundType
import java.io.File

/**
 * What a picture of a page (its thumbnail, its picture at the screen's width) shows: the page at
 * [revision], its edit time (Page.updatedAt), drawn with [background], a stamp of the background
 * file's page, date and size, or null for a page without a background file. A picture is current while the page has
 * the same key: an edit changes the revision; a notebook reorder changes the PDF page an automatic
 * PDF page shows, and a new version of the file its date or size, though neither edits the page.
 */
data class PictureKey(val revision: Long, val background: String?) {
    /** The key as it is written in a file name. */
    val stem: String
        get() = if (background == null) "$revision" else "$revision-$background"

    companion object {
        /**
         * The key of a page at [revision] whose background is page [filePage] of the file at
         * [backgroundPath] (-1 for an image), or has no file if [filePage] is null.
         */
        fun of(revision: Long, filePage: Int?, backgroundPath: String): PictureKey {
            if (filePage == null) return PictureKey(revision, null)
            val file = File(backgroundPath)
            var stamp = filePage.toLong()
            stamp = stamp * STAMP_PRIME + file.lastModified()
            stamp = stamp * STAMP_PRIME + file.length()
            return PictureKey(revision, java.lang.Long.toString(stamp and Long.MAX_VALUE, STAMP_RADIX))
        }

        private const val STAMP_PRIME = 31
        private const val STAMP_RADIX = 36
    }
}

/** The revision in a picture's file name stem ([PictureKey.stem]); null for any other name. */
internal fun revisionOfStem(stem: String): Long? = stem.substringBefore('-').toLongOrNull()

/**
 * [page]'s key now. An automatic PDF page shows the PDF page of its place in its notebook, as the
 * editor and the renderer pick it. Reads the disk: off the main thread.
 */
suspend fun pictureKeyOf(page: Page, bookRepository: BookRepository): PictureKey {
    val index = page.notebookId?.let { bookRepository.getById(it)?.pageIds?.indexOf(page.id) ?: -1 } ?: 0
    return PictureKey.of(page.updatedAt.time, page.getBackgroundType().filePage(page.background, index), page.background)
}
