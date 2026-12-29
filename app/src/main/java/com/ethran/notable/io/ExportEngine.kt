package com.ethran.notable.io

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Environment
import androidx.annotation.VisibleForTesting
import androidx.compose.ui.geometry.Offset
import androidx.core.net.toUri
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.datastore.A4_WIDTH
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.ensureNotMainThread
import com.ethran.notable.utils.flatMap
import com.ethran.notable.utils.fold
import com.ethran.notable.utils.onError
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/* ---------------------------- Public API ---------------------------- */

enum class ExportFormat { PDF, PNG, JPEG, XOPP }

sealed class ExportTarget {
    /** The pages of a notebook: all of them, or only the page IDs in [pageIds], in the notebook's order. */
    data class Book(val bookId: String, val pageIds: Set<String>? = null) : ExportTarget()
    data class Page(val pageId: String) : ExportTarget()
}

private const val MAX_RANGE_SUFFIX_LENGTH = 25
private const val PAGE_HASH_BYTES = 3
private const val XOPP_EXPORT_MIME_TYPE = "application/octet-stream"

/**
 * The (1-based page number, page ID) of each page of [bookPageIds] that [selectedIds] selects,
 * or of every page if [selectedIds] is null, in the notebook's order.
 */
internal fun selectPages(
    bookPageIds: List<String>,
    selectedIds: Set<String>?,
): List<Pair<Int, String>> =
    bookPageIds.mapIndexed { index, id -> index + 1 to id }
        .filter { (_, id) -> selectedIds == null || id in selectedIds }

/**
 * The file name of a book export of [pages]: [bookTitle], then the pages if not all of them
 * (`Title-p1-3_10`). When the range list would eat too much of the title, it shortens to the count
 * and a deterministic hash of the selected pages (`Title-25pages-a3f1c2`) so distinct subsets still
 * don't overwrite each other. The title is shortened so the final name stays within [maxLen].
 */
internal fun bookFileName(
    bookTitle: String,
    pages: Set<Int>?,
    maxLen: Int = MAX_FILE_NAME_LENGTH,
): String {
    if (pages.isNullOrEmpty()) return sanitizeFileName(bookTitle, maxLen)
    val rangeSuffix = "-p" + pageRuns(pages).joinToString("_") {
        if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}"
    }
    val suffix = if (rangeSuffix.length <= MAX_RANGE_SUFFIX_LENGTH) rangeSuffix
    else "-${pages.size}pages-${pageSetHash(pages)}"
    val titleBudget = (maxLen - suffix.length).coerceAtLeast(1)
    return sanitizeFileName(bookTitle, titleBudget) + suffix
}

private fun pageSetHash(pages: Set<Int>): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(pages.sorted().joinToString(",").toByteArray(Charsets.UTF_8))
    return digest.take(PAGE_HASH_BYTES).joinToString("") { "%02x".format(it) }
}

/**
 * Picks a free [File] in [parent] for [displayName]: `name.ext`, then `name (1).ext`, `name (2).ext`, …
 */
internal fun uniqueFile(parent: File, displayName: String): File {
    val initial = File(parent, displayName)
    if (!initial.exists()) return initial
    val dot = displayName.lastIndexOf('.')
    val base = if (dot > 0) displayName.substring(0, dot) else displayName
    val ext = if (dot > 0) displayName.substring(dot) else ""
    var index = 1
    while (true) {
        val candidate = File(parent, "$base ($index)$ext")
        if (!candidate.exists()) return candidate
        index++
    }
}

data class ExportOptions(
    val targetFolderUri: Uri? = null, // can be made to also get from it fileName.
    /**
     * Replaces an existing file of the same name. Defaults to `true` for the default
     * `Documents/notable` folder and `false` for user-chosen folders (which pick a free name).
     */
    val overwrite: Boolean = targetFolderUri == null,
    val fileName: String? = null,
    /** Whether PDF and image exports draw the page background; without it the ink is on white. */
    val includeBackground: Boolean = true,
)

/** [this] page drawn on a blank background. */
internal fun PageWithData.withoutBackground(): PageWithData =
    copy(page = page.copy(background = "blank", backgroundType = BackgroundType.Native.key))

