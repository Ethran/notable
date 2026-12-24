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
import com.ethran.notable.data.tiles.TileOptimizer
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.onError
import com.ethran.notable.utils.plus
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import java.text.Normalizer
import javax.inject.Inject

/** The title of an imported notebook whose file has no usable name. */
private const val DEFAULT_TITLE = "Imported Book"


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
    private val appEventBus: AppEventBus,
    private val thumbnailQueue: ThumbnailQueue,
    private val tileOptimizer: TileOptimizer,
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
        val pagesWithStrokes = HashSet<String>()
        var persistentError: DomainError? = null

        // Runs [block]; a failure is logged and kept, and the import goes on.
        suspend fun attempt(failure: String, block: suspend () -> Unit) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val errMessage = "$failure: ${e.message}"
                appEventBus.emit(AppEvent.LogMessage("importBook", errMessage))
                val error = DomainError.DatabaseError(errMessage)
                persistentError = persistentError?.let { it + error } ?: error
            }
        }

        xoppFile.importBook(
            uri = uri,
            onPageCreated = { page ->
                attempt("Failed to import page ${page.id}") {
                    // TODO: Handle conflicts with existing pages.
                    pageRepo.create(page.copy(notebookId = book.id))
                    bookRepo.addPage(book.id, page.id)
                    importedPageIds.add(page.id)
                }
            },
            onStrokeBatch = { strokes ->
                attempt("Failed to import stroke batch") {
                    strokeRepo.create(strokes)
                    strokes.forEach { pagesWithStrokes += it.pageId }
                }
            },
            onPageFinalized = { pageId, images ->
                attempt("Failed to import page images") { imageRepo.create(images) }
                // A thumbnail rendered while the page was half imported becomes stale.
                attempt("Failed to finish importing page $pageId") { pageRepo.touchUpdatedAt(pageId) }
            }
        ).onError { error -> persistentError = persistentError?.let { it + error } ?: error }

        // What was read of a damaged file stays, as it may be the only copy.
        if (importedPageIds.isEmpty()) bookRepo.delete(book.id)
        thumbnailQueue.enqueue(importedPageIds)
        if (pagesWithStrokes.isNotEmpty()) tileOptimizer.fitInBackground(pagesWithStrokes)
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
        val pagesWithStrokes = ArrayList<String>()
        var persistentError: DomainError? = null

        importPdf(fileToSave, sheets, options) { pageData ->
            try {
                pageRepo.create(pageData.page.copy(notebookId = book.id))
                if (pageData.strokes.isNotEmpty()) {
                    strokeRepo.create(pageData.strokes)
                    pagesWithStrokes += pageData.page.id
                }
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
        thumbnailQueue.enqueue(importedPageIds)
        if (pagesWithStrokes.isNotEmpty()) tileOptimizer.fitInBackground(pagesWithStrokes)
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
     * no MIME type, as a `file:` URI doesn't. The provider's display name when there is one: a
     * document's URI often ends in an id instead (`msf:1000001234` in Downloads).
     */
    private fun getFileName(uri: Uri): String =
        getDisplayName(context, uri) ?: uri.lastPathSegment?.substringAfterLast("/") ?: DEFAULT_TITLE

    /** [name] without a `.xopp` or `.pdf` extension, in any case. */
    private fun withoutExtension(name: String): String =
        listOf(".xopp", ".pdf").firstOrNull { name.endsWith(it, ignoreCase = true) }
            ?.let { name.dropLast(it.length) } ?: name


    /**
     * [raw] as a notebook title: letters of any script and punctuation stay, as in a title typed in
     * the app; control characters and runs of whitespace become one space. Composed (NFC), as a name
     * from macOS may come decomposed. At most [maxLen] characters, never cutting a character in two.
     * Exports make their own file names from it.
     */
    private fun sanitizeNotebookName(raw: String, maxLen: Int = 100): String {
        var name = Normalizer.normalize(raw, Normalizer.Form.NFC)
            .replace(Regex("""[\p{Cc}\s]+"""), " ").trim()
        if (name.length > maxLen) {
            val end = if (name[maxLen - 1].isHighSurrogate()) maxLen - 1 else maxLen
            name = name.take(end).trimEnd()
        }
        return name.ifEmpty { DEFAULT_TITLE }
    }

}