package com.ethran.notable.io

import android.content.ContentUris
import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.FileObserver
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.net.toUri
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.OBSERVING_FILES_DEPRECATED
import com.ethran.notable.data.dbDirPath
import com.onyx.android.sdk.utils.UriUtils.getDataColumn
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.delay
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds

private val fileUtilsLog = ShipBook.getLogger("FileUtilsLogger")


fun getLinkedFilesDir(): File {
    val documentsDir =
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)
    val dbDir = File(documentsDir, "/notable/Linked")
    if (!dbDir.exists()) {
        dbDir.mkdirs()
    }
    return dbDir
}

/**
 * Where the PDF receiver writes the files pushed to it: `Received` in the database folder. The
 * receiver manages it: it redraws the pages of a file it writes, and the files aren't watched, so a
 * file changed there by another app shows only when its page is next rendered.
 */
fun getReceivedFilesDir(): File = File(dbDirPath(), "Received")

/**
 * Whether [path] is a file in [getReceivedFilesDir], under any spelling of its path (`/sdcard/...`
 * too), as the receiver redraws it so (see `PageDataManager.refreshReceivedBackground`). Resolves paths.
 */
fun isReceivedFile(path: String): Boolean {
    val folder = File(path).parent ?: return false
    return canonicalPath(folder) == canonicalPath(getReceivedFilesDir().path)
}


/** Bytes of the content hash in a saved file's name: 12 hex digits. */
private const val NAME_HASH_BYTES = 6

/** The hash [saveNamedByContent] puts at the end of a name, before the extension. */
private val NAME_HASH = Regex("-[0-9a-f]{${NAME_HASH_BYTES * 2}}$")

/** Folder of copies being written, inside the folder they go to: listing that folder skips it. */
private const val PARTIAL_DIR = ".partial"

/** A copy still in [PARTIAL_DIR] after this long was left by an import that never finished. */
private val PARTIAL_MAX_AGE_MS = 1.hours.inWholeMilliseconds

/**
 * Saves what [write] writes as a file in [outputDir], named after [fileName] and a hash of the
 * bytes (`scan-1a2b3c4d5e6f.pdf`). Files that share a name but not their bytes never replace each
 * other, here or on another device after sync, which finds images by name. The same bytes give the
 * same file, so a file imported again reuses its copy.
 *
 * The bytes go to a file in [PARTIAL_DIR] and are on disk before it moves into place, so an import
 * cut short leaves no file under the final name.
 */
internal fun saveNamedByContent(outputDir: File, fileName: String, write: (OutputStream) -> Unit): File {
    val partialDir = File(outputDir, PARTIAL_DIR).apply { mkdirs() }
    val now = System.currentTimeMillis()
    partialDir.listFiles()?.filter { now - it.lastModified() > PARTIAL_MAX_AGE_MS }?.forEach { it.delete() }
    val temp = File.createTempFile("import", ".tmp", partialDir)
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        FileOutputStream(temp).use { file ->
            val out = DigestOutputStream(file.buffered(), digest)
            write(out)
            out.flush()
            file.fd.sync()
        }
        val hash = digest.digest().copyOf(NAME_HASH_BYTES).toHexString()
        val dot = fileName.lastIndexOf('.')
        val name = if (dot > 0) "${fileName.substring(0, dot)}-$hash${fileName.substring(dot)}"
        else "$fileName-$hash"
        val target = File(outputDir, name)
        // A target of another length is not these bytes (a copy cut short before they were synced):
        // replace it.
        val reusable = target.exists() && target.length() == temp.length()
        if (!reusable && !temp.renameTo(target)) throw IOException("Could not save $target")
        return target
    } finally {
        if (temp.exists()) temp.delete()
    }
}

/** [name] without the hash [saveNamedByContent] adds, for showing it: `scan-1a2b3c4d5e6f` → `scan`. */
fun withoutContentHash(name: String): String = name.replace(NAME_HASH, "")

