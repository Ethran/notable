package com.ethran.notable.io

import java.io.File

// Page thumbnails: cacheDir/thumbnails/<pageId>/<key>.webp, one folder per page, named by the
// page's ThumbnailKey. They are in the cache because they can be rendered again any time.
private const val THUMBNAILS_DIR = "thumbnails"
private const val EXTENSION = ".webp"

// Old thumbnail folders in filesDir, deleted at startup.
private val LEGACY_DIRS = listOf("thumbs", "screens", "thumbnails", "pictures").map { "pages/previews/$it" }

internal fun thumbnailsDir(cacheDir: File): File = File(cacheDir, THUMBNAILS_DIR)

// Page ids come from sync too: an id that isn't a plain folder name inside [root] gets no folder.
internal fun pageFolder(root: File, pageId: String): File? {
    val plainName = pageId.isNotEmpty() && pageId != "." && pageId != ".." &&
        pageId.none { it == '/' || it == '\\' || it == '\u0000' }
    if (!plainName) return null
    val dir = File(root, pageId)
    return dir.takeIf { it.canonicalFile.parentFile == root.canonicalFile }
}

private fun pageDir(cacheDir: File, pageId: String): File? = pageFolder(thumbnailsDir(cacheDir), pageId)

/** The thumbnail of [pageId] showing the page at [key]; null for an id that names no folder. */
fun thumbnailFile(cacheDir: File, pageId: String, key: ThumbnailKey): File? =
    pageDir(cacheDir, pageId)?.let { File(it, "${key.stem}$EXTENSION") }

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

/** The newest thumbnail of [pageId] on disk, current or not: shown until the page is checked. */
fun latestThumbnail(cacheDir: File, pageId: String): File? =
    pageDir(cacheDir, pageId)?.listFiles()
        ?.mapNotNull { file -> thumbnailRevision(file)?.let { file to it } }
        ?.maxByOrNull { it.second }
        ?.first

/** Deletes [pageId]'s files except the thumbnail of [key]. Not while a write for it runs. */
internal fun deleteThumbnailsExcept(cacheDir: File, pageId: String, key: ThumbnailKey) {
    val dir = pageDir(cacheDir, pageId) ?: return
    val keep = File(dir, "${key.stem}$EXTENSION")
    dir.listFiles()?.filter { it != keep }?.forEach { it.delete() }
}

/** Deletes every file of [pageId]'s, a write in progress included. */
fun deleteThumbnails(cacheDir: File, pageId: String) {
    pageDir(cacheDir, pageId)?.deleteRecursively()
}

/** Deletes the old thumbnail folders in [filesDir]. */
internal fun deleteLegacyPreviews(filesDir: File) {
    LEGACY_DIRS.forEach { File(filesDir, it).deleteRecursively() }
}

/**
 * The thumbnail folders, one per page. List them before reading which pages exist, so a page
 * created in between is not taken for a deleted one.
 */
internal fun thumbnailFolders(cacheDir: File): List<File> =
    thumbnailsDir(cacheDir).listFiles()?.filter { it.isDirectory }.orEmpty()

/** Deletes those of [folders] ([thumbnailFolders]) whose page is not in [existingPageIds]. */
internal fun deleteFoldersOfMissingPages(folders: List<File>, existingPageIds: Set<String>) {
    folders.filter { it.name !in existingPageIds }.forEach { it.deleteRecursively() }
}
