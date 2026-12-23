package com.ethran.notable.editor

import androidx.compose.ui.geometry.Offset
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.BackgroundPage
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.getBackgroundType
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.io.canonicalPath
import io.shipbook.shipbooksdk.ShipBook

/**
 * Immutable snapshot of the page a [PageView] displays: its id, a copy of its [Page] record, and
 * its position in the notebook.
 *
 * [PageView] holds the current snapshot in one state flow and replaces it whole with the
 * result of [load]: when it shows a page, and when it reads the shown page again. [withLoaded]
 * drops such a read that finishes after the view has moved to another page, so [pageId] and
 * [record] always describe the same page.
 */
data class OpenPage(
    val pageId: String,
    /** The page record. Null before [load], or if the page is not in the database. */
    val record: Page? = null,
    /** Position within the notebook, or -1 for a loose page or before [load]. */
    val pageNumber: Int = -1,
) {
    val backgroundName: String
        get() = record?.background ?: "blank"

    val backgroundType: BackgroundType?
        get() = record?.getBackgroundType()

    /**
     * The page of the background's file this page shows: a PDF's page, or -1 for an image file;
     * null for a background with no file (or a built-in image).
     */
    val backgroundFilePage: Int?
        get() = backgroundType?.filePage(backgroundName, if (record?.notebookId == null) 0 else pageNumber)

    /**
     * What a shelved screen must have been drawn with, besides the file's content: the background's
     * type and name. Turning repeat on or off changes the type only.
     */
    internal val backgroundStyle: String
        get() = "${backgroundType?.key}:$backgroundName"

    /**
     * The background file page this page shows, named as the background cache names it; null for
     * a background with no file. Reads the file system (the file's canonical path).
     */
    internal val backgroundSource: BackgroundPage?
        get() = backgroundFilePage?.let { BackgroundPage(canonicalPath(backgroundName), it) }

    /** The sheet this page is laid out on, or null for an infinite canvas. */
    val sheet: SheetSize?
        get() = record?.sheet

    /** Where the page was scrolled to when it was last saved. */
    val savedScroll: Offset
        get() = Offset((record?.positionX ?: 0).toFloat(), (record?.positionY ?: 0).toFloat())

    /**
     * Whether scroll and zoom are allowed: only once [load] has read the page's record, so its
     * viewport is in place, and never on a cover image, which is a fixed page.
     */
    val isTransformationAllowed: Boolean
        get() = record != null && backgroundType != BackgroundType.CoverImage

    /** [loaded] if it is a snapshot of this page, otherwise this one unchanged. */
    fun withLoaded(loaded: OpenPage): OpenPage = if (loaded.pageId == pageId) loaded else this

    companion object {
        private val log = ShipBook.getLogger("OpenPage")

        /**
         * Snapshot of [pageId] from its already-read [record]; looks up its position in the
         * notebook.
         */
        suspend fun load(appRepository: AppRepository, pageId: String, record: Page?): OpenPage {
            if (record == null) {
                log.e("Page($pageId) not found")
                return OpenPage(pageId)
            }
            val pageNumber = record.notebookId
                ?.let { appRepository.bookRepository.getById(it)?.pageIds?.indexOf(pageId) }
                ?: -1
            return OpenPage(pageId, record, pageNumber)
        }
    }
}
