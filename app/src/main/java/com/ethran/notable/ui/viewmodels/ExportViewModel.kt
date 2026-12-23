package com.ethran.notable.ui.viewmodels

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ethran.notable.data.AppRepository
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.io.ExportEngine
import com.ethran.notable.io.ExportFormat
import com.ethran.notable.io.ExportOptions
import com.ethran.notable.io.ExportTarget
import com.ethran.notable.io.formatPageRanges
import com.ethran.notable.io.parsePageRanges
import com.ethran.notable.sync.SyncGate
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.SnackDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

enum class ExportKind { PDF, XOPP, IMAGES }

/**
 * What the export screen will export. [bookId] is null for a quick page; [pageId] is null when
 * there is no current page (the notebook's details). [selected] holds 1-based page numbers, and
 * [rangeText] is the range field, which shows them unless it is being typed into.
 */
data class ExportState(
    val bookId: String?,
    val pageId: String?,
    val pageIds: List<String> = emptyList(),
    val selected: Set<Int> = emptySet(),
    val rangeText: String = "",
    val kind: ExportKind = ExportKind.PDF,
    val imageFormat: ExportFormat = ExportFormat.PNG,
    /** The folder chosen with the system picker, or null for the default export folder. */
    val folderUri: String? = null,
    val folderName: String? = null,
    /** A sync is running; the notebook's pages are read once it ends. */
    val waitingForSync: Boolean = false,
    /** The user's choice to draw page backgrounds; see [exportsBackground]. */
    val includeBackground: Boolean = true,
) {
    // TODO: allow it for Xopp once its export writes page backgrounds.
    /** Whether [kind] can leave the page background out or keep it. */
    val canChooseBackground: Boolean
        get() = kind != ExportKind.XOPP

    /** Whether the export draws page backgrounds. */
    val exportsBackground: Boolean
        get() = includeBackground && canChooseBackground

    val isRangeValid: Boolean
        get() = parsePageRanges(rangeText, pageIds.size) != null

    val format: ExportFormat
        get() = when (kind) {
            ExportKind.PDF -> ExportFormat.PDF
            ExportKind.XOPP -> ExportFormat.XOPP
            ExportKind.IMAGES -> imageFormat
        }

    /** What to export, or null if no page is chosen or the range field doesn't name pages. */
    val target: ExportTarget?
        get() = when {
            bookId == null -> pageId?.let { ExportTarget.Page(it) }
            selected.isEmpty() || !isRangeValid -> null
            selected.size == pageIds.size -> ExportTarget.Book(bookId)
            else -> ExportTarget.Book(bookId, selected)
        }

    fun withSelection(pages: Set<Int>): ExportState = copy(selected = pages, rangeText = formatPageRanges(pages))

    /** Takes [text] as the range field; the selection follows it while it names pages. */
    fun withRangeText(text: String): ExportState =
        copy(rangeText = text, selected = parsePageRanges(text, pageIds.size) ?: selected)

    fun toggled(page: Int): ExportState = withSelection(if (page in selected) selected - page else selected + page)

    /** A fresh state for [bookId] and [pageId] that keeps the format and folder chosen. */
    fun reopened(bookId: String?, pageId: String?): ExportState =
        ExportState(bookId, pageId, kind = kind, imageFormat = imageFormat, folderUri = folderUri, folderName = folderName)
}

/**
 * The export screen: holds the choices and runs the export. One per screen host; [open] points it
 * at a notebook or page, and the format and folder chosen are kept for the next time.
 */
@HiltViewModel
class ExportViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appRepository: AppRepository,
    private val exportEngine: ExportEngine,
    private val syncGate: SyncGate,
    private val snackDispatcher: SnackDispatcher,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val log = ShipBook.getLogger("ExportViewModel")

    private val _state = MutableStateFlow(ExportState(bookId = null, pageId = null))
    val state: StateFlow<ExportState> = _state.asStateFlow()

    private var loadJob: Job? = null

    /**
     * Whether this screen holds sync back. Pages are chosen by number, so a sync must not add or
     * reorder them between reading the notebook and exporting it.
     */
    private var holdsSync = false

    /**
     * Shows the notebook [bookId] or the page [pageId]: reads the notebook's pages and starts from
     * the current page, or from all of them without one.
     */
    fun open(bookId: String?, pageId: String?) {
        loadJob?.cancel()
        _state.update { it.reopened(bookId, pageId) }
        if (bookId == null) return
        loadJob = viewModelScope.launch {
            if (!holdsSync && !syncGate.tryHold()) {
                _state.update { it.copy(waitingForSync = true) }
                syncGate.hold()
            }
            holdsSync = true
            _state.update { it.copy(waitingForSync = false) }
            val pageIds = appRepository.bookRepository.getById(bookId)?.pageIds ?: return@launch
            val current = pageIds.indexOf(pageId) + 1
            val initial = if (current >= 1) setOf(current) else (1..pageIds.size).toSet()
            _state.update { it.copy(pageIds = pageIds).withSelection(initial) }
        }
    }

    /** Forgets the notebook or page, so the next [open] doesn't show it for a moment. */
    fun close() {
        loadJob?.cancel()
        releaseSync()
        _state.update { it.reopened(bookId = null, pageId = null) }
    }

    override fun onCleared() = releaseSync()

    private fun releaseSync() {
        if (holdsSync) syncGate.release()
        holdsSync = false
    }

    fun togglePage(page: Int) = _state.update { it.toggled(page) }
    fun selectAll() = _state.update { it.withSelection((1..it.pageIds.size).toSet()) }
    fun selectNone() = _state.update { it.withSelection(emptySet()) }
    fun setRangeText(text: String) = _state.update { it.withRangeText(text) }
    fun setKind(kind: ExportKind) = _state.update { it.copy(kind = kind) }
    fun setImageFormat(format: ExportFormat) = _state.update { it.copy(imageFormat = format) }
    fun setIncludeBackground(include: Boolean) = _state.update { it.copy(includeBackground = include) }

    /** Exports into [uri], a folder from the system picker, keeping access to it for later exports. */
    fun setFolder(uri: Uri) {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            log.w("No lasting access to $uri: ${e.message}")
        }
        val treeId = DocumentsContract.getTreeDocumentId(uri)
        _state.update { it.copy(folderUri = uri.toString(), folderName = treeId.substringAfter(':').ifBlank { treeId }) }
    }

    fun useDefaultFolder() = _state.update { it.copy(folderUri = null, folderName = null) }

    /** Starts the export; it runs on after the screen closes, reporting through snacks. */
    fun export() {
        val state = _state.value
        val target = state.target ?: return
        val format = state.format
        val options = ExportOptions(
            targetFolderUri = state.folderUri?.toUri(),
            includeBackground = state.exportsBackground,
        )
        val heldSync = holdsSync
        holdsSync = false
        applicationScope.launch(ioDispatcher) {
            val snackId = UUID.randomUUID().toString()
            snackDispatcher.showOrUpdateSnack(SnackConf(id = snackId, text = "Exporting to $format...", duration = null))
            val message = try {
                exportEngine.export(target, format, options)
            } catch (e: CancellationException) {
                snackDispatcher.removeSnack(snackId)
                throw e
            } catch (e: Exception) {
                log.e("Export failed: ${e.message}", e)
                "Export failed: ${e.message}"
            }
            snackDispatcher.showOrUpdateSnack(SnackConf(id = snackId, text = message, duration = 4000))
        }.invokeOnCompletion { if (heldSync) syncGate.release() }
    }
}
