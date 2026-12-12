package com.ethran.notable.data.model

import com.ethran.notable.data.AppRepository
import io.shipbook.shipbooksdk.ShipBook

private val log = ShipBook.getLogger("BackgroundType")

sealed class BackgroundType(val key: String, val folderName: String) {
    data object Image : BackgroundType("image", "images")
    data object ImageRepeating : BackgroundType("imagerepeating", "images")
    data object CoverImage : BackgroundType("coverImage", "covers")
    data object Native : BackgroundType("native", "")

    // If notebook is of type AutoPdf, its consider Observable.
    // If page is of type AutoPdf, it will follow the page number in notebook.
    data object AutoPdf : BackgroundType("autoPdf", "pdfs")

    // Static page of pdf
    data class Pdf(val page: Int) : BackgroundType("pdf$page", "pdfs")

    suspend fun AutoPdf.getPage(appRepository: AppRepository, bookId: String?, pageId: String): Int? {
        if (bookId == null) return 0
        return try {
            appRepository.getPageNumber(bookId, pageId)
        } catch (e: Exception) {
            log.e("PageView.currentPageNumber: Error getting page number: ${e.message}")
            null
        }
    }
    companion object {
        /** The name of the built-in image background, [com.ethran.notable.R.drawable.iris]. */
        const val BUILT_IN_IMAGE = "iris"

        fun fromKey(key: String): BackgroundType = when {
            key == Image.key -> Image
            key == ImageRepeating.key -> ImageRepeating
            key == CoverImage.key -> CoverImage
            key == Native.key -> Native
            key == AutoPdf.key -> AutoPdf
            key.startsWith("pdf") && key.removePrefix("pdf").toIntOrNull() != null -> {
                val page = key.removePrefix("pdf").toInt()
                Pdf(page)
            }

            else -> {
                log.e("BackgroundType.fromKey: Unknown key: $key")
                Native
            } // fallback
        }
    }

    /** [background] is the built-in iris image, drawn from the app's resources, not from a file. */
    fun isBuiltInImage(background: String): Boolean =
        (this == Image || this == ImageRepeating) && background == BUILT_IN_IMAGE

    /** PDF page index, -1 for a file image, or null when the editor needs no file render. */
    internal fun filePage(background: String, notebookPageIndex: Int? = null): Int? = when (this) {
        Native -> null
        AutoPdf -> notebookPageIndex?.takeIf { it >= 0 }
        is Pdf -> page
        Image, ImageRepeating -> if (isBuiltInImage(background)) null else -1
        CoverImage -> -1
    }

    fun resolveForExport(currentPage: Int?): BackgroundType =
        when (this) {
            AutoPdf ->
                if (currentPage == null) {
                    log.e("BackgroundType.resolveForExport: missing currentPage for AutoPdf")
                    Native
                } else {
                    Pdf(currentPage)
                }

            else -> this
        }
}