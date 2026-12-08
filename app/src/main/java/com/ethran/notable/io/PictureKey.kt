package com.ethran.notable.io

import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.getBackgroundType
import com.ethran.notable.data.model.SheetSize
import java.io.File

/**
 * What a picture of a page (its thumbnail, [thumbnailFile]) shows: the page at
 * [revision], its edit time (Page.updatedAt), drawn with [background], a stamp of the background
 * file's page, date and size, or null for a page without a background file. A picture is current while the page has
 * the same key: an edit changes the revision; a notebook reorder changes the PDF page an automatic
 * PDF page shows, and a new version of the file its date or size, though neither edits the page.
 *
 * A picture shows what the page opens at: a sheet whole, an infinite page the screen from [top],
 * the page's scroll when it was last left ([pictureTop]), so a page scrolled elsewhere and left
 * gets a new picture.
 */
data class PictureKey(val revision: Long, val background: String?, val top: Int = 0) {
    /** The key as it is written in a file name. */
    val stem: String
        get() = (if (background == null) "$revision" else "$revision-$background") + if (top != 0) "@$top" else ""

    companion object {
        /**
         * The key of a page at [revision] whose background is page [filePage] of the file at
         * [backgroundPath] (-1 for an image), or has no file if [filePage] is null.
         */
        fun of(revision: Long, filePage: Int?, backgroundPath: String, top: Int = 0): PictureKey {
            if (filePage == null) return PictureKey(revision, null, top)
            val file = File(backgroundPath)
            var stamp = filePage.toLong()
            stamp = stamp * STAMP_PRIME + file.lastModified()
            stamp = stamp * STAMP_PRIME + file.length()
            return PictureKey(revision, java.lang.Long.toString(stamp and Long.MAX_VALUE, STAMP_RADIX), top)
        }

        private const val STAMP_PRIME = 31
        private const val STAMP_RADIX = 36
    }
}

/** The revision in a picture's file name stem ([PictureKey.stem]); null for any other name. */
internal fun revisionOfStem(stem: String): Long? = stem.substringBefore('-').substringBefore('@').toLongOrNull()

/**
 * Where a picture of a page with [sheet], last left scrolled to [positionY], starts on the page:
 * the top of its sheet, or on an infinite page that scroll.
 */
fun pictureTop(sheet: SheetSize?, positionY: Int): Int = if (sheet == null) positionY.coerceAtLeast(0) else 0

/**
 * [page]'s key now. An automatic PDF page shows the PDF page of its place in its notebook, as the
 * editor and the renderer pick it. Reads the disk: off the main thread.
 */
suspend fun pictureKeyOf(page: Page, bookRepository: BookRepository): PictureKey =
    pictureKeyAt(page, notebookIndexOf(page, bookRepository))

/**
 * [page]'s place in its notebook, by which an automatic PDF page picks its PDF page: -1 if its
 * notebook doesn't list it, null outside a notebook. Reads the disk: off the main thread.
 */
suspend fun notebookIndexOf(page: Page, bookRepository: BookRepository): Int? =
    page.notebookId?.let { bookRepository.getById(it)?.pageIds?.indexOf(page.id) ?: -1 }

/** [page]'s key at [notebookIndex], its place in its notebook ([notebookIndexOf]). */
fun pictureKeyAt(page: Page, notebookIndex: Int?): PictureKey =
    PictureKey.of(
        page.updatedAt.time,
        page.getBackgroundType().filePage(page.background, notebookIndex ?: 0),
        page.background,
        pictureTop(page.sheet, page.positionY),
    )
