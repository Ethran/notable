package com.ethran.notable.io

import java.io.File

// Where page pictures are kept: a page rendered from the database at the screen's width, for the
// editor's first paint and QuickNav. It covers a sheet whole, an infinite page only its first
// screen (as its thumbnail), so below that the page starts from its background. A folder per
// page, as for thumbnails, holding one file named after the page's key it shows ([PictureKey]):
// "<key>.webp". It is used only while the page has that key. It replaced the screen previews ("full", then "screens"),
// captures of the screen at the view a page was left at.
private const val PICTURES_DIR = "pages/previews/pictures"
private val LEGACY_DIRS = listOf("pages/previews/full", "pages/previews/screens")

private fun picturesDir(filesDir: File): File = File(filesDir, PICTURES_DIR)

/** The picture of [pageId] showing the page at [key]; null for an id that names no folder. */
fun pagePictureFile(filesDir: File, pageId: String, key: PictureKey): File? =
    pageFolder(picturesDir(filesDir), pageId)?.let { File(it, "${key.stem}.webp") }

/**
 * Deletes every file of [pageId]'s pictures but the one of [key]: other keys, and writes left over.
 * Only while no write for the page is in progress.
 */
internal fun deletePagePicturesExcept(filesDir: File, pageId: String, key: PictureKey) {
    val dir = pageFolder(picturesDir(filesDir), pageId) ?: return
    val keep = File(dir, "${key.stem}.webp")
    dir.listFiles()?.filter { it != keep }?.forEach { it.delete() }
}

/** Deletes every picture of [pageId]'s, a write in progress included. */
fun deletePagePictures(filesDir: File, pageId: String) {
    pageFolder(picturesDir(filesDir), pageId)?.deleteRecursively()
}

/** Deletes the screen previews of the old layouts; pages get pictures as they are left. */
internal fun deleteLegacyScreenPreviews(filesDir: File) {
    LEGACY_DIRS.forEach { File(filesDir, it).deleteRecursively() }
}

/**
 * The folders of thumbnails and pictures, one per page, whatever pages exist. List them before
 * reading which pages exist: a page created after the listing then has no folder in it.
 */
internal fun pagePreviewFolders(filesDir: File): List<File> =
    listOf(thumbnailsDir(filesDir), picturesDir(filesDir)).flatMap { root ->
        root.listFiles()?.filter { it.isDirectory }.orEmpty()
    }

/**
 * Deletes those of [folders] ([pagePreviewFolders]) whose page is not in [existingPageIds]: the
 * files of pages deleted however they were, a notebook, a folder or a sync taking them along.
 */
internal fun deleteFoldersOfMissingPages(folders: List<File>, existingPageIds: Set<String>) {
    folders.filter { it.name !in existingPageIds }.forEach { it.deleteRecursively() }
}
