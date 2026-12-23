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
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

/* ---------------------------- Public API ---------------------------- */

enum class ExportFormat { PDF, PNG, JPEG, XOPP }

sealed class ExportTarget {
    /** The pages of a notebook: all of them, or only the 1-based page numbers in [pages]. */
    data class Book(val bookId: String, val pages: Set<Int>? = null) : ExportTarget()
    data class Page(val pageId: String) : ExportTarget()
}

/** The (1-based page number, page ID) of each page of [pageIds] that [pages] selects, or of every page if it's null. */
internal fun selectPages(pageIds: List<String>, pages: Set<Int>?): List<Pair<Int, String>> =
    pageIds.mapIndexed { index, id -> index + 1 to id }
        .filter { (number, _) -> pages == null || number in pages }

/**
 * The file name of a book export of [pages]: [title], then the pages if not all of them ("Title-p1-3_10").
 * The title is shortened so the name fits in [maxLen] and keeps its page suffix.
 */
internal fun bookFileName(title: String, pages: Set<Int>?, maxLen: Int = 80): String {
    if (pages.isNullOrEmpty()) return title
    val suffix = "-p" + pageRuns(pages).joinToString("_") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }
    return title.take((maxLen - suffix.length).coerceAtLeast(0)).trimEnd() + suffix
}

