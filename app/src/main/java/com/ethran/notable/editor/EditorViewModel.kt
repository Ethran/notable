package com.ethran.notable.editor

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.MainThread
import androidx.compose.runtime.snapshotFlow
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ethran.notable.R
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.copyImageToDatabase
import com.ethran.notable.data.datastore.EditorSettingCacheManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.getPageIndex
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.editor.EditorViewModel.Companion.DEFAULT_PEN_SETTINGS
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.LassoMode
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.PenSetting
import com.ethran.notable.io.ExportEngine
import com.ethran.notable.navigation.DeepLink
import com.ethran.notable.io.ExportFormat
import com.ethran.notable.io.ExportTarget
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.io.copyLink
import com.ethran.notable.io.pageLinkTitle
import com.ethran.notable.sync.SyncOrchestrator
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.checkMainThread
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.SnackDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Date
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.milliseconds

private val log = ShipBook.getLogger("EditorViewModel")

// --------------------------------------------------------
// 1. UI STATE
// --------------------------------------------------------

/**
 * Flat toolbar/editor UI state exposed to Compose.
 * Also used as `EditorUiState` via typealias for backward compatibility.
 */
data class ToolbarUiState(
    // Document info
    val notebookId: String? = null,
    val pageId: String? = null,
    val isBookActive: Boolean = false,
    val pageNumberInfo: String = "1/1",
    val currentPageNumber: Int = 0,

    // Background
    val backgroundType: String = "native",
    val backgroundPath: String = "blank",
    val backgroundPageNumber: Int = 0,

    // Toolbar visibility & menus
    val isToolbarOpen: Boolean = false,
    val isMenuOpen: Boolean = false,
    val isEraserMenuOpen: Boolean = false,
    val isLassoMenuOpen: Boolean = false,
    /** The pen preset whose stroke menu (size and colour popup) is open, or null. */
    val penMenuPresetId: String? = null,
    val isBackgroundSelectorModalOpen: Boolean = false,

    // The view's fit ([ViewFit]), as the page view reports it.
    /** The shown page's sheet; null for an infinite canvas, which has nothing to fit. */
    val sheet: SheetSize? = null,
    /** The fit in force. */
    val fit: FitMode = FitMode.REAL,
    /** Whether the view is away from the fit in force: zoomed, or panned off the framed sheet. */
    val isOffFit: Boolean = false,
    val isFitModeMenuOpen: Boolean = false,

    // Canvas / drawing
    val mode: Mode = Mode.Draw,
    /** Base type of the active pen preset — what strokes persist and renderers key on. */
    val pen: Pen = Pen.BALLPEN,
    /** The active [ToolbarPen] preset; identifies the pen button (two ballpen presets
     * differ only here). */
    val penPresetId: String = ToolbarPen.DEFAULT_PENS.first().id,
    val eraser: Eraser = Eraser.PEN,
    val lassoMode: LassoMode = LassoMode.TOUCH,
    /** Color/size per pen preset, keyed by preset id — a projection of
     * AppSettings.toolbarPens kept in sync by the ViewModel (the preset is the source
     * of truth). */
    val penSettings: Map<String, PenSetting> = DEFAULT_PEN_SETTINGS,
    /** Something is selected. Written only by [EditorViewModel.selectionState]. */
    val isSelectionActive: Boolean = false,
    val hasClipboard: Boolean = false,
    val isQuickNavOpen: Boolean = false,
    /** Mirror of [CanvasEventBus.isResumed]. */
    val isResumed: Boolean = true,
    /** Mirror of [CanvasEventBus.hasWindowFocus]. */
    val hasWindowFocus: Boolean = true,
    /** A finger is holding/dragging a selection rectangle on the canvas. */
    val isSelectionGestureActive: Boolean = false,
) {
    /** The active preset's setting — what the drawing pipeline draws with. The fallback
     * only triggers if the active preset was deleted mid-session. */
    val activePenSetting: PenSetting
        get() = penSettings[penPresetId] ?: PenSetting(5f, android.graphics.Color.BLACK)

    /** The pen of [presetId] is the one in use. It stays selected in Line mode, which draws with it. */
    fun isPenSelected(presetId: String): Boolean =
        (mode == Mode.Draw || mode == Mode.Line) && penPresetId == presetId

    /**
     * Whether the UI wants the pen to draw. The canvas's RawDrawingController turns raw drawing on
     * only while this is true, but may keep it off longer (a post settling, a QuickNav preview).
     * Derived only, never stored: to change it, change one of its inputs.
     */
    val isDrawing: Boolean
        get() = isResumed && hasWindowFocus &&
                !isSelectionGestureActive && !isSelectionActive &&
                !(isMenuOpen || isEraserMenuOpen || isLassoMenuOpen || isFitModeMenuOpen ||
                        isBackgroundSelectorModalOpen) &&
                penMenuPresetId == null &&
                !isQuickNavOpen
}


// --------------------------------------------------------
// 2. USER ACTIONS (Intents)
// --------------------------------------------------------