fun saveImageFromContentUri(context: Context, fileUri: Uri, outputDir: File): File {
    val fileName = getFileNameFromUri(context, fileUri)
    val extension = File(fileName).extension

    // Decide max allowed pixel dimensions
    val minDimension = 2048
    val allowedW = max(SCREEN_WIDTH * 2, minDimension)
    val allowedH = max(SCREEN_HEIGHT * 2, minDimension)

    try {
        // Use ImageDecoder so we can set target size during decoding (avoids decoding huge bitmap)
        val source = ImageDecoder.createSource(context.contentResolver, fileUri)
        val resizedBitmap: Bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val origW = info.size.width
            val origH = info.size.height

            // compute scale to fit into allowedW x allowedH while preserving aspect ratio
            val scale = min(1.0f, min(allowedW.toFloat() / origW, allowedH.toFloat() / origH))
            val targetW = max(1, (origW * scale).toInt())
            val targetH = max(1, (origH * scale).toInt())

            // request decoder to produce target size (software allocator to be safe)
            decoder.setTargetSize(targetW, targetH)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        }

        val mime = context.contentResolver.getType(fileUri) ?: ""

        // Decide output format: preserve PNG if possible, otherwise JPEG
        val outputFormat = when {
            mime.equals("image/png", ignoreCase = true) || extension.equals(
                "png",
                true
            ) -> Bitmap.CompressFormat.PNG

            mime.equals("image/webp", ignoreCase = true) || extension.equals(
                "webp", true
            ) -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Bitmap.CompressFormat.WEBP_LOSSY
                } else {
                    @Suppress("DEPRECATION")
                    Bitmap.CompressFormat.WEBP
                }
            }

            else -> Bitmap.CompressFormat.JPEG
        }

        val quality = if (outputFormat == Bitmap.CompressFormat.PNG) 100 else 90
        try {
            return saveNamedByContent(outputDir, fileName) { out ->
                check(resizedBitmap.compress(outputFormat, quality, out)) { "Could not compress $fileName" }
            }
        } finally {
            resizedBitmap.recycle()
        }
    } catch (e: Throwable) {
        // If anything goes wrong, fallback to copying the original
        try {
            return createFileFromContentUri(context, fileUri, outputDir)
        } catch (_: Throwable) {
            // as last resort, rethrow the original detailed error
            throw e
        }
    }
}

fun isImageUri(context: Context, uri: Uri): Boolean {
    val mimeType = context.contentResolver.getType(uri)
    return mimeType?.startsWith("image/") == true
}


/** Copies [fileUri] into [outputDir], named as [saveNamedByContent] names it. */
fun createFileFromContentUri(context: Context, fileUri: Uri, outputDir: File): File {
    val fileName = getFileNameFromUri(context, fileUri)
    val input = context.contentResolver.openInputStream(fileUri)
        ?: throw FileNotFoundException("Could not open $fileUri")
    return input.use { stream -> saveNamedByContent(outputDir, fileName) { out -> stream.copyTo(out) } }
}

fun getFileNameFromUri(
    context: Context,
    fileUri: Uri
): String {
    var fileName: String? = null

    // Try to get display name from content resolver
    context.contentResolver.query(fileUri, null, null, null, null)?.use { cursor ->
        val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (nameIndex >= 0 && cursor.moveToFirst()) {
            fileName = cursor.getString(nameIndex)
        }
    }

    // A file: Uri has no provider; its last segment is the name.
    if (fileName.isNullOrBlank() && fileUri.scheme == ContentResolver.SCHEME_FILE) {
        fileName = fileUri.lastPathSegment
    }

    // Fallback if provider did not supply a name
    if (fileName.isNullOrBlank()) {
        fileUtilsLog.e("getFileNameFromUri: no display name found for uri=$fileUri")
        val ext = when (context.contentResolver.getType(fileUri)?.lowercase(Locale.US)) {
            "image/png" -> ".png"
            "image/webp" -> ".webp"
            "image/heic" -> ".heic"
            "image/jpg" -> ".jpg"
            "image/jpeg" -> ".jpg"
            else -> ""
        }
        fileName = "file_${System.currentTimeMillis()}${ext}"
    }

    // Sanitize filename
    fileName = sanitizeFileName(fileName)

    return fileName
}


fun sanitizeFileName(raw: String, maxLen: Int = 80): String {
    // Normalize accents → é → e, Ł → L, etc.
    var name = Normalizer.normalize(raw, Normalizer.Form.NFD)
        .replace(Regex("\\p{Mn}+"), "") // remove diacritics

    // Replace illegal filename characters with " "
    name = name.replace(Regex("""[\\/:*?"<>|]"""), " ")

    // Collapse multiple underscores & spaces into one
    name = name.replace(Regex("[ ]+"), " ").trim()
    name = name.replace(Regex("[_]+"), "_").trim()

    // Prevent names like ".hidden" by stripping leading dots
    name = name.trim('.')

    // Enforce max length and fallback name
    if (name.length > maxLen) {
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot >= name.length - 1)
        // No usable extension found, fall back to simple truncation
            name = name.take(maxLen).trimEnd()
        else {
            val ext = name.substring(dot)
            val baseName = name.take(dot)
            name = baseName.take(maxLen - ext.length).trimEnd().trimEnd('.') + ext
        }
    }
    if (name.isBlank()) {
        name = "notable-export"
    }
    return name
}


