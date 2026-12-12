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
    thumbnailKeyFor(page, thumbnailBackgroundOf(page, bookRepository))

/** The background to stamp and draw. Only automatic PDFs need the notebook's page order. */
internal suspend fun thumbnailBackgroundOf(page: Page, bookRepository: BookRepository): BackgroundType {
    val background = page.getBackgroundType()
    if (background != BackgroundType.AutoPdf) return background
    val index = page.notebookId?.let { bookRepository.getById(it)?.pageIds?.indexOf(page.id) }
    return if (index != null && index >= 0) BackgroundType.Pdf(index) else BackgroundType.Native
}

/** [page]'s key for the [background] returned by [thumbnailBackgroundOf]. */
internal fun thumbnailKeyFor(page: Page, background: BackgroundType): ThumbnailKey =
    ThumbnailKey.of(
        page.updatedAt.time,
        background.filePage(page.background),
        page.background,
        thumbnailTop(page.sheet, page.positionY),
    )
