package com.ethran.notable.io

import android.content.Context
import android.net.Uri
import androidx.annotation.WorkerThread
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.ImageRepository
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.db.StrokeRepository
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.plus
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import javax.inject.Inject


/**
 * Defines the strategy to resolve conflicts when importing a book that already exists in the database.
 */
enum class ImportConflictStrategy {
    /** If a book with the same ID exists, overwrite it completely with the imported file. */
    OVERWRITE,

    /** On conflicts, merge changes, choosing the most recent change based on timestamps. */
    MERGE_TIME_BASED,

    /** On conflicts, prioritize the version of the data already in the database. */
    PRIORITIZE_DATABASE,

    /** On conflicts, prioritize the version of the data from the imported file. */
    PRIORITIZE_FILE,

    /** If conflicts are found, ask the user for resolution (not implemented). */
    ASK
}

/**
 * Configuration options for an import operation.
 * @param saveToBookId If specified, attempts to save the imported data into an existing book with this ID. If null, a new book is created.
 * @param folderId If specified, the new notebook will be created in this folder.
 * @param conflictStrategy The strategy to use for resolving conflicts.
 * @param linkToExternalFile If true, the app will link to the original file URI instead of copying it. This is applicable for file types like PDF.
 * @param fileType If specified, the app will only import files of this type.
 * @param bookTitle If specified, the filename will be overwritten to this value.
 */
data class ImportOptions(
    val saveToBookId: String? = null,
    val folderId: String? = null,
    val conflictStrategy: ImportConflictStrategy? = null,
    val linkToExternalFile: Boolean = false,
    val fileType: String? = null,
    val bookTitle: String? = null
)


/**
 * The engine responsible for handling the logic of importing files into the app.
 * It is agnostic of the UI and operates on URIs provided to it.
 */