/** [path] resolved, so `/sdcard/…` and `/storage/emulated/0/…` name a file the same way. */
fun canonicalPath(path: String): String =
    runCatching { File(path).canonicalPath }.getOrDefault(path)

/**
 * The width and height of each page of the PDF at [path], in points: null for a page that can't be
 * opened, and empty if the file can't be read.
 */
fun getPdfPageSizes(path: String): List<Pair<Int, Int>?> = readPdf(path) { renderer ->
    List(renderer.pageCount) { i ->
        try {
            renderer.openPage(i).use { it.width to it.height }
        } catch (e: Exception) {
            fileUtilsLog.e("Failed to read the size of page $i of $path: ${e.message}")
            null
        }
    }
} ?: emptyList()

private fun <T> readPdf(path: String, read: (PdfRenderer) -> T): T? = try {
    ParcelFileDescriptor.open(File(path), ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use(read)
    }
} catch (e: Exception) {
    fileUtilsLog.e("Failed to read the PDF $path: ${e.message}")
    null
}

/** The number of pages of the PDF at [path]; 0 if there is none or it can't be read. */
fun getPdfPageCount(path: String): Int {
    // Asked of any background, a template's name included: not an error.
    if (path.isEmpty() || !File(path).exists()) return 0
    return readPdf(path) { it.pageCount } ?: 0
}

@Deprecated(OBSERVING_FILES_DEPRECATED)
suspend fun waitForFileAvailable(
    filePath: String,
    timeoutMs: Long = 5000
): Boolean {
    val file = File(filePath)
    val start = System.currentTimeMillis()
    var intervalMs: Long = 5
    var count = 1
    while (System.currentTimeMillis() - start < timeoutMs) {
        if (file.exists() && file.length() > 0) {
            return true
        }
        delay(intervalMs.milliseconds)
        intervalMs += count * count // Quadratic growth
        count++
    }
    return false
}

