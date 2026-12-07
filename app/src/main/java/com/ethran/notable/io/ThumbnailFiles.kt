package com.ethran.notable.io

import java.io.File

// Where page thumbnails are kept: one file per page, named after the revision of the page it shows,
// the page's edit time (Page.updatedAt) in the snapshot it was rendered from. A thumbnail is
// current when that revision is the page's revision now. The folder replaced "thumbs", whose files
// were dated by when they were written, which says nothing about the content they show.
private const val THUMBNAILS_DIR = "pages/previews/thumbnails"
private const val LEGACY_THUMBNAILS_DIR = "pages/previews/thumbs"
private const val EXTENSION = ".webp"

internal fun thumbnailsDir(filesDir: File): File = File(filesDir, THUMBNAILS_DIR)

/** The thumbnail of [pageId] showing the page at [revision]. */
fun thumbnailFile(filesDir: File, pageId: String, revision: Long): File =
    File(thumbnailsDir(filesDir), "$pageId-$revision$EXTENSION")

/** The revision a thumbnail file of [pageId] shows; null for any other file. */
internal fun thumbnailRevision(file: File, pageId: String): Long? {
    val name = file.name
    if (!name.startsWith("$pageId-") || !name.endsWith(EXTENSION)) return null
    return name.substring(pageId.length + 1, name.length - EXTENSION.length).toLongOrNull()
}

// [pageId]'s files in the folder, thumbnails and writes in progress alike.
private fun pageFiles(filesDir: File, pageId: String): List<File> =
    thumbnailsDir(filesDir).listFiles { f -> f.name.startsWith("$pageId-") }?.toList().orEmpty()

/** The newest thumbnail of [pageId], current or not, with the revision it shows. */
fun latestThumbnail(filesDir: File, pageId: String): Pair<File, Long>? =
    pageFiles(filesDir, pageId)
        .mapNotNull { file -> thumbnailRevision(file, pageId)?.let { file to it } }
        .maxByOrNull { it.second }

/** Deletes [pageId]'s thumbnails older than [revision]. */
internal fun deleteThumbnailsBefore(filesDir: File, pageId: String, revision: Long) {
    pageFiles(filesDir, pageId)
        .filter { file -> thumbnailRevision(file, pageId)?.let { it < revision } == true }
        .forEach { it.delete() }
}

/** Deletes every file of [pageId]'s, a write in progress included. */
fun deleteThumbnails(filesDir: File, pageId: String) {
    pageFiles(filesDir, pageId).forEach { it.delete() }
}

/** Deletes the thumbnails of the old layout; they are rendered again in the new one as shown. */
internal fun deleteLegacyThumbnails(filesDir: File) {
    File(filesDir, LEGACY_THUMBNAILS_DIR).deleteRecursively()
}
