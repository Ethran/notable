package com.ethran.notable.ui.viewmodels

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.io.ExportEngine
import com.ethran.notable.io.ExportFormat
import com.ethran.notable.io.ExportOptions
import com.ethran.notable.io.ExportTarget
import com.ethran.notable.io.formatPageRanges
import com.ethran.notable.io.parsePageRanges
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
 * [rangeText] is the range field, which may be invalid while the user is typing. [folderUri] is
 * null for the default folder (Documents/notable).
 */
data class ExportState(
    val bookId: String?,
    val pageId: String?,
    val pageIds: List<String> = emptyList(),
    val selected: Set<Int> = emptySet(),
    val rangeText: String = "",
    val kind: ExportKind = ExportKind.PDF,
    val imageFormat: ExportFormat = ExportFormat.PNG,
    val includeBackground: Boolean = true,
    val folderUri: String? = null,
    val folderName: String? = null,
) {
    val format: ExportFormat
        get() = when (kind) {
            ExportKind.PDF -> ExportFormat.PDF
            ExportKind.XOPP -> ExportFormat.XOPP
            ExportKind.IMAGES -> imageFormat
        }

    /** Xopp export doesn't write page backgrounds yet, so the option is off and locked for it. */
    val canChooseBackground: Boolean
        get() = kind != ExportKind.XOPP

    val exportsBackground: Boolean
        get() = canChooseBackground && includeBackground

    val isRangeValid: Boolean
        get() = bookId == null || parsePageRanges(rangeText, pageIds.size) != null

    /**
     * What will be exported, or null when nothing valid is selected. Captures the selected page
     * IDs (not just indices) so a concurrent sync or edit can't shift which pages are exported.
     */
    val target: ExportTarget?
        get() = when {
            bookId == null -> pageId?.let { ExportTarget.Page(it) }
            selected.isEmpty() || !isRangeValid -> null
            selected.size == pageIds.size -> ExportTarget.Book(bookId)
            else -> {
                val ids = selected.mapNotNull { pageIds.getOrNull(it - 1) }.toSet()
                if (ids.isEmpty()) null else ExportTarget.Book(bookId, ids)
            }
        }

    fun withSelection(pages: Set<Int>): ExportState = copy(selected = pages, rangeText = formatPageRanges(pages))

    /** Takes [text] as the range field; the selection follows it while it names pages. */
    fun withRangeText(text: String): ExportState =
        copy(rangeText = text, selected = parsePageRanges(text, pageIds.size) ?: selected)

    fun toggled(page: Int): ExportState = withSelection(if (page in selected) selected - page else selected + page)

    /** A fresh state for [bookId] and [pageId] that keeps the format, background choice, and folder. */
    fun reopened(
        bookId: String?,
        pageId: String?,
        savedFolderUri: String? = folderUri,
        savedFolderName: String? = folderName,
    ): ExportState = ExportState(
        bookId = bookId,
        pageId = pageId,
        kind = kind,
        imageFormat = imageFormat,
        includeBackground = includeBackground,
        folderUri = savedFolderUri,
        folderName = savedFolderName,
    )
}

/**
 * The export screen: holds the choices and runs the export. One per screen host; [open] points it
 * at a notebook or page, and the format is kept for the session while the chosen folder is
 * remembered in [GlobalAppSettings].
 */
@HiltViewModel
class ExportViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appRepository: AppRepository,
    private val exportEngine: ExportEngine,
    private val snackDispatcher: SnackDispatcher,
    @param:ApplicationScope private val applicationScope: CoroutineScope,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) : ViewModel() {

    private val log = ShipBook.getLogger("ExportViewModel")

    private val _state = MutableStateFlow(ExportState(bookId = null, pageId = null))
    val state: StateFlow<ExportState> = _state.asStateFlow()

    private var loadJob: Job? = null

    /**
     * Shows the notebook [bookId] or the page [pageId]: reads the notebook's pages and starts from
     * the current page, or from all of them without one.
     */
    fun open(bookId: String?, pageId: String?) {
        loadJob?.cancel()
        val (savedUri, savedName) = readSavedFolder()
        _state.update { it.reopened(bookId, pageId, savedFolderUri = savedUri, savedFolderName = savedName) }
        if (bookId == null) return
        loadJob = viewModelScope.launch {
            val pageIds = appRepository.bookRepository.getById(bookId)?.pageIds ?: return@launch
            val current = pageIds.indexOf(pageId) + 1
            val initial = if (current >= 1) setOf(current) else (1..pageIds.size).toSet()
            _state.update { it.copy(pageIds = pageIds).withSelection(initial) }
        }
    }

    /** Forgets the notebook or page, so the next [open] doesn't show it for a moment. */
    fun close() {
        loadJob?.cancel()
        _state.update { it.reopened(bookId = null, pageId = null) }
    }

    fun togglePage(page: Int) = _state.update { it.toggled(page) }
    fun selectAll() = _state.update { it.withSelection((1..it.pageIds.size).toSet()) }
    fun selectNone() = _state.update { it.withSelection(emptySet()) }
    fun setRangeText(text: String) = _state.update { it.withRangeText(text) }
    fun setKind(kind: ExportKind) = _state.update { it.copy(kind = kind) }
    fun setImageFormat(format: ExportFormat) = _state.update { it.copy(imageFormat = format) }
    fun setIncludeBackground(include: Boolean) = _state.update { it.copy(includeBackground = include) }

    /** Exports into [uri], a folder from the system picker, remembering it in AppSettings. */
    fun setFolder(uri: Uri) {
        val persisted = try {
            context.contentResolver.takePersistableUriPermission(
                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
            true
        } catch (e: SecurityException) {
            log.w("No lasting access to $uri: ${e.message}")
            false
        }
        val uriString = uri.toString()
        val displayName = folderDisplayName(uri)
        _state.update { it.copy(folderUri = uriString, folderName = displayName) }
        if (persisted) {
            appRepository.kvProxy.updateAppSettings { it.copy(exportFolderUri = uriString) }
        }
    }

    fun useDefaultFolder() {
        _state.update { it.copy(folderUri = null, folderName = null) }
        appRepository.kvProxy.updateAppSettings { it.copy(exportFolderUri = null) }
    }

    /** Starts the export; it runs on after the screen closes, reporting through snacks. */
    fun export() {
        val state = _state.value
        val target = state.target ?: return
        val format = state.format
        val folderUri = state.folderUri?.toUri()
        val options = ExportOptions(
            targetFolderUri = folderUri,
            overwrite = folderUri == null,
            includeBackground = state.exportsBackground,
        )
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
        }
    }

    /** Returns the persisted folder if Notable still holds write permission for it; null otherwise. */
    private fun readSavedFolder(): Pair<String?, String?> {
        val uriString = GlobalAppSettings.current.exportFolderUri ?: return null to null
        val uri = uriString.toUri()
        val stillGranted = context.contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isWritePermission
        }
        if (!stillGranted) {
            appRepository.kvProxy.updateAppSettings { it.copy(exportFolderUri = null) }
            return null to null
        }
        return uriString to folderDisplayName(uri)
    }

    private fun folderDisplayName(uri: Uri): String = runCatching {
        val treeId = DocumentsContract.getTreeDocumentId(uri)
        treeId.substringAfter(':').ifBlank { treeId }
    }.getOrElse { uri.lastPathSegment ?: uri.toString() }
}