sealed class ToolbarAction {
    data object ToggleToolbar : ToolbarAction()
    data class ChangeMode(val mode: Mode) : ToolbarAction()
    /** A pen button was tapped: selects the pen, or toggles its stroke menu if already selected. */
    data class PenButtonTapped(val presetId: String) : ToolbarAction()
    data object ClosePenMenu : ToolbarAction()
    data class ChangePenSetting(val presetId: String, val setting: PenSetting) : ToolbarAction()
    data class ChangeEraser(val eraser: Eraser) : ToolbarAction()
    data class ChangeLassoMode(val lassoMode: LassoMode) : ToolbarAction()
    data object ToggleMenu : ToolbarAction()
    data class ToggleEraserMenu(val isOpen: Boolean) : ToolbarAction()
    data class ToggleLassoMenu(val isOpen: Boolean) : ToolbarAction()
    data class ToggleFitModeMenu(val isOpen: Boolean) : ToolbarAction()
    data class ToggleBackgroundSelector(val isOpen: Boolean) : ToolbarAction()
    data class ToggleScribbleToErase(val enabled: Boolean) : ToolbarAction()

    data object Undo : ToolbarAction()
    data object Redo : ToolbarAction()
    data object Paste : ToolbarAction()
    data object ResetView : ToolbarAction()
    data class ChangeFit(val fit: FitMode) : ToolbarAction()
    data object ClearAllStrokes : ToolbarAction()

    data class ImagePicked(val uri: Uri) : ToolbarAction()
    data class ExportPage(val format: ExportFormat) : ToolbarAction()
    data class ExportBook(val format: ExportFormat) : ToolbarAction()
    data object CopyPageLink : ToolbarAction()
    data object CopyBookLink : ToolbarAction()
    data object AddPage : ToolbarAction()
    data class BackgroundChanged(val type: String, val path: String?) : ToolbarAction()

    data object NavigateToLibrary : ToolbarAction()
    data object NavigateToBugReport : ToolbarAction()
    data object NavigateToPages : ToolbarAction()
    data object NavigateToHome : ToolbarAction()

    data class UpdateQuickNavOpen(val isOpen: Boolean) : ToolbarAction()
}


// --------------------------------------------------------
// 3. CANVAS COMMANDS (Imperative drawing actions)
// --------------------------------------------------------

sealed class CanvasCommand {
    data object Undo : CanvasCommand()
    data object Redo : CanvasCommand()
    data object Paste : CanvasCommand()
    data object ResetView : CanvasCommand()
    /** Store [mode] as the fit for the current orientation and move the page to the viewport it asks for. */
    data class ChangeFit(val fit: FitMode) : CanvasCommand()
    data object ClearAllStrokes : CanvasCommand()
    data object RefreshCanvas : CanvasCommand()
    data class CopyImageToCanvas(val uri: Uri) : CanvasCommand()
}

// --------------------------------------------------------
// 4. UI EVENTS (Navigation, Snackbars)
// --------------------------------------------------------

sealed class EditorUiEvent {
    data class NavigateToLibrary(val folderId: String?) : EditorUiEvent()
    data class NavigateToPages(val bookId: String) : EditorUiEvent()
    data object NavigateToBugReport : EditorUiEvent()
}

// --------------------------------------------------------
// 5. VIEW MODEL
// --------------------------------------------------------

@HiltViewModel
class EditorViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    val appRepository: AppRepository,
    private val editorSettingCacheManager: EditorSettingCacheManager,
    private val exportEngine: ExportEngine,
    val pageDataManager: PageDataManager,
    val pageLeases: PageLeases,
    private val pageSaver: PageSaver,
    private val thumbnailQueue: ThumbnailQueue,
    private val syncOrchestrator: SyncOrchestrator,
    val snackDispatcher: SnackDispatcher,
    private val historyFactory: History.Factory,
    @param:ApplicationScope private val appScope: CoroutineScope
) : ViewModel() {
    // ---- Toolbar / UI State (single flat flow) ----
    private val _toolbarState = MutableStateFlow(ToolbarUiState())
    val toolbarState: StateFlow<ToolbarUiState> = _toolbarState.asStateFlow()

    // True while the view moves or a scroll indicator is held, and SCROLL_INDICATORS_TIMEOUT_MS after.
    private val _scrollIndicatorsActive = MutableStateFlow(false)
    val scrollIndicatorsActive: StateFlow<Boolean> = _scrollIndicatorsActive.asStateFlow()
    private var scrollIndicatorHeld = false
    private var lastViewportMoveMs = 0L
    private var scrollIndicatorsTimeout: Job? = null

    // The page to prefetch around, or null while no view is open.
    private val shownPageId = MutableStateFlow<String?>(null)

    init {
        viewModelScope.launch {
            ClipboardStore.content.collect { setHasClipboard(it != null) }
        }
        viewModelScope.launch {
            CanvasEventBus.isResumed.collect { resumed ->
                _toolbarState.update { it.copy(isResumed = resumed) }
            }
        }
        viewModelScope.launch {
            CanvasEventBus.hasWindowFocus.collect { hasFocus ->
                _toolbarState.update { it.copy(hasWindowFocus = hasFocus) }
            }
        }
        // The pen presets in AppSettings are the source of truth for per-pen color/size;
        // mirror them into ToolbarUiState.penSettings so the (non-Compose) drawing
        // pipeline sees changes from any writer — StrokeMenu here, or the settings
        // editor (step 6) while an editor is open. If the active preset was deleted,
        // reselect the first surviving one: without this, drawing would continue with
        // the stale base type and a hardcoded fallback setting, and no button would
        // read selected.
        viewModelScope.launch {
            snapshotFlow { GlobalAppSettings.current.toolbarPens }
                .collect { pens ->
                    _toolbarState.update { state ->
                        val active = pens.find { it.id == state.penPresetId }
                            ?: pens.firstOrNull()
                        state.copy(
                            penSettings = pens.associate { it.id to it.setting() },
                            pen = active?.pen ?: state.pen,
                            penPresetId = active?.id ?: state.penPresetId,
                        )
                    }
                }
        }
        viewModelScope.launch(Dispatchers.IO) {
            shownPageId.collectLatest { pageId -> pageId?.let { prefetchAround(it) } }
        }
    }

    // ---- One-Time Events (Channels) ----
    private val uiEventChannel = Channel<EditorUiEvent>(Channel.BUFFERED)
    val uiEvents = uiEventChannel.receiveAsFlow()

    private val canvasCommandChannel = Channel<CanvasCommand>(Channel.BUFFERED)
    val canvasCommands = canvasCommandChannel.receiveAsFlow()

    // ---- Internal document context ----
    private var bookId: String? = null
    /** How the view shows the notebook. [STRIP]: all its pages as one, so far only to read. [OPENING]: no page is shown yet. */
    private enum class Shown { OPENING, SINGLE_PAGE, STRIP }

    @Volatile
    private var shown = Shown.OPENING
    private val currentPageId: String get() = _toolbarState.value.pageId.orEmpty()

    // ---- Init guard ----
    private val didInitSettings = AtomicBoolean(false)

    // ---- Selection state (kept for drawing logic compatibility) ----
    /** The only writer of [ToolbarUiState.isSelectionActive]. */
    val selectionState = SelectionState { active ->
        log.v("selection active: $active")
        _toolbarState.update { it.copy(isSelectionActive = active) }
    }

    // --------------------------------------------------------
    // Initialization from persisted settings
    // --------------------------------------------------------

    /**
     * Restores editor settings from the persisted cache.
     * Idempotent: only applies settings on first call; subsequent calls are no-ops.
     */
    fun initFromPersistedSettings() {
        if (!didInitSettings.compareAndSet(false, true)) return
        val settings = editorSettingCacheManager.getEditorSettings()
        val pens = GlobalAppSettings.current.toolbarPens
        // Restore the last-used preset; fall back to the first preset if it was deleted
        // (or the cache predates presets and was discarded by its version gate).
        val preset = pens.find { it.id == settings?.penPresetId } ?: pens.firstOrNull()
        _toolbarState.update {
            it.copy(
                mode = settings?.mode ?: Mode.Draw,
                pen = preset?.pen ?: Pen.BALLPEN,
                penPresetId = preset?.id ?: it.penPresetId,
                eraser = settings?.eraser ?: Eraser.PEN,
                lassoMode = settings?.lassoMode ?: LassoMode.TOUCH,
                isToolbarOpen = settings?.isToolbarOpen ?: false,
                penSettings = pens.associate { p -> p.id to p.setting() }
                    .ifEmpty { DEFAULT_PEN_SETTINGS }
            )
        }
    }

    /**
     * Called when the EditorView is being disposed.
     * Performs cleanup, exports linked files, and triggers auto-sync.
     */
    fun onDispose(page: PageView) {
        // Closes the page cuts. The view has already put an open selection down.
        selectionState.reset()
        bookId?.let { bookId ->
            exportEngine.exportToLinkedFileAsync(bookId)
        }

        page.disposeOldPage()
        shown = Shown.OPENING
        // Stops loading the pages around it. Reset, so a view opened again on the same page
        // prefetches again.
        shownPageId.value = null

        // Save the edits now rather than after the usual delay: the page previews shown next are
        // rendered from the database.
        pageSaver.saveSoon()

        // Sync-on-close. syncFromPageId honors the "Sync when closing notes" setting. Run on the
        //    application scope so it survives this view's teardown. Downloading here is safe: the
        //    editor is closing, so nothing will overwrite a newer remote copy (P18).
        val closingPageId = currentPageId
        appScope.launch { syncOrchestrator.syncFromPageId(closingPageId) }
    }

    fun createHistory(page: PageView): History = historyFactory.create(page)

    // --------------------------------------------------------
    // Toolbar Action Dispatch
    // --------------------------------------------------------

    fun onToolbarAction(action: ToolbarAction) {
        log.v("onToolbarAction: $action")
        when (action) {
            is ToolbarAction.ToggleToolbar -> {
                // A closed toolbar shows no popups, so none may keep the pen off.
                _toolbarState.update {
                    it.copy(
                        isToolbarOpen = !it.isToolbarOpen,
                        isMenuOpen = false,
                        isEraserMenuOpen = false,
                        isLassoMenuOpen = false,
                        isFitModeMenuOpen = false,
                        penMenuPresetId = null,
                    )
                }
                saveToolbarState()
            }

            is ToolbarAction.ChangeMode -> {
                _toolbarState.update { it.copy(mode = action.mode) }
                saveToolbarState()
            }

            is ToolbarAction.PenButtonTapped -> handlePenButtonTap(action.presetId)
            ToolbarAction.ClosePenMenu -> _toolbarState.update { it.copy(penMenuPresetId = null) }
            is ToolbarAction.ChangePenSetting ->
                handlePenSettingChange(action.presetId, action.setting)
            is ToolbarAction.ChangeEraser -> handleEraserChange(action.eraser)
            is ToolbarAction.ChangeLassoMode -> {
                _toolbarState.update { it.copy(lassoMode = action.lassoMode) }
                saveToolbarState()
            }

            is ToolbarAction.ToggleMenu -> {
                _toolbarState.update { it.copy(isMenuOpen = !it.isMenuOpen) }
            }

            is ToolbarAction.ToggleEraserMenu -> {
                _toolbarState.update { it.copy(isEraserMenuOpen = action.isOpen) }
            }

            is ToolbarAction.ToggleLassoMenu -> {
                _toolbarState.update { it.copy(isLassoMenuOpen = action.isOpen) }
            }

            is ToolbarAction.ToggleFitModeMenu -> {
                _toolbarState.update { it.copy(isFitModeMenuOpen = action.isOpen) }
            }

            is ToolbarAction.ToggleBackgroundSelector -> {
                // Asked before it opens, as it copies the file picked there.
                if (action.isOpen && refusesNotebookChange()) return
                _toolbarState.update { it.copy(isBackgroundSelectorModalOpen = action.isOpen) }
            }

            is ToolbarAction.ToggleScribbleToErase -> updateScribbleToErase(action.enabled)
            is ToolbarAction.ImagePicked -> handleImagePicked(action.uri)
            is ToolbarAction.ExportPage -> handleExport(
                ExportTarget.Page(currentPageId),
                action.format
            )

            is ToolbarAction.ExportBook -> {
                bookId?.let { handleExport(ExportTarget.Book(it), action.format) }
            }

            ToolbarAction.CopyPageLink -> {
                val pageId = currentPageId
                viewModelScope.launch {
                    val title = pageLinkTitle(appRepository, pageId)
                    copyLink(context, DeepLink.Page(pageId), title, snackDispatcher::showOrUpdateSnack)
                }
            }

            ToolbarAction.CopyBookLink -> bookId?.let { id ->
                viewModelScope.launch {
                    val title = appRepository.bookRepository.getById(id)?.title ?: "Notable notebook"
                    copyLink(context, DeepLink.Book(id), title, snackDispatcher::showOrUpdateSnack)
                }
            }

            ToolbarAction.AddPage -> handleAddPage()

            is ToolbarAction.BackgroundChanged -> handleBackgroundChange(action.type, action.path)

            ToolbarAction.Undo -> sendCanvasCommand(CanvasCommand.Undo)
            ToolbarAction.Redo -> sendCanvasCommand(CanvasCommand.Redo)
            ToolbarAction.Paste -> sendCanvasCommand(CanvasCommand.Paste)
            ToolbarAction.ResetView -> sendCanvasCommand(CanvasCommand.ResetView)
            is ToolbarAction.ChangeFit -> sendCanvasCommand(CanvasCommand.ChangeFit(action.fit))
            ToolbarAction.ClearAllStrokes -> sendCanvasCommand(CanvasCommand.ClearAllStrokes)

            ToolbarAction.NavigateToLibrary -> handleNavigateToLibrary()
            ToolbarAction.NavigateToBugReport -> sendUiEvent(EditorUiEvent.NavigateToBugReport)
            ToolbarAction.NavigateToPages -> handleNavigateToPages()
            ToolbarAction.NavigateToHome -> sendUiEvent(EditorUiEvent.NavigateToLibrary(null))

            is ToolbarAction.UpdateQuickNavOpen -> {
                _toolbarState.update { it.copy(isQuickNavOpen = action.isOpen) }
            }
        }
    }

    // --------------------------------------------------------
    // Toolbar Action Handlers (private)
    // --------------------------------------------------------

    private fun handlePenButtonTap(presetId: String) {
        val preset = GlobalAppSettings.current.toolbarPens.find { it.id == presetId } ?: return
        if (_toolbarState.value.isPenSelected(presetId)) {
            _toolbarState.update {
                it.copy(penMenuPresetId = if (it.penMenuPresetId == presetId) null else presetId)
            }
        } else {
            _toolbarState.update {
                it.copy(
                    pen = preset.pen, penPresetId = presetId, mode = Mode.Draw,
                    penMenuPresetId = null,
                )
            }
            saveToolbarState()
            viewModelScope.launch {
                CanvasEventBus.refreshUi.emit(Unit)
            }
        }
    }

    private fun handleEraserChange(eraser: Eraser) {
        _toolbarState.update { it.copy(eraser = eraser) }
        saveToolbarState()
    }

    /**
     * The preset is the setting: write it back to AppSettings. [ToolbarUiState.penSettings]
     * is updated directly so the drawing pipeline never reads a stale value; the init-block
     * snapshotFlow re-emits the same map (deduped by StateFlow equality) and exists for
     * *other* writers (the settings editor). The settings are updated synchronously
     * so rapid StrokeMenu slider changes stay ordered; only the DB write is async.
     */
    private fun handlePenSettingChange(presetId: String, setting: PenSetting) {
        appRepository.kvProxy.updateAppSettings { settings ->
            settings.copy(
                toolbarPens = settings.toolbarPens.map {
                    if (it.id == presetId) it.copy(color = setting.color, size = setting.strokeSize)
                    else it
                }
            )
        }
        _toolbarState.update {
            it.copy(penSettings = it.penSettings + (presetId to setting))
        }
    }

    /** Whether the notebook can't be changed now: it is shown as a strip, or still opens. Says so to the user then. */
    private fun refusesNotebookChange(): Boolean {
        val reason = when (shown) {
            Shown.OPENING -> R.string.page_still_loading
            Shown.STRIP -> R.string.strip_is_read_only
            Shown.SINGLE_PAGE -> return false
        }
        showHint(context.getString(reason))
        return true
    }

    private fun handleAddPage() {
        if (refusesNotebookChange()) return
        val id = bookId ?: return
        val afterPageId = currentPageId
        val request = newPageRequest()
        viewModelScope.launch(Dispatchers.IO) {
            appRepository.newPageInBook(id, afterPageId)?.let { withContext(Dispatchers.Main) { changePage(it, request) } }
        }
    }

    /** Adds a page after the last one, and goes there. */
    @MainThread
    fun addPageAtEnd() {
        val id = bookId ?: return
        if (addPageJob?.isActive == true) return // a second tap
        val request = newPageRequest()
        addPageJob = viewModelScope.launch(Dispatchers.IO) {
            appRepository.newPageAtEnd(id)?.let { withContext(Dispatchers.Main) { changePage(it, request) } }
        }
    }

    private var addPageJob: Job? = null

    private fun updateScribbleToErase(enabled: Boolean) =
        appRepository.kvProxy.updateAppSettings { it.copy(scribbleToEraseEnabled = enabled) }

    private fun handleImagePicked(uri: Uri) {
        // Asked before the file is copied. [ImageHandler] asks the view again, which may have changed by then.
        if (refusesNotebookChange()) return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val copiedFile = copyImageToDatabase(context, uri)
                sendCanvasCommand(CanvasCommand.CopyImageToCanvas(copiedFile.toUri()))
            } catch (e: Exception) {
                snackDispatcher.showOrUpdateSnack(
                    SnackConf(
                        text = "Image import failed: ${e.message}",
                        duration = 3000
                    )
                )
            }
        }
    }

    private fun handleExport(target: ExportTarget, format: ExportFormat) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = exportEngine.export(target, format)
                snackDispatcher.showOrUpdateSnack(SnackConf(text = result, duration = 4000))
            } catch (e: Exception) {
                snackDispatcher.showOrUpdateSnack(
                    SnackConf(
                        text = "Export failed: ${e.message}",
                        duration = 3000
                    )
                )
            }
        }
    }

    private fun handleBackgroundChange(type: String, path: String?) {
        if (refusesNotebookChange()) return
        viewModelScope.launch(Dispatchers.IO) {
            val page = appRepository.pageRepository.getById(currentPageId) ?: return@launch
            val updatedPage = if (path == null) {
                page.copy(
                    backgroundType = type,
                    updatedAt = Date()
                )
            } else {
                page.copy(
                    background = path,
                    backgroundType = type,
                    updatedAt = Date()
                )
            }
            appRepository.pageRepository.update(updatedPage)

            // Calculate background page number
            val bgPageNum = when (val bgTypeObj = BackgroundType.fromKey(type)) {
                is BackgroundType.Pdf -> bgTypeObj.page
                is BackgroundType.AutoPdf -> {
                    bookId?.let { appRepository.getPageNumber(it, currentPageId) } ?: 0
                }

                else -> 0
            }

            _toolbarState.update {
                it.copy(
                    backgroundType = updatedPage.backgroundType,
                    backgroundPath = updatedPage.background,
                    backgroundPageNumber = bgPageNum
                )
            }
            sendCanvasCommand(CanvasCommand.RefreshCanvas)
        }
    }

    private fun handleNavigateToLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            val parentFolder = appRepository.getPageFolderId(currentPageId)
            sendUiEvent(EditorUiEvent.NavigateToLibrary(parentFolder))
        }
    }

    private fun handleNavigateToPages() {
        bookId?.let { id ->
            sendUiEvent(EditorUiEvent.NavigateToPages(id))
        }
    }

    // --------------------------------------------------------
    // Drawing State
    // --------------------------------------------------------

    fun setSelectionGestureActive(active: Boolean) {
        _toolbarState.update { it.copy(isSelectionGestureActive = active) }
    }

    /**
     * Shows the scroll indicators until [SCROLL_INDICATORS_TIMEOUT_MS] after the last move with none
     * held. Called for every input sample, so it only moves a running timer's deadline.
     */
    @MainThread
    fun onViewportMoved() {
        checkMainThread("onViewportMoved")
        lastViewportMoveMs = SystemClock.uptimeMillis()
        _scrollIndicatorsActive.value = true
        val running = scrollIndicatorsTimeout?.isActive == true
        if (scrollIndicatorHeld) {
            if (running) scrollIndicatorsTimeout?.cancel()
        } else if (!running) {
            scrollIndicatorsTimeout = viewModelScope.launch {
                var left = SCROLL_INDICATORS_TIMEOUT_MS
                while (left > 0) {
                    delay(left.milliseconds)
                    left = lastViewportMoveMs + SCROLL_INDICATORS_TIMEOUT_MS - SystemClock.uptimeMillis()
                }
                _scrollIndicatorsActive.value = false
            }
        }
    }

    @MainThread
    fun setScrollIndicatorHeld(held: Boolean) {
        checkMainThread("setScrollIndicatorHeld")
        scrollIndicatorHeld = held
        onViewportMoved()
    }

    // --------------------------------------------------------
    // Book / Page Data
    // --------------------------------------------------------

    /**
     * Loads context data for the toolbar (page number, background info, etc.)
     */
    suspend fun loadToolbarState(bookId: String?, pageId: String) {
        log.v("loadBookData: bookId=$bookId, pageId=$pageId")
        this.bookId = bookId

        val page = appRepository.pageRepository.getById(pageId)

        if (page == null) {
            snackDispatcher.showOrUpdateSnack(
                SnackConf(
                    text = "Could not find page",
                    duration = 3000
                )
            )
            fixNotebook(bookId, pageId)
            return
        }
        val book = bookId?.let { appRepository.bookRepository.getById(it) }

        val pageIndex = book?.getPageIndex(pageId) ?: 0
        val totalPages = book?.pageIds?.size ?: 1

        val backgroundTypeObj = BackgroundType.fromKey(page.backgroundType)
        val bgPageNumber = when (backgroundTypeObj) {
            is BackgroundType.Pdf -> backgroundTypeObj.page
            is BackgroundType.AutoPdf -> {
                bookId?.let { appRepository.getPageNumber(it, pageId) } ?: 0
            }

            else -> 0
        }

        _toolbarState.update {
            it.copy(
                notebookId = bookId,
                pageId = pageId,
                isBookActive = bookId != null,
                pageNumberInfo = if (bookId != null) "${pageIndex + 1}/$totalPages" else "1/1",
                currentPageNumber = pageIndex,
                backgroundType = page.backgroundType,
                backgroundPath = page.background,
                backgroundPageNumber = bgPageNumber,
            )
        }

        // Check-on-open (P22): hint if the server has a newer version, so the user doesn't
        // unknowingly edit a stale copy and manufacture an avoidable conflict. Best-effort and
        // off the load path (a cheap conditional GET on the manifest).
        val bookIdForCheck = bookId
        if (bookIdForCheck != null) {
            appScope.launch {
                if (syncOrchestrator.isRemoteNewer(bookIdForCheck)) {
                    val snackId = "remote-newer-$bookIdForCheck"
                    snackDispatcher.showOrUpdateSnack(
                        SnackConf(
                            id = snackId,
                            text = "A newer version of this notebook is on the server. " +
                                    "Sync to get the latest before editing.",
                            duration = 8000,
                            // "Sync now" closes the notebook first (to its pages list), then syncs.
                            // Downloading into the open editor would clobber it (stale in-memory
                            // state); syncing as it closes mirrors the safe sync-on-close path.
                            actions = listOf(
                                "Sync now" to {
                                    snackDispatcher.removeSnack(snackId)
                                    sendUiEvent(EditorUiEvent.NavigateToPages(bookIdForCheck))
                                    appScope.launch {
                                        val progressId = "sync-notebook-$bookIdForCheck"
                                        snackDispatcher.showOrUpdateSnack(
                                            SnackConf(id = progressId, text = "Syncing notebook…", duration = null)
                                        )
                                        val result = syncOrchestrator.syncNotebook(bookIdForCheck)
                                        snackDispatcher.showOrUpdateSnack(
                                            SnackConf(
                                                id = progressId,
                                                text = if (result is AppResult.Success) "Notebook synced"
                                                else "Notebook sync failed",
                                                duration = 3000
                                            )
                                        )
                                    }
                                }
                            )
                        )
                    )
                }
            }
        }
    }

    private fun saveToolbarState() {
        val currentState = _toolbarState.value
        editorSettingCacheManager.setEditorSettings(
            EditorSettingCacheManager.EditorSettings(
                isToolbarOpen = currentState.isToolbarOpen,
                mode = currentState.mode,
                penPresetId = currentState.penPresetId,
                eraser = currentState.eraser,
                lassoMode = currentState.lassoMode,
            )
        )
    }

    /**
     * Attempts to repair potential inconsistencies in the notebook's data structure.
     */
    fun fixNotebook(bookId: String?, pageId: String) {
        log.i("Could not find page, prompting for repair")
        snackDispatcher.showOrUpdateSnack(
            SnackConf(
                text = "Could not find page",
                duration = 60000,
                actions = listOf(
                    "Remove bad page" to {
                        viewModelScope.launch(Dispatchers.IO) {
                            if (bookId != null) {
                                appRepository.bookRepository.removePage(bookId, pageId)
                            }
                            sendUiEvent(EditorUiEvent.NavigateToLibrary(null))
                        }
                    }
                )
            )
        )
    }

    // --------------------------------------------------------
    // Page navigation
    // --------------------------------------------------------

    private suspend fun getNextPageId(): String? {
        val notebookId = bookId ?: return null
        val pageId = currentPageId.ifEmpty { return null } // the toolbar hasn't loaded it yet
        // After the last page comes a new one, unless the notebook is only read, or still opens.
        return if (shown == Shown.SINGLE_PAGE) appRepository.getNextPageIdFromBookAndPageOrCreate(notebookId, pageId)
        else appRepository.getNextPageIdFromBookAndPage(notebookId, pageId)
    }

    private suspend fun getPreviousPageId(): String? {
        return if (bookId != null) {
            appRepository.getPreviousPageIdFromBookAndPage(
                pageId = currentPageId, notebookId = bookId!!
            )
        } else null
    }

    /**
     * Called by the [PageView] once it shows [pageId] and holds its lease. The page it left has lost
     * its lease by then, so [prefetchAround] can cancel that page's load.
     */
    @MainThread
    fun onPageShown(pageId: String, notebookId: String?, inStrip: Boolean = false) {
        checkMainThread("EditorViewModel.onPageShown")
        shown = if (inStrip) Shown.STRIP else Shown.SINGLE_PAGE
        // A selection belongs to the page it was made on, which was just left.
        selectionState.reset()
        followPage(pageId, notebookId)
    }

    /**
     * Called by the [PageView] once it has moved the focus along its notebook's strip to [pageId], or the notebook has
     * changed around that page. It is the current one now, unless the user has asked for another that the view, which
     * showed [shownRequest] last, is still to show. Returns whether it is.
     */
    @MainThread
    fun onFocusMoved(pageId: String, notebookId: String?, shownRequest: Long): Boolean {
        checkMainThread("EditorViewModel.onFocusMoved")
        followPage(pageId, notebookId)
        if ((_pageRequest.value?.number ?: 0L) > shownRequest) return false
        _pageRequest.value = null
        val isSame = currentPageId == pageId
        _toolbarState.update { it.copy(pageId = pageId) }
        // The toolbar reads the rest itself for another page.
        if (isSame) viewModelScope.launch { updatePageNumber(pageId) }
        return true
    }

    private suspend fun updatePageNumber(pageId: String) {
        val book = bookId?.let { appRepository.bookRepository.getById(it) } ?: return
        val index = book.getPageIndex(pageId)
        _toolbarState.update {
            if (it.pageId == pageId) it.copy(pageNumberInfo = "${index + 1}/${book.pageIds.size}", currentPageNumber = index) else it
        }
    }

    /** Has the loads around it, and the page that the notebook opens on, follow [pageId]. */
    private fun followPage(pageId: String, notebookId: String?) {
        shownPageId.value = pageId
        appRepository.recordLastOpenedPage(pageId)
        if (notebookId == null) return
        val logFailure = CoroutineExceptionHandler { _, error -> log.e("Failed to save open page $pageId", error) }
        // Enter the repository's write queue in show order. The application scope drains it after close.
        appScope.launch(logFailure, start = CoroutineStart.UNDISPATCHED) {
            appRepository.bookRepository.setOpenPageId(notebookId, pageId)
        }
    }

    /** Called by the [PageView] once it has left [pageId], to render the page's thumbnail. */
    fun onPageLeft(pageId: String) = thumbnailQueue.pageLeft(pageId)

    /**
     * Loads the pages next to the shown [pageId] ahead of a page turn, and has their thumbnails
     * rendered at full width for their first paint. Loads of pages left behind stop first, so they
     * don't compete with it; the neighbours load once the shown page has, into the budget it leaves.
     * A strip chooses its pages itself; only the one in focus, which the page commands need, is loaded from here too.
     */
    private suspend fun prefetchAround(pageId: String) {
        try {
            val neighborIds = if (shown == Shown.STRIP) emptyList() else neighborsOf(pageId)
            pageDataManager.cancelLoadsExcept(neighborIds.toSet() + pageId)
            // The view reloads the shown page's background; here only its load is waited for.
            pageDataManager.awaitPageLoad(pageId)
            // Admission control evicts to fit before a load; this only catches an under-estimate.
            pageDataManager.trimToBudget()
            pageDataManager.prefetch(neighborIds)
            thumbnailQueue.requestAhead(neighborIds)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Loading pages around $pageId failed", e)
        }
    }

    /**
     * The next and previous pages in [pageId]'s notebook, next first; empty for a loose page. The
     * notebook is read from the page record, as the page can be shown before [loadToolbarState]
     * sets [bookId].
     */
    private suspend fun neighborsOf(pageId: String): List<String> {
        val pageIds = appRepository.pageRepository.getById(pageId)?.notebookId
            ?.let { appRepository.bookRepository.getById(it)?.pageIds }
            .orEmpty()
        val index = pageIds.indexOf(pageId)
        if (index == -1) return emptyList()
        return listOfNotNull(pageIds.getOrNull(index + 1), pageIds.getOrNull(index - 1))
    }

    fun goToNextPage() {
        log.v("goToNextPage")
        val request = newPageRequest()
        viewModelScope.launch(Dispatchers.IO) {
            getNextPageId()?.let { withContext(Dispatchers.Main) { changePage(it, request) } }
        }
    }

    fun goToPreviousPage() {
        log.v("goToPreviousPage")
        val request = newPageRequest()
        viewModelScope.launch(Dispatchers.IO) {
            getPreviousPageId()?.let { withContext(Dispatchers.Main) { changePage(it, request) } }
        }
    }

    /** The number of the request [changePage] last applied. */
    private var lastRequest = 0L
    private val _pageRequest = MutableStateFlow<PageRequest?>(null)

    /** The page request [changePage] last applied, which the view shows; null before the first, and once a strip was scrolled on from it. */
    val pageRequest: StateFlow<PageRequest?> = _pageRequest.asStateFlow()

    /** Numbers a page request when the user makes it, for [changePage]. */
    fun newPageRequest(): Long = PageRequest.nextNumber()

    /**
     * Changes the current page to [id], for page [request]; dropped if a later request was applied
     * meanwhile (one whose page was looked up first can take longer). The toolbar and the view
     * get the page. When the view swaps it in ([onPageShown]) the selection of the page left is
     * cleared and the notebook's stored open page follows.
     */
    @MainThread
    fun changePage(id: String, request: Long = newPageRequest()) {
        checkMainThread("EditorViewModel.changePage")
        if (request < lastRequest) {
            log.d("Page request $request for $id dropped: request $lastRequest came after it")
            return
        }
        lastRequest = request
        log.d("Changing page to $id, from $currentPageId")
        // Applied even for the page shown, so whoever waits for it sees it shown.
        _pageRequest.value = PageRequest(request, id)
        if (id == currentPageId) {
            snackDispatcher.showOrUpdateSnack(SnackConf(text = "Tried to change to same page!", duration = 4000))
            // An ordinary redraw: it waits while a QuickNav preview owns the canvas.
            viewModelScope.launch { CanvasEventBus.refreshUi.emit(Unit) }
            return
        }
        _toolbarState.update { it.copy(pageId = id) }
        // Do NOT sync here: syncing the notebook that is open in the editor could download a
        // newer remote copy and rewrite Room underneath the live in-memory state (P19).
        // Sync is deferred to editor close (see onDispose).
    }

    // --------------------------------------------------------
    // Toolbar State Sync Helpers
    // --------------------------------------------------------

    fun setHasClipboard(hasClipboard: Boolean) {
        _toolbarState.update { it.copy(hasClipboard = hasClipboard) }
    }

    /** Shows the page view's [viewFit] in the toolbar. */
    fun showViewFit(viewFit: ViewFit) {
        _toolbarState.update { it.copy(sheet = viewFit.sheet, fit = viewFit.fit, isOffFit = viewFit.isOffFit) }
    }

    /** Saves [fit] as this device's fit for sheets held [landscape] or upright. */
    fun saveFit(landscape: Boolean, fit: FitMode) =
        appRepository.kvProxy.updateAppSettings { it.withFit(landscape, fit) }

    // --------------------------------------------------------
    // Event / Command Helpers
    // --------------------------------------------------------

    private fun sendUiEvent(event: EditorUiEvent) {
        log.v("sendUiEvent: $event")
        viewModelScope.launch { uiEventChannel.send(event) }
    }

    private fun sendCanvasCommand(command: CanvasCommand) {
        log.v("sendCanvasCommand: $command")
        viewModelScope.launch { canvasCommandChannel.send(command) }
    }

    companion object {
        // Canonical values live in the default pen presets (ToolbarPen.DEFAULT_PENS) —
        // one source of truth. These are fallbacks only; persisted user presets win.
        val DEFAULT_PEN_SETTINGS = ToolbarPen.defaultPenSettings
        private const val SCROLL_INDICATORS_TIMEOUT_MS = 800L
    }


    fun showHint(message: String, durationMs: Int = 1500) {
        snackDispatcher.showOrUpdateSnack(
            SnackConf(text = message, duration = durationMs)
        )
    }
}