data class ExportOptions(
    val targetFolderUri: Uri? = null, // can be made to also get from it fileName.
    val overwrite: Boolean = false,   // TODO: Fix it -- for now it does not work correctly (it overwrites the files too often)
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

    suspend fun export(
        target: ExportTarget, format: ExportFormat, options: ExportOptions = ExportOptions()
    ): String {
        // Exporters read pages from the database, so it must have every edit made so far.
        pageSaver.saveAll().onError { return "Export cancelled: ${it.userMessage}" }
        // prepare file name and folder
        val (folderUri, baseFileName) = createFileNameAndFolder(target, options)
        // TODO: Retrieve all necessary data from the target, so that specific format exporter does not need to handle reading from db.
        //       For book it should be done page by page.
        return when (format) {
            ExportFormat.PDF -> exportAsPdf(target, folderUri, baseFileName, options)
            ExportFormat.PNG, ExportFormat.JPEG -> exportAsImages(
                target, folderUri, baseFileName, format, options
            )

            ExportFormat.XOPP -> exportAsXopp(target, folderUri, baseFileName, options)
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
                        writeFile(folderUri, "$fileName.xopp", "application/x-xopp", overwrite = true) { out ->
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
        target: ExportTarget, folderUri: Uri, baseFileName: String, options: ExportOptions
    ): String {
        val writeAction: suspend (OutputStream) -> Unit
        when (target) {
            is ExportTarget.Book -> {
                val book = bookRepo.getById(target.bookId) ?: return "Book ID not found"
                writeAction = { out ->
                    PdfDocument().use { doc ->
                        selectPages(book.pageIds, target.pages).forEachIndexed { index, (_, pageId) ->
                            writePageToPdfDocument(doc, pageId, pageNumber = index + 1, options.includeBackground)
                        }
                        doc.writeTo(out)
                    }
                }
            }

            is ExportTarget.Page -> {
                writeAction = { out ->
                    PdfDocument().use { doc ->
                        writePageToPdfDocument(doc, target.pageId, pageNumber = 1, options.includeBackground)
                        doc.writeTo(out)
                    }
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
        target: ExportTarget,
        folderUri: Uri,
        baseFileName: String,
        format: ExportFormat,
        options: ExportOptions
    ): String {
        val (ext, mime, compressFormat) = when (format) {
            ExportFormat.PNG -> Triple("png", "image/png", Bitmap.CompressFormat.PNG)
            ExportFormat.JPEG -> Triple("jpg", "image/jpeg", Bitmap.CompressFormat.JPEG)
            else -> error("Unsupported image format")
        }

        when (target) {
            is ExportTarget.Page -> {
                val pageId = target.pageId
                val bitmap = renderFullPage(pageId, options.includeBackground)
                bitmap.useAndRecycle { bmp ->
                    val bytes = bmp.toBytes(compressFormat)
                    saveBytes(
                        folderUri, baseFileName,
                        ext, mime, options.overwrite, bytes
                    )
                }
                return "Page exported: $baseFileName.$ext"
            }

            is ExportTarget.Book -> {
                val book = bookRepo.getById(target.bookId) ?: return "Book ID not found"
                // Export each page separately (same folder = book title)
                val prefix = sanitizeFileName(options.fileName?.trim()?.takeIf { it.isNotBlank() } ?: book.title)
                val selected = selectPages(book.pageIds, target.pages)
                selected.forEach { (number, pageId) ->
                    val fileName = "$prefix-p$number"
                    val bitmap = renderFullPage(pageId, options.includeBackground)
                    bitmap.useAndRecycle { bmp ->
                        val bytes = bmp.toBytes(compressFormat)
                        saveBytes(folderUri, fileName, ext, mime, options.overwrite, bytes)
                    }
                }
                return "Book exported: ${book.title} (${selected.size} pages)"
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
        target: ExportTarget,
        folderUri: Uri,
        baseFileName: String,
        options: ExportOptions
    ): String {
        return saveStream(
            extension = "xopp",
            folderUri = folderUri,
            fileName = baseFileName,
            mimeType = "application/x-xopp",
            overwrite = options.overwrite
        ) { out ->
            xoppFile.writeToXoppStream(target, out)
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
        val fileName =
            sanitizeFileName(options.fileName?.trim()?.takeIf { it.isNotBlank() } ?: createFileName(
                target
            ))

        // If caller provided a directory Uri, accept both SAF directory and file:// directory.
        options.targetFolderUri?.let { provided ->
            if (!isDirectoryUri(provided) && !isFileDirectory(provided)) {
                throw IllegalArgumentException(
                    "ExportOptions.targetFolderUri must point to a directory (SAF tree/document folder or file:// directory). Maybe folder was deleted?"
                )
            }
            return provided to fileName
        }

        // Default export directory under Documents/notable/<subfolder>
        val subfolderPath = createSubfolderName(target)
        val folderUri = getDefaultExportDirectoryUri(subfolderPath)
        return folderUri to fileName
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
        suspend fun buildFolderPath(parentFolderId: String?): String =
            appRepository.folderRepository.getFolderPath(parentFolderId)
                .joinToString("/") { folder -> sanitizeFileName(folder.title) }

        return when (target) {
            is ExportTarget.Book -> {
                val book = bookRepo.getById(target.bookId)
                    ?: run { log.e("Book ID not found"); return "" }

                val basePath = buildFolderPath(book.parentFolderId)
                listOfNotNull(basePath.takeIf { it.isNotEmpty() }, sanitizeFileName(book.title))
                    .joinToString("/")
            }

            is ExportTarget.Page -> {
                val page = pageRepo.getById(target.pageId)
                    ?: run { log.e("Page ID not found"); return "" }

                // Check if the page belongs to a book.
                val book = page.notebookId?.let { bookRepo.getById(it) }

                if (book != null) {
                    // Page is inside a book: create path from the book's hierarchy + book title.
                    val basePath = buildFolderPath(book.parentFolderId)
                    val bookTitleFolder = sanitizeFileName(book.title)
                    listOfNotNull(basePath.takeIf { it.isNotEmpty() }, bookTitleFolder)
                        .joinToString("/")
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
                bookFileName(sanitizeFileName(book.title), target.pages)
            }

            is ExportTarget.Page -> {
                val page =
                    pageRepo.getById(target.pageId) ?: run { log.e("Page ID not found"); return "" }

                val book = page.notebookId?.let { bookRepo.getById(it) }

                if (book != null) {
                    // Page inside a book
                    val bookTitle = sanitizeFileName(book.title)
                    val pageNumber = appRepository.getPageNumber(book.id, page.id) + 1
                    val pageToken = if (pageNumber >= 1) "p$pageNumber" else "p_"
                    "$bookTitle-$pageToken"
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
        doc: PdfDocument, pageId: String, pageNumber: Int, includeBackground: Boolean = true,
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
     * A convenience wrapper around [saveInternal] to save a raw [ByteArray] to a file.
     *
     * @param folderUri The URI of the directory where the file will be saved.
     *                  Can be a `file://` URI or a Storage Access Framework (SAF) tree/document URI.
     * @param fileName The name of the file, without the extension.
     * @param extension The file extension (e.g., "png", "jpg").
     * @param mimeType The MIME type of the file (e.g., "image/png").
     * @param overwrite If `true`, any existing file with the same name will be replaced.
     * @param bytes The raw byte data to write to the file.
     * @return A [String] indicating the result of the save operation, typically a success or error message.
     */
    private suspend fun saveBytes(
        folderUri: Uri,
        fileName: String,
        extension: String,
        mimeType: String,
        overwrite: Boolean,
        bytes: ByteArray
    ): String = saveInternal(
        folderUri = folderUri,
        fileName = fileName,
        extension = extension,
        mimeType = mimeType,
        overwrite = overwrite
    ) { out -> out.write(bytes) }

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
            .fold(onSuccess = { "Saved $displayName" }, onError = { it.userMessage })
    }

    /**
     * Writes [displayName] into [folderUri]. Handles both directory types:
     * - SAF directory Uris (tree/document) via DocumentsContract
     * - file:// directory Uris via java.io.File
     */
    private suspend fun writeFile(
        folderUri: Uri,
        displayName: String,
        mimeType: String,
        overwrite: Boolean,
        writer: suspend (OutputStream) -> Unit
    ): AppResult<Unit, DomainError> = withContext(ioDispatcher) {
        try {
            val dest = createOrGetFileInDir(folderUri, displayName, mimeType, overwrite)
                ?: throw IOException(
                    "Unable to create or access destination file in target directory, $folderUri, file: $displayName"
                )

            when (dest.scheme) {
                ContentResolver.SCHEME_CONTENT -> {
                    val resolver = context.contentResolver
                    resolver.openOutputStream(dest, "w")?.use { out -> writer(out) }
                        ?: throw IOException("Failed to open output stream for $displayName")
                }

                "file" -> {
                    val file = File(requireNotNull(dest.path) { "Missing file path" })
                    FileOutputStream(file, false).use { out -> writer(out) }
                }

                else -> throw IOException("Unsupported Uri scheme: ${dest.scheme}")
            }
            AppResult.Success(Unit)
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
                val target = File(parent, displayName)
                if (target.exists()) {
                    if (overwrite) {
                        if (!target.delete()) {
                            log.w("Failed to delete existing file for overwrite: ${target.absolutePath}")
                        }
                    } else {
                        return target.toUri()
                    }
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
            if (overwrite) {
                try {
                    android.provider.DocumentsContract.deleteDocument(resolver, existingChildUri)
                } catch (e: Exception) {
                    log.w("Failed to delete existing document before overwrite: ${e.message}")
                }
            } else {
                return existingChildUri
            }
        }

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
        this.compress(format, quality, bos)
        return bos.toByteArray()
    }

    private inline fun Bitmap.useAndRecycle(block: (Bitmap) -> Unit) {
        try {
            block(this)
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