// Requires android.permission.READ_EXTERNAL_STORAGE (pre-Android 13) and file actually readable
fun getFilePathFromUri(context: Context, uri: Uri): String? {
    try {
        return when {
            DocumentsContract.isDocumentUri(context, uri) -> {
                val docId = runCatching { DocumentsContract.getDocumentId(uri) }
                    .getOrElse {
                        fileUtilsLog.e("getFilePathFromUri: getDocumentId failed for uri=$uri: ${it.message}", it)
                        return null
                    }

                when {
                    // MediaStore provider
                    uri.authority?.contains("media") == true -> {
                        val split = docId.split(":")
                        if (split.size < 2) {
                            fileUtilsLog.w("getFilePathFromUri: Unexpected docId for media: '$docId', uri=$uri")
                            return null
                        }
                        val type = split[0]
                        val id = split[1]
                        val contentUri = when (type) {
                            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                            else -> MediaStore.Files.getContentUri("external")
                        }
                        val selection = "_id=?"
                        val selectionArgs = arrayOf(id)
                        getDataColumn(context, contentUri, selection, selectionArgs).also {
                            if (it == null) {
                                fileUtilsLog.w("getFilePathFromUri: getDataColumn returned null for media id=$id, uri=$uri, contentUri=$contentUri, docId='$docId'")
                            }
                        }
                    }

                    // Downloads provider
                    uri.authority?.contains("downloads") == true -> {
                        val contentUri = runCatching {
                            ContentUris.withAppendedId(
                                "content://downloads/public_downloads".toUri(),
                                docId.toLong()
                            )
                        }.getOrElse {
                            fileUtilsLog.w("getFilePathFromUri: Bad downloads docId '$docId' for uri=$uri: ${it.message}")
                            return null
                        }
                        getDataColumn(context, contentUri, null, null).also {
                            if (it == null) {
                                fileUtilsLog.w("getFilePathFromUri: getDataColumn returned null for downloads contentUri=$contentUri (orig uri=$uri, docId='$docId')")
                            }
                        }
                    }

                    // External storage provider (primary/non-primary volumes)
                    uri.authority == "com.android.externalstorage.documents" -> {
                        // docId examples:
                        // - "primary:Download/file.pdf"
                        // - "home:Documents/file.pdf"
                        // - "0000-0000:Android/data/..."
                        val split = docId.split(":")
                        val type = split.getOrNull(0).orEmpty()
                        val relative = split.getOrNull(1).orEmpty()

                        val basePath: String? = when {
                            type.equals("primary", ignoreCase = true) -> {
                                Environment.getExternalStorageDirectory().absolutePath
                            }
                            type.equals("home", ignoreCase = true) -> {
                                // "home" generally maps under primary; treat like primary root
                                Environment.getExternalStorageDirectory().absolutePath
                            }
                            type.isNotEmpty() -> {
                                // Non-primary (SD card/USB) volume id; best-effort mount path
                                // Commonly /storage/<UUID>/...
                                "/storage/$type"
                            }
                            else -> null
                        }

                        if (basePath == null) {
                            fileUtilsLog.w("getFilePathFromUri: externalstorage: unknown volume for docId='$docId', uri=$uri")
                            null
                        } else {
                            val candidate = if (relative.isNotEmpty()) {
                                File(basePath, relative).absolutePath
                            } else {
                                basePath
                            }
                            val f = File(candidate)
                            if (f.exists()) {
                                candidate
                            } else {
                                fileUtilsLog.w("getFilePathFromUri: externalstorage resolved path does not exist: $candidate (uri=$uri, docId='$docId')")
                                null
                            }
                        }
                    }

                    else -> {
                        fileUtilsLog.w("getFilePathFromUri: Unhandled document authority='${uri.authority}' for uri=$uri, docId='$docId'")
                        null
                    }
                }
            }

            "content".equals(uri.scheme, ignoreCase = true) -> {
                getDataColumn(context, uri, null, null).also {
                    if (it == null) {
                        fileUtilsLog.w("getFilePathFromUri: getDataColumn returned null for content uri=$uri (provider=${uri.authority})")
                    }
                }
            }

            "file".equals(uri.scheme, ignoreCase = true) -> {
                uri.path.also {
                    if (it.isNullOrEmpty()) {
                        fileUtilsLog.w("getFilePathFromUri: file scheme but empty path for uri=$uri")
                    }
                }
            }

            else -> {
                fileUtilsLog.w("getFilePathFromUri: Unsupported scheme='${uri.scheme}' authority='${uri.authority}' for uri=$uri")
                null
            }
        }
    } catch (se: SecurityException) {
        fileUtilsLog.e("getFilePathFromUri: SecurityException for uri=$uri: ${se.message}", se)
        return null
    } catch (e: Exception) {
        fileUtilsLog.e("getFilePathFromUri: Unexpected error for uri=$uri: ${e.message}", e)
        return null
    }
}

const val IN_IGNORED = 32768

@Deprecated(OBSERVING_FILES_DEPRECATED)
fun fileObserverEventNames(event: Int): String {
    val names = mutableListOf<String>()
    if (event and FileObserver.ACCESS != 0) names += "ACCESS"
    if (event and FileObserver.ATTRIB != 0) names += "ATTRIB"
    if (event and FileObserver.CLOSE_NOWRITE != 0) names += "CLOSE_NOWRITE"
    if (event and FileObserver.CLOSE_WRITE != 0) names += "CLOSE_WRITE"
    if (event and FileObserver.CREATE != 0) names += "CREATE"
    if (event and FileObserver.DELETE != 0) names += "DELETE"
    if (event and FileObserver.DELETE_SELF != 0) names += "DELETE_SELF"
    if (event and FileObserver.MODIFY != 0) names += "MODIFY"
    if (event and FileObserver.MOVED_FROM != 0) names += "MOVED_FROM"
    if (event and FileObserver.MOVED_TO != 0) names += "MOVED_TO"
    if (event and FileObserver.MOVE_SELF != 0) names += "MOVE_SELF"
    if (event and FileObserver.OPEN != 0) names += "OPEN"
    if (event and FileObserver.ALL_EVENTS == event) names += "ALL_EVENTS"
    if (event and IN_IGNORED == event) names += "IN_IGNORED"
    if (names.isEmpty()) names += "Unknown: $event"
    return names.joinToString("|")
}