package com.ethran.notable.io

import java.io.File

// Where page thumbnails are kept: a folder per page, holding files named after the revision of
// the page they show, the page's edit time (Page.updatedAt) in the snapshot rendered. A thumbnail
// is current when that revision is the page's revision now. A folder per page keeps every lookup
// and cleanup to that page's few files. The folder replaced "thumbs", whose files were dated by
// when they were written, which says nothing about the content they show.
private const val THUMBNAILS_DIR = "pages/previews/thumbnails"
private const val LEGACY_THUMBNAILS_DIR = "pages/previews/thumbs"
private const val EXTENSION = ".webp"

internal fun thumbnailsDir(filesDir: File): File = File(filesDir, THUMBNAILS_DIR)

private fun pageDir(filesDir: File, pageId: String): File = File(thumbnailsDir(filesDir), pageId)

/** The thumbnail of [pageId] showing the page at [revision]. */
fun thumbnailFile(filesDir: File, pageId: String, revision: Long): File =
    File(pageDir(filesDir, pageId), "$revision$EXTENSION")

/** The revision a thumbnail file shows; null for any other file, such as a write in progress. */
internal fun thumbnailRevision(file: File): Long? {
    val name = file.name
    if (!name.endsWith(EXTENSION)) return null
    return name.removeSuffix(EXTENSION).toLongOrNull()
}

/**
 * The newest thumbnail of [pageId] on disk, current or not. Only a guess at what to show until
 * the page's revision is checked: a page's revision can also go back (a sync restoring it).
 */
fun latestThumbnail(filesDir: File, pageId: String): File? =
    pageDir(filesDir, pageId).listFiles()
        ?.mapNotNull { file -> thumbnailRevision(file)?.let { file to it } }
        ?.maxByOrNull { it.second }
        ?.first

/** Deletes [pageId]'s thumbnails other than the one of [revision]. */
internal fun deleteThumbnailsExcept(filesDir: File, pageId: String, revision: Long) {
    pageDir(filesDir, pageId).listFiles()
        ?.filter { file -> thumbnailRevision(file).let { it != null && it != revision } }
        ?.forEach { it.delete() }
}

/** Deletes every file of [pageId]'s, a write in progress included. */
fun deleteThumbnails(filesDir: File, pageId: String) {
    pageDir(filesDir, pageId).deleteRecursively()
}

/** Deletes the thumbnails of the old layout; they are rendered again in the new one as shown. */
internal fun deleteLegacyThumbnails(filesDir: File) {
    File(filesDir, LEGACY_THUMBNAILS_DIR).deleteRecursively()
}
