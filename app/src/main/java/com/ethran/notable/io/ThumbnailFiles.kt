package com.ethran.notable.io

import java.io.File

// Where page thumbnails are kept: a folder per page, holding files named after the key of the page
// they show ([PictureKey]): its revision, the page's edit time (Page.updatedAt) in the snapshot
// rendered, and a stamp of its background file. A thumbnail is current when that key is the page's
// key now. A folder per page keeps every lookup and cleanup to that page's few files.
//
// A page has one thumbnail, shown on cards and as the editor's first paint: at half the screen's
// width, or at its full width once the page was visited nearby ([ThumbnailGenerator]), in a few
// colours as a PNG with a palette. It covers a sheet whole, an infinite page one screen, held
// upright, from where the page was left scrolled to: what the page opens at.
private const val THUMBNAILS_DIR = "pages/previews/pictures"
private const val EXTENSION = ".png"

// Earlier layouts: "thumbs", dated by when they were written, which says nothing about the content
// they show; the screen captures "full" and "screens"; "thumbnails" in WebP.
private val LEGACY_DIRS = listOf("thumbs", "full", "screens", "thumbnails").map { "pages/previews/$it" }

internal fun thumbnailsDir(filesDir: File): File = File(filesDir, THUMBNAILS_DIR)

// Page ids come from sync too, so an id is a folder name only if it is one plain name inside
// [root]; any other id has no folder, and nothing is read or deleted for it.
internal fun pageFolder(root: File, pageId: String): File? {
    val plainName = pageId.isNotEmpty() && pageId != "." && pageId != ".." &&
        pageId.none { it == '/' || it == '\\' || it == '\u0000' }
    if (!plainName) return null
    val dir = File(root, pageId)
    return dir.takeIf { it.canonicalFile.parentFile == root.canonicalFile }
}

private fun pageDir(filesDir: File, pageId: String): File? = pageFolder(thumbnailsDir(filesDir), pageId)

/** The thumbnail of [pageId] showing the page at [key]; null for an id that names no folder. */
fun thumbnailFile(filesDir: File, pageId: String, key: PictureKey): File? =
    pageDir(filesDir, pageId)?.let { File(it, "${key.stem}$EXTENSION") }

/** Where a thumbnail is written before [publish] puts it in place; it counts as no revision. */
internal fun stagingFile(file: File): File = File(file.parentFile, "${file.name}.new")

/** Puts the thumbnail written to [stagingFile] in place as [file]. Returns whether it did. */
internal fun publish(file: File): Boolean = stagingFile(file).renameTo(file)

/** The revision a thumbnail file shows; null for any other file, such as a write in progress. */
internal fun thumbnailRevision(file: File): Long? {
    val name = file.name
    if (!name.endsWith(EXTENSION)) return null
    return revisionOfStem(name.removeSuffix(EXTENSION))
}

/**
 * The newest thumbnail of [pageId] on disk, current or not. Only a guess at what to show until
 * the page's revision is checked: a page's revision can also go back (a sync restoring it).
 */
fun latestThumbnail(filesDir: File, pageId: String): File? =
    pageDir(filesDir, pageId)?.listFiles()
        ?.mapNotNull { file -> thumbnailRevision(file)?.let { file to it } }
        ?.maxByOrNull { it.second }
        ?.first

/**
 * Deletes every file of [pageId]'s but the thumbnail of [key]: other keys, and writes left over by
 * a process that died mid-write. Only while no write for the page is in progress.
 */
internal fun deleteThumbnailsExcept(filesDir: File, pageId: String, key: PictureKey) {
    val dir = pageDir(filesDir, pageId) ?: return
    val keep = File(dir, "${key.stem}$EXTENSION")
    dir.listFiles()?.filter { it != keep }?.forEach { it.delete() }
}

/** Deletes every file of [pageId]'s, a write in progress included. */
fun deleteThumbnails(filesDir: File, pageId: String) {
    pageDir(filesDir, pageId)?.deleteRecursively()
}

/** Deletes the previews of the old layouts; they are rendered again in the new one as shown. */
internal fun deleteLegacyPreviews(filesDir: File) {
    LEGACY_DIRS.forEach { File(filesDir, it).deleteRecursively() }
}

/**
 * The thumbnail folders, one per page, whatever pages exist. List them before reading which pages
 * exist: a page created after the listing then has no folder in it.
 */
internal fun thumbnailFolders(filesDir: File): List<File> =
    thumbnailsDir(filesDir).listFiles()?.filter { it.isDirectory }.orEmpty()

/**
 * Deletes those of [folders] ([thumbnailFolders]) whose page is not in [existingPageIds]: the
 * files of pages deleted however they were, a notebook, a folder or a sync taking them along.
 */
internal fun deleteFoldersOfMissingPages(folders: List<File>, existingPageIds: Set<String>) {
    folders.filter { it.name !in existingPageIds }.forEach { it.deleteRecursively() }
}