@Singleton
class ExportEngine @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appRepository: AppRepository,
    private val pageRepo: PageRepository,
    private val bookRepo: BookRepository,
    private val pageContentRenderer: PageContentRenderer,
    private val appEventBus: AppEventBus,
    private val pageSaver: PageSaver,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationScope private val applicationScope: CoroutineScope
) {
    private val log = ShipBook.getLogger("ExportEngine")

    @Inject
    lateinit var xoppFile : XoppFile

    private sealed class ResolvedTarget {
        data class Book(
            val book: Notebook,
            val selected: List<Pair<Int, String>>,
            val hasPageFilter: Boolean,
        ) : ResolvedTarget()

        data class Page(val pageId: String) : ResolvedTarget()
    }

    suspend fun export(
        target: ExportTarget, format: ExportFormat, options: ExportOptions = ExportOptions()
    ): String {
        // Exporters read pages from the database, so it must have every edit made so far.
        pageSaver.saveAll().onError { return "Export cancelled: ${it.userMessage}" }
        // Resolve the book and selected pages once so naming and writing share the same snapshot,
        // and empty selections stop before opening or truncating any destination file.
        val resolved = when (target) {
            is ExportTarget.Book -> {
                val book = bookRepo.getById(target.bookId) ?: return "Book ID not found"
                val selected = selectPages(book.pageIds, target.pageIds)
                if (selected.isEmpty()) return "No pages to export"
                ResolvedTarget.Book(book, selected, hasPageFilter = target.pageIds != null)
            }

            is ExportTarget.Page -> ResolvedTarget.Page(target.pageId)
        }
        val (folderUri, baseFileName) = createFileNameAndFolder(resolved, options)
        return when (format) {
            ExportFormat.PDF -> exportAsPdf(resolved, folderUri, baseFileName, options)
            ExportFormat.PNG, ExportFormat.JPEG -> exportAsImages(
                resolved, folderUri, baseFileName, format, options
            )

            ExportFormat.XOPP -> exportAsXopp(resolved, folderUri, baseFileName, options)
        }
    }

    fun exportToLinkedFileAsync(bookId: String) {
        applicationScope.launch {
            val uriStr = try {
                bookRepo.getById(bookId)?.linkedExternalUri
            } catch (e: Exception) {
                appEventBus.emit(
                    AppEvent.LogMessage(
                        "exportToLinkedFileAsync",
                        "Error reading linked export path: ${e.message}"
                    )
                )
                return@launch
            }

            if (uriStr.isNullOrBlank()) return@launch

            try {
                log.i("Exporting book to linked file, uri: $uriStr")
                val target = ExportTarget.Book(bookId)
                // The file is written from the database, so without every edit saved it would be
                // overwritten with an older version of the book.
                pageSaver.saveAll()
                    .flatMap {
                        val (folderUri, fileName) = createFileNameAndFolder(
                            target,
                            ExportOptions(targetFolderUri = uriStr.toUri()),
                        )
                        writeFile(folderUri, "$fileName.xopp", XOPP_EXPORT_MIME_TYPE, overwrite = true) { out ->
                            xoppFile.writeToXoppStream(target, out)
                        }
                    }
                    .fold(
                        onSuccess = { log.i("Linked export finished") },
                        onError = {
                            appEventBus.emit(
                                AppEvent.LogMessage("exportToLinkedFileAsync", "Linked file not updated: ${it.userMessage}")
                            )
                        },
                    )
            } catch (e: Exception) {
                appEventBus.emit(
                    AppEvent.LogMessage(
                        "exportToLinkedFileAsync",
                        "Error exporting linked file: ${e.message}"
                    )
                )
            }
        }
    }


    /* -------------------- PDF EXPORT -------------------- */

    private suspend fun exportAsPdf(
        target: ResolvedTarget, folderUri: Uri, baseFileName: String, options: ExportOptions
    ): String {
        val writeAction: suspend (OutputStream) -> Unit = when (target) {
            is ResolvedTarget.Book -> { out ->
                PdfDocument().use { doc ->
                    target.selected.forEachIndexed { index, (_, pageId) ->
                        writePageToPdfDocument(doc, pageId, pageNumber = index + 1, options.includeBackground)
                    }
                    doc.writeTo(out)
                }
            }

            is ResolvedTarget.Page -> { out ->
                PdfDocument().use { doc ->
                    writePageToPdfDocument(doc, target.pageId, pageNumber = 1, options.includeBackground)
                    doc.writeTo(out)
                }
            }
        }

        return saveStream(
            folderUri = folderUri,
            fileName = baseFileName,
            extension = "pdf",
            mimeType = "application/pdf",
            writer = writeAction,
            overwrite = options.overwrite
        )
    }

    /* -------------------- IMAGE EXPORT (PNG / JPEG) -------------------- */

    private suspend fun exportAsImages(
        target: ResolvedTarget,
        folderUri: Uri,
        baseFileName: String,
        format: ExportFormat,
        options: ExportOptions
    ): String {
        val (ext, mime, compressFormat) = when (format) {
            ExportFormat.PNG -> Triple("png", "image/png", Bitmap.CompressFormat.PNG)
            ExportFormat.JPEG -> Triple("jpg", "image/jpeg", Bitmap.CompressFormat.JPEG)
            ExportFormat.PDF, ExportFormat.XOPP -> error("$format is not an image format")
        }

        when (target) {
            is ResolvedTarget.Page -> {
                val pageId = target.pageId
                val bitmap = renderFullPage(pageId, options.includeBackground)
                val saved = bitmap.useAndRecycle { bmp ->
                    val bytes = bmp.toBytes(compressFormat)
                    saveBytes(
                        folderUri, baseFileName,
                        ext, mime, options.overwrite, bytes
                    )
                }
                return saved.fold(
                    onSuccess = { name -> "Page exported: $name" },
                    onError = { it.userMessage },
                )
            }

            is ResolvedTarget.Book -> {
                // Export each page separately (same folder = book title)
                val rawPrefix = options.fileName?.trim()?.takeIf { it.isNotBlank() } ?: target.book.title
                target.selected.forEach { (number, pageId) ->
                    val fileName = pageFileName(rawPrefix, number)
                    val bitmap = renderFullPage(pageId, options.includeBackground)
                    val saved = bitmap.useAndRecycle { bmp ->
                        val bytes = bmp.toBytes(compressFormat)
                        saveBytes(folderUri, fileName, ext, mime, options.overwrite, bytes)
                    }
                    saved.onError { return "Book export stopped at page $number: ${it.userMessage}" }
                }
                return "Book exported: ${target.book.title} (${target.selected.size} pages)"
            }
        }
    }

    private suspend fun renderFullPage(pageId: String, includeBackground: Boolean): Bitmap {
        if (includeBackground) return pageContentRenderer.renderPageBitmap(pageId, RenderTarget.Full)
        val data = pageContentRenderer.loadPageContent(pageId)
            ?: throw IllegalArgumentException("Page with id $pageId not found")
        return pageContentRenderer.renderPageBitmap(data.withoutBackground(), RenderTarget.Full, BackgroundType.Native)
    }

    /* -------------------- XOPP export -------------------- */

    private suspend fun exportAsXopp(
        target: ResolvedTarget,
        folderUri: Uri,
        baseFileName: String,
        options: ExportOptions
    ): String {
        val pageIds = when (target) {
            is ResolvedTarget.Book -> target.selected.map { it.second }
            is ResolvedTarget.Page -> listOf(target.pageId)
        }
        return saveStream(
            extension = "xopp",
            folderUri = folderUri,
            fileName = baseFileName,
            // Generic binary MIME type so SAF preserves `.xopp` when appending ` (1)` to duplicate names.
            mimeType = XOPP_EXPORT_MIME_TYPE,
            overwrite = options.overwrite
        ) { out ->
            xoppFile.writePagesToXoppStream(pageIds, out)
        }
    }

    /* -------------------- File naming and folder path -------------------- */

    /**
     * Returns: Pair(folderUri, fileNameWithoutExtension)
     *
     * Rules:
     *  Book export:
     *      folder: Documents/notable/<folderHierarchy>/BookTitle
     *      file:   BookTitle
     *
     *  Page export (belongs to a book):
     *      folder: Documents/notable/<folderHierarchy>/BookTitle
     *      file:   BookTitle-p<PageNumber>   (falls back to BookTitle-p? if no number)
     *
     *  Page export (no book = quick page):
     *      folder: Documents/notable/<folderHierarchyFromPageParent?>
     *      file:   quickpage-<timestamp>
     *
     * - If options.saveToUri is provided, it must point to a directory (tree/document folder Uri or file:// directory).
     */
    suspend fun createFileNameAndFolder(
        target: ExportTarget, options: ExportOptions
    ): Pair<Uri, String> {
        val fileName = sanitizeFileName(
            options.fileName?.trim()?.takeIf { it.isNotBlank() } ?: createFileName(target)
        )
        return resolveExportFolder(options) { createSubfolderName(target) } to fileName
    }

    private suspend fun createFileNameAndFolder(
        target: ResolvedTarget, options: ExportOptions
    ): Pair<Uri, String> {
        val defaultName = when (target) {
            is ResolvedTarget.Book -> {
                val pageNumbers = if (target.hasPageFilter) {
                    target.selected.map { it.first }.toSet()
                } else {
                    null
                }
                bookFileName(target.book.title, pageNumbers)
            }

            is ResolvedTarget.Page -> createFileName(ExportTarget.Page(target.pageId))
        }
        val fileName = sanitizeFileName(
            options.fileName?.trim()?.takeIf { it.isNotBlank() } ?: defaultName
        )
        val folderUri = resolveExportFolder(options) {
            when (target) {
                is ResolvedTarget.Book -> subfolderForBook(target.book)
                is ResolvedTarget.Page -> createSubfolderName(ExportTarget.Page(target.pageId))
            }
        }
        return folderUri to fileName
    }

    private suspend fun resolveExportFolder(
        options: ExportOptions,
        defaultSubfolder: suspend () -> String,
    ): Uri {
        // If caller provided a directory Uri, accept both SAF directory and file:// directory.
        options.targetFolderUri?.let { provided ->
            if (!isDirectoryUri(provided) && !isFileDirectory(provided)) {
                throw IllegalArgumentException(
                    "ExportOptions.targetFolderUri must point to a directory (SAF tree/document folder or file:// directory). Maybe folder was deleted?"
                )
            }
            return provided
        }

        // Default export directory under Documents/notable/<subfolder>
        return getDefaultExportDirectoryUri(defaultSubfolder())
    }

    private suspend fun buildFolderPath(parentFolderId: String?): String =
        appRepository.folderRepository.getFolderPath(parentFolderId)
            .joinToString("/") { folder -> sanitizeFileName(folder.title) }

    private suspend fun subfolderForBook(book: Notebook): String {
        val basePath = buildFolderPath(book.parentFolderId)
        return listOfNotNull(basePath.takeIf { it.isNotEmpty() }, sanitizeFileName(book.title))
            .joinToString("/")
    }

    /**
     * Builds a subfolder path relative to the "notable" export root.
     *
     * Rules:
     * - Book, and page in a book: folder hierarchy + a folder for the book itself.
     * - Page (Quick Page): folder hierarchy of the page.
     *
     * @return A path without leading/trailing slashes, or an empty string.
     */
    suspend fun createSubfolderName(target: ExportTarget): String {
        return when (target) {
            is ExportTarget.Book -> {
                val book = bookRepo.getById(target.bookId)
                    ?: run { log.e("Book ID not found"); return "" }
                subfolderForBook(book)
            }

            is ExportTarget.Page -> {
                val page = pageRepo.getById(target.pageId)
                    ?: run { log.e("Page ID not found"); return "" }

                // Check if the page belongs to a book.
                val book = page.notebookId?.let { bookRepo.getById(it) }

                if (book != null) {
                    // Page is inside a book: create path from the book's hierarchy + book title.
                    subfolderForBook(book)
                } else {
                    // This is a "Quick Page": use its own folder hierarchy.
                    buildFolderPath(page.parentFolderId)
                }
            }
        }
    }


    // Create a default directory Uri under Documents/notable/<subfolderPath> using file:// scheme.
    private fun getDefaultExportDirectoryUri(subfolderPath: String): Uri {
        val documentsDir =
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS)

        val targetPath = listOfNotBlank("notable", subfolderPath).joinToString(File.separator)
        val dir = File(documentsDir, targetPath)
        if (!dir.exists()) dir.mkdirs()
        return dir.toUri()
    }

    /**
     * Returns: fileNameWithoutExtension
     *
     * Book export: BookTitle
     * Page export in book: BookTitle-p<PageNumber> (or p?)
     * Quick page: quickpage-<timestamp>
     */
    suspend fun createFileName(target: ExportTarget): String {
        return when (target) {
            is ExportTarget.Book -> {
                val book =
                    bookRepo.getById(target.bookId) ?: run { log.e("Book ID not found"); return "" }
                val pageNumbers = target.pageIds?.let { ids ->
                    selectPages(book.pageIds, ids).map { it.first }.toSet()
                }
                bookFileName(book.title, pageNumbers)
            }

            is ExportTarget.Page -> {
                val page =
                    pageRepo.getById(target.pageId) ?: run { log.e("Page ID not found"); return "" }

                val book = page.notebookId?.let { bookRepo.getById(it) }

                if (book != null) {
                    // Page inside a book
                    pageFileName(book.title, appRepository.getPageNumber(book.id, page.id) + 1)
                } else {
                    val timeStamp = getReadableUtcTimestamp()
                    "quickpage-$timeStamp"
                }
            }
        }
    }

    /* -------------------- Shared Drawing & PDF Helpers -------------------- */

    @VisibleForTesting
    internal suspend fun writePageToPdfDocument(
        doc: PdfDocument,
        pageId: String,
        pageNumber: Int,
        includeBackground: Boolean = true,
    ) {
        ensureNotMainThread("ExportPdf")
        val loaded = pageContentRenderer.loadPageContent(pageId) ?: return
        val data = if (includeBackground) loaded else loaded.withoutBackground()
        val (width, height) = exportSize(data)
        val scale = exportScale(width)
        // A page with a sheet is one PDF page of its sheet; an infinite page is cut into A4 pages if set.
        val parts = if (data.page.sheet == null && GlobalAppSettings.current.paginatePdf) a4PdfPages(width, contentBottom(data))
        else listOf(onePdfPage(width, height))
        parts.forEachIndexed { i, part ->
            val page = doc.startPage(PdfDocument.PageInfo.Builder(A4_WIDTH, part.heightPt, pageNumber + i).create())
            pageContentRenderer.drawPage(
                canvas = page.canvas,
                data = data,
                scroll = Offset(0f, part.topPx),
                scaleFactor = scale,
                resolvedBackground = if (includeBackground) null else BackgroundType.Native,
            )
            doc.finishPage(page)
        }
    }


    /* -------------------- Saving Helpers -------------------- */

    /**
     * Saves a raw [ByteArray] to a file.
     *
     * @param folderUri The URI of the directory where the file will be saved.
     *                  Can be a `file://` URI or a Storage Access Framework (SAF) tree/document URI.
     * @param fileName The name of the file, without the extension.
     * @param extension The file extension (e.g., "png", "jpg").
     * @param mimeType The MIME type of the file (e.g., "image/png").
     * @param overwrite If `true`, any existing file with the same name will be replaced.
     * @param bytes The raw byte data to write to the file.
     * @return Success, or the error that stopped the write.
     */
    private suspend fun saveBytes(
        folderUri: Uri,
        fileName: String,
        extension: String,
        mimeType: String,
        overwrite: Boolean,
        bytes: ByteArray
    ): AppResult<String, DomainError> =
        writeFile(folderUri, "$fileName.$extension", mimeType, overwrite) { out -> out.write(bytes) }

    /**
     * A convenience wrapper around [saveInternal] that accepts a suspendable [writer] lambda
     * to write content to an [OutputStream].
     *
     * @param folderUri The URI of the directory where the file will be saved.
     *                  Can be a `file://` URI or a Storage Access Framework (SAF) tree/document URI.
     * @param fileName The base name of the file, without the extension.
     * @param extension The file extension (e.g., "pdf", "png").
     * @param mimeType The MIME type of the file (e.g., "application/pdf").
     * @param overwrite If `true`, any existing file with the same name will be replaced.
     * @param writer A suspendable lambda that receives an [OutputStream] to write the file content into.
     * @return A user-facing message indicating the result of the save operation (e.g., "Saved file.pdf" or "Error saving...").
     */
    private suspend fun saveStream(
        folderUri: Uri,
        fileName: String,
        extension: String,
        mimeType: String,
        overwrite: Boolean,
        writer: suspend (OutputStream) -> Unit
    ): String = saveInternal(
        folderUri = folderUri,
        fileName = fileName,
        extension = extension,
        mimeType = mimeType,
        overwrite = overwrite,
        writer = writer
    )

    private suspend fun saveInternal(
        folderUri: Uri,
        fileName: String,
        extension: String,
        mimeType: String,
        overwrite: Boolean,
        writer: suspend (OutputStream) -> Unit
    ): String {
        val displayName = if (extension.isBlank()) fileName else "$fileName.$extension"
        return writeFile(folderUri, displayName, mimeType, overwrite, writer)
            .fold(onSuccess = { savedName -> "Saved $savedName" }, onError = { it.userMessage })
    }

    /**
     * Writes [displayName] into [folderUri] and returns the saved file's display name (which may
     * differ when [overwrite] is false and the provider picks a free name). Handles both directory types:
     * - SAF directory Uris (tree/document) via DocumentsContract
     * - file:// directory Uris via java.io.File
     */
    private suspend fun writeFile(
        folderUri: Uri,
        displayName: String,
        mimeType: String,
        overwrite: Boolean,
        writer: suspend (OutputStream) -> Unit
    ): AppResult<String, DomainError> = withContext(ioDispatcher) {
        try {
            val dest = createOrGetFileInDir(folderUri, displayName, mimeType, overwrite)
                ?: throw IOException(
                    "Unable to create or access destination file in target directory, $folderUri, file: $displayName"
                )

            val savedName = when (dest.scheme) {
                ContentResolver.SCHEME_CONTENT -> {
                    val resolver = context.contentResolver
                    // "wt" truncates on Android 10+; plain "w" leaves trailing bytes of an older file.
                    resolver.openOutputStream(dest, "wt")?.use { out -> writer(out) }
                        ?: throw IOException("Failed to open output stream for $displayName")
                    getDisplayName(context, dest) ?: displayName
                }

                "file" -> {
                    val file = File(requireNotNull(dest.path) { "Missing file path" })
                    FileOutputStream(file, false).use { out -> writer(out) }
                    file.name
                }

                else -> throw IOException("Unsupported Uri scheme: ${dest.scheme}")
            }
            AppResult.Success(savedName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: OutOfMemoryError) {
            log.e("Save error (OOM): ${e.message}")
            AppResult.Error(DomainError.FileError("Not enough memory to save $displayName"))
        } catch (e: Exception) {
            log.e("Save error: ${e.message}")
            AppResult.Error(DomainError.FileError("Error saving $displayName: ${e.message}"))
        }
    }


    /* -------------------- Utilities -------------------- */

    /**
     * Gets the current time in UTC and formats it into a human-readable, filename-safe string.
     * Example output: "2025-10-11_21-48"
     */
    fun getReadableUtcTimestamp(): String {
        val currentUtcTime = ZonedDateTime.now()
        val formatter = DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm")
        return currentUtcTime.format(formatter)
    }

    // Accepts SAF tree/document directory Uris OR file:// directory Uris
    private fun isDirectoryUri(uri: Uri): Boolean {
        // SAF tree directory
        if (android.provider.DocumentsContract.isTreeUri(uri)) return true

        // SAF document directory
        if (android.provider.DocumentsContract.isDocumentUri(context, uri)) {
            val resolver = context.contentResolver
            resolver.query(
                uri,
                arrayOf(android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE),
                null,
                null,
                null
            )?.use { c ->
                if (c.moveToFirst()) {
                    val mime = c.getString(0)
                    if (mime == android.provider.DocumentsContract.Document.MIME_TYPE_DIR) {
                        return true
                    }
                }
            }
        }
        // file:// directory
        return isFileDirectory(uri)
    }

    private fun isFileDirectory(uri: Uri): Boolean {
        if (uri.scheme != "file") return false
        val path = uri.path ?: return false
        return File(path).isDirectory
    }

    /**
     * Create or get a file inside a directory Uri.
     * - For SAF directories: uses DocumentsContract and returns a content:// document Uri
     * - For file directories: creates a java.io.File and returns file:// Uri
     */
    private fun createOrGetFileInDir(
        dirUri: Uri, displayName: String, mimeType: String, overwrite: Boolean
    ): Uri? {
        return when {
            // SAF tree/doc directory
            android.provider.DocumentsContract.isTreeUri(dirUri) || android.provider.DocumentsContract.isDocumentUri(
                context,
                dirUri
            ) -> {
                createOrGetSafChild(dirUri, displayName, mimeType, overwrite)
            }

            // file:// directory
            isFileDirectory(dirUri) -> {
                val parent = File(requireNotNull(dirUri.path))
                if (!parent.exists()) parent.mkdirs()
                val target = if (overwrite) File(parent, displayName) else uniqueFile(parent, displayName)
                if (overwrite && target.exists() && !target.delete()) {
                    log.w("Failed to delete existing file for overwrite: ${target.absolutePath}")
                }
                try {
                    if (target.parentFile?.exists() != true) target.parentFile?.mkdirs()
                    if (!target.exists()) target.createNewFile()
                    target.toUri()
                } catch (e: Exception) {
                    log.e("File create failed: ${e.message}")
                    null
                }
            }

            else -> null
        }
    }

    private fun createOrGetSafChild(
        dirUri: Uri, displayName: String, mimeType: String, overwrite: Boolean
    ): Uri? {
        val resolver = context.contentResolver

        val parentDocUri: Uri
        val childrenUri: Uri
        val buildChildDocUri: (String) -> Uri

        if (android.provider.DocumentsContract.isTreeUri(dirUri)) {
            val treeDocId = android.provider.DocumentsContract.getTreeDocumentId(dirUri)
            parentDocUri =
                android.provider.DocumentsContract.buildDocumentUriUsingTree(dirUri, treeDocId)
            childrenUri =
                android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(
                    dirUri,
                    treeDocId
                )
            buildChildDocUri = { docId ->
                android.provider.DocumentsContract.buildDocumentUriUsingTree(dirUri, docId)
            }
        } else {
            val docId = android.provider.DocumentsContract.getDocumentId(dirUri)
            parentDocUri = dirUri
            childrenUri =
                android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(dirUri, docId)
            buildChildDocUri = { childDocId ->
                android.provider.DocumentsContract.buildDocumentUriUsingTree(dirUri, childDocId)
            }
        }

        if (overwrite) {
            var existingChildUri: Uri? = null
            resolver.query(
                childrenUri,
                arrayOf(
                    android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME
                ),
                null, null, null
            )?.use { cursor ->
                val idIdx =
                    cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx =
                    cursor.getColumnIndexOrThrow(android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameIdx)
                    if (name == displayName) {
                        val childDocId = cursor.getString(idIdx)
                        existingChildUri = buildChildDocUri(childDocId)
                        break
                    }
                }
            }

            if (existingChildUri != null) {
                try {
                    if (!android.provider.DocumentsContract.deleteDocument(resolver, existingChildUri)) {
                        log.w("Failed to delete existing document before overwrite: $existingChildUri")
                    }
                } catch (e: Exception) {
                    log.w("Failed to delete existing document before overwrite: ${e.message}")
                }
            }
        }

        // When overwrite is false, skip searching for an existing child so createDocument picks a free name.
        return try {
            android.provider.DocumentsContract.createDocument(
                resolver,
                parentDocUri,
                mimeType,
                displayName
            )
        } catch (e: Exception) {
            log.e("createDocument failed: ${e.message}")
            null
        }
    }

    private fun Bitmap.toBytes(format: Bitmap.CompressFormat, quality: Int = 100): ByteArray {
        val bos = ByteArrayOutputStream()
        check(compress(format, quality, bos)) { "Could not encode the page as $format" }
        return bos.toByteArray()
    }

    private inline fun <T> Bitmap.useAndRecycle(block: (Bitmap) -> T): T {
        try {
            return block(this)
        } finally {
            try {
                recycle()
            } catch (_: Exception) {
            }
        }
    }

    // Simple PdfDocument.use extension
    private inline fun PdfDocument.use(block: (PdfDocument) -> Unit) {
        try {
            block(this)
        } finally {
            try {
                close()
            } catch (_: Exception) {
            }
        }
    }

    private fun listOfNotBlank(vararg parts: String): List<String> =
        parts.filter { it.isNotBlank() }

}