class ImportEngine @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageRepo: PageRepository,
    private val bookRepo: BookRepository,
    private val strokeRepo: StrokeRepository,
    private val imageRepo: ImageRepository,
    private val appEventBus: AppEventBus
) {
    private val log = ShipBook.getLogger("ImportEngine")

    @Inject
    lateinit var xoppFile: XoppFile

    /**
     * Imports a notebook from the given URI. It recognizes the file type and
     * executes the correct import function.
     *
     * @param uri The URI of the file to import.
     * @param options The options for the import process.
     * @return An [String] indicating success or failure.
     */
    @WorkerThread
    suspend fun import(
        uri: Uri,
        options: ImportOptions = ImportOptions()
    ): AppResult<List<String>, DomainError> {
        val mimeType = context.contentResolver.getType(uri)
        if (options.fileType != null && mimeType != options.fileType)
            return AppResult.Error(DomainError.UnexpectedState("File type mismatch. Expected: ${options.fileType}, Actual: $mimeType"))

        val fileName = getFileName(uri)
        // The extension comes off before sanitizing, which trims the end and caps the length.
        val bookTitle = sanitizeNotebookName(withoutExtension(options.bookTitle ?: fileName))
        log.d("Starting import for uri: $uri, mimeType: $mimeType, fileName: $fileName, title: $bookTitle")

        if (options.saveToBookId != null)
            TODO("Implement logic to save into an existing book (ID: ${options.saveToBookId})")

        val optionsWithTitle = options.copy(
            bookTitle = bookTitle,
        )

        // The type comes from the file's own name, never from a title given in the options.
        return when {
            XoppFile.isXoppFile(mimeType, fileName) -> handleImportXopp(uri, optionsWithTitle)
            isPdfFile(mimeType, fileName) -> handleImportPDF(uri, optionsWithTitle)
            else -> {
                val errorMessage = "Unsupported file type: $mimeType"
                log.w(errorMessage)
                AppResult.Error(DomainError.UnexpectedState(errorMessage))
            }
        }
    }

    private suspend fun handleImportXopp(
        uri: Uri,
        options: ImportOptions
    ): AppResult<List<String>, DomainError> {
        log.d("Importing Xopp file...")
        require(options.bookTitle != null) { "bookTitle cannot be null when importing Xopp file" }
        val book = Notebook(
            title = options.bookTitle,
            parentFolderId = options.folderId,
            defaultBackground = "blank",
            defaultBackgroundType = BackgroundType.Native.key
        )
        bookRepo.createEmpty(book)

        val importedPageIds = mutableListOf<String>()
        var persistentError: DomainError? = null

        xoppFile.importBook(
            uri = uri,
            onPageCreated = { page ->
                try {
                    // TODO: Handle conflicts with existing pages.
                    pageRepo.create(page.copy(notebookId = book.id))
                    bookRepo.addPage(book.id, page.id)
                    importedPageIds.add(page.id)
                } catch (e: Exception) {
                    val errMessage = "Failed to import page ${page.id}: ${e.message}"
                    appEventBus.emit(AppEvent.LogMessage("importBook", errMessage))
                    val error = DomainError.DatabaseError(errMessage)
                    persistentError = persistentError?.let { it + error } ?: error
                }
            },
            onStrokeBatch = { strokes ->
                try {
                    strokeRepo.create(strokes)
                } catch (e: Exception) {
                    val errMessage = "Failed to import stroke batch: ${e.message}"
                    appEventBus.emit(AppEvent.LogMessage("importBook", errMessage))
                    val error = DomainError.DatabaseError(errMessage)
                    persistentError = persistentError?.let { it + error } ?: error
                }
            },
            onPageFinalized = { pageId, images ->
                try {
                    imageRepo.create(images)
                } catch (e: Exception) {
                    val errMessage = "Failed to import page images: ${e.message}"
                    appEventBus.emit(AppEvent.LogMessage("importBook", errMessage))
                    val error = DomainError.DatabaseError(errMessage)
                    persistentError = persistentError?.let { it + error } ?: error
                }
                // The page is in the notebook, and may have been shown, since it was created; its
                // content came after. A new revision makes a thumbnail rendered meanwhile stale.
                try {
                    pageRepo.touchUpdatedAt(pageId)
                } catch (e: Exception) {
                    val errMessage = "Failed to finish importing page $pageId: ${e.message}"
                    appEventBus.emit(AppEvent.LogMessage("importBook", errMessage))
                    val error = DomainError.DatabaseError(errMessage)
                    persistentError = persistentError?.let { it + error } ?: error
                }
            }
        )

        return persistentError?.let { AppResult.Error(it) } ?: AppResult.Success(importedPageIds)
    }

    private suspend fun handleImportPDF(
        uri: Uri,
        options: ImportOptions
    ): AppResult<List<String>, DomainError> {
        log.d("Importing Pdf file...")
        require(options.bookTitle != null) { "bookTitle cannot be null when importing Pdf file" }

        val fileToSave = handleFileSaving(context, uri, options)
            ?: return AppResult.Error(DomainError.UnexpectedState("Couldn't determine file path. Does the app have permission to read external storage?"))

        val filePath = fileToSave.toString()
        // Read before the notebook exists, so an unreadable PDF leaves nothing behind.
        val sheets = pdfPageSheets(filePath)
        if (sheets.isEmpty())
            return AppResult.Error(DomainError.UnexpectedState("No pages could be read from ${fileToSave.name}"))

        val book = Notebook(
            title = options.bookTitle,
            parentFolderId = options.folderId,
            defaultBackground = filePath,
            defaultBackgroundType = BackgroundType.AutoPdf.key,
            // For the pages added later: most PDFs have one page size.
            defaultSheet = sheets.first(),
        )
        bookRepo.createEmpty(book)

        val importedPageIds = mutableListOf<String>()
        var persistentError: DomainError? = null

        importPdf(fileToSave, sheets, options) { pageData ->
            try {
                pageRepo.create(pageData.page.copy(notebookId = book.id))
                if (pageData.strokes.isNotEmpty())
                    strokeRepo.create(pageData.strokes)
                if (pageData.images.isNotEmpty())
                    imageRepo.create(pageData.images)
                bookRepo.addPage(book.id, pageData.page.id)
                importedPageIds.add(pageData.page.id)
            } catch (e: Exception) {
                val errMessage = "failed import book  ${e.message}"
                appEventBus.emit(AppEvent.LogMessage("importBook", errMessage))
                val error = DomainError.DatabaseError(errMessage)
                persistentError = persistentError?.let { it + error } ?: error
            }
        }

        persistentError?.let {
            // A notebook missing pages would be found by later links to the file, and a retry
            // would open it instead of importing again. Its pages go with it.
            bookRepo.delete(book.id)
            return AppResult.Error(it)
        }
        return AppResult.Success(importedPageIds)
    }


    private fun merge(fileData: PageWithData, options: ImportOptions) {
        require(options.saveToBookId != null) { "saveToBookId cannot be null when merging" }
        require(options.conflictStrategy != null) { "conflictStrategy cannot be null when merging" }
        log.d("Conflict detected. Strategy: ${options.conflictStrategy}")
        when (options.conflictStrategy) {
            ImportConflictStrategy.OVERWRITE -> TODO()
            ImportConflictStrategy.MERGE_TIME_BASED -> TODO()
            ImportConflictStrategy.PRIORITIZE_DATABASE -> TODO()
            ImportConflictStrategy.PRIORITIZE_FILE -> TODO()
            ImportConflictStrategy.ASK -> TODO()
        }
    }


    /**
     * The file name of a URI, with its extension, which tells the file type when the URI has
     * no MIME type, as a `file:` URI doesn't.
     */
    private fun getFileName(uri: Uri): String =
        uri.lastPathSegment?.substringAfterLast("/") ?: "Imported Book"

    /** [name] without a `.xopp` or `.pdf` extension, in any case. */
    private fun withoutExtension(name: String): String =
        listOf(".xopp", ".pdf").firstOrNull { name.endsWith(it, ignoreCase = true) }
            ?.let { name.dropLast(it.length) } ?: name


    private fun sanitizeNotebookName(raw: String, maxLen: Int = 100): String {
        var name = raw

        // Allow only letters, numbers, spaces, and dots
        name = name.replace(Regex("[^A-Za-z0-9. ]"), " ")

        // Collapse multiple spaces
        name = name.replace(Regex("\\s+"), " ")

        // Reduce multiple consecutive dots to a single dot
        name = name.replace(Regex("\\.+"), ".")

        // Trim whitespace from start and end
        name = name.trim()

        // Remove leading dot if present
        if (name.startsWith(".")) {
            name = name.removePrefix(".")
        }

        // Cut if too long
        if (name.length > maxLen) {
            name = name.take(maxLen).trimEnd()
        }

        return name
    }

}