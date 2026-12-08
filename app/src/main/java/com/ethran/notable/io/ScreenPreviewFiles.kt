package com.ethran.notable.io

import java.io.File

// Where screen previews are kept: the screen a page was left with, at the view it opens at, for
// the editor's first paint. A folder per page, as for thumbnails, holding at most one file, named
// after the page's revision (Page.updatedAt) it shows and the scroll it was captured at:
// "<revision>-sx<x>-sy<y>.webp". It is used only while the page has that revision and opens at that
// scroll. The folder replaced "full", whose files were dated by when they were written.
private const val SCREEN_PREVIEWS_DIR = "pages/previews/screens"
private const val LEGACY_SCREEN_PREVIEWS_DIR = "pages/previews/full"

private fun screenPreviewsDir(filesDir: File): File = File(filesDir, SCREEN_PREVIEWS_DIR)

/**
 * The screen preview of [pageId] at [revision], captured at the scroll [scrollX], [scrollY] (page
 * pixels, rounded); null for an id that names no folder.
 */
fun screenPreviewFile(filesDir: File, pageId: String, revision: Long, scrollX: Int, scrollY: Int): File? =
    pageFolder(screenPreviewsDir(filesDir), pageId)?.let { File(it, "$revision-sx$scrollX-sy$scrollY.webp") }

/** Deletes every file of [pageId]'s but [keep]: older previews and writes left over. */
internal fun deleteScreenPreviewsExcept(filesDir: File, pageId: String, keep: File) {
    val dir = pageFolder(screenPreviewsDir(filesDir), pageId) ?: return
    dir.listFiles()?.filter { it != keep }?.forEach { it.delete() }
}

/** Deletes every screen preview of [pageId]'s, a write in progress included. */
fun deleteScreenPreviews(filesDir: File, pageId: String) {
    pageFolder(screenPreviewsDir(filesDir), pageId)?.deleteRecursively()
}

/** Deletes the screen previews of the old layout; pages left from now on get new ones. */
internal fun deleteLegacyScreenPreviews(filesDir: File) {
    File(filesDir, LEGACY_SCREEN_PREVIEWS_DIR).deleteRecursively()
}

/**
 * The folders of thumbnails and screen previews, one per page, whatever pages exist. List them
 * before reading which pages exist: a page created after the listing then has no folder in it.
 */
internal fun pagePreviewFolders(filesDir: File): List<File> =
    listOf(thumbnailsDir(filesDir), screenPreviewsDir(filesDir)).flatMap { root ->
        root.listFiles()?.filter { it.isDirectory }.orEmpty()
    }

/**
 * Deletes those of [folders] ([pagePreviewFolders]) whose page is not in [existingPageIds]: the
 * files of pages deleted however they were, a notebook, a folder or a sync taking them along.
 */
internal fun deleteFoldersOfMissingPages(folders: List<File>, existingPageIds: Set<String>) {
    folders.filter { it.name !in existingPageIds }.forEach { it.deleteRecursively() }
}
