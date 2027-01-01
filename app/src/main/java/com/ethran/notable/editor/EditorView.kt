package com.ethran.notable.editor

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.ui.EditorSurface
import com.ethran.notable.editor.ui.ScrollHandleIndicators
import com.ethran.notable.editor.ui.ScrollIndicators
import com.ethran.notable.editor.ui.SelectedBitmap
import com.ethran.notable.editor.ui.toolbar.PositionedToolbar
import com.ethran.notable.gestures.EditorGestureReceiver
import com.ethran.notable.navigation.NavigationDestination
import com.ethran.notable.ui.LocalSnackContext
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.convertDpToPixel
import com.ethran.notable.ui.theme.InkaTheme
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.flow.filterNotNull

private val log = ShipBook.getLogger("EditorView")

object EditorDestination : NavigationDestination {
    override val route = "editor"

    const val PAGE_ID_ARG = "pageId"
    const val BOOK_ID_ARG = "bookId"

    // Unified route: editor/{pageId}?bookId={bookId}
    val routeWithArgs = "$route/{$PAGE_ID_ARG}?$BOOK_ID_ARG={$BOOK_ID_ARG}"

    /**
     * Helper to create the path. If bookId is null, it just won't be appended.
     */
    fun createRoute(pageId: String, bookId: String? = null): String {
        return "$route/$pageId" + if (bookId != null) "?$BOOK_ID_ARG=$bookId" else ""
    }
}


@Composable
fun EditorView(
    initialPageId: String,
    bookId: String?,
    isQuickNavOpen: Boolean,

    // navigation callbacks
    onPageChange: (String) -> Unit,
    goToLibrary: (folderId: String?) -> Unit,
    goToPages: (bookId: String) -> Unit,
    goToBugReport: () -> Unit,

    viewModel: EditorViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val snackManager = LocalSnackContext.current
    val scope = rememberCoroutineScope()

    // Single point of entry for loading book data based on the pageId from Navigation
    // Should not be used for regular page switching
    LaunchedEffect(initialPageId) {
        log.v("EditorView: pageId changed to $initialPageId, loading data")
        viewModel.loadToolbarState(bookId, initialPageId)
    }

    BoxWithConstraints {
        val height = convertDpToPixel(this.maxHeight, context).toInt()
        val width = convertDpToPixel(this.maxWidth, context).toInt()

        // Here we load initial page into the memory
        val page = remember {
            PageView(
                context = context,
                coroutineScope = scope,
                pageDataManager = viewModel.pageDataManager,
                pageLeases = viewModel.pageLeases,
                appRepository = viewModel.appRepository,
                initialPageId = initialPageId,
                viewWidth = width,
                viewHeight = height,
                snackManager = snackManager,
                onPageShown = { viewModel.onPageShown(it, bookId) },
                onPageLeft = viewModel::onPageLeft,
                onFocusMoved = { viewModel.onFocusMoved(it, bookId) },
                liftedIds = { viewModel.selectionState.liftedIds },
            )
        }

        val history = remember(page) { viewModel.createHistory(page) }

        val editorControlTower = remember {
            EditorControlTower(
                scope = scope,
                page = page,
                history = history,
                viewModel = viewModel,
                clipboardStore = ClipboardStore,
            )
        }


        LaunchedEffect(isQuickNavOpen) {
            // QuickNav can copy and delete pages, and a strip is shown anew then: what was moved is put down first.
            if (isQuickNavOpen) editorControlTower.dropSelection()
            viewModel.onToolbarAction(ToolbarAction.UpdateQuickNavOpen(isQuickNavOpen))
        }

        // Initialize ViewModel with persisted settings on first composition
        LaunchedEffect(Unit) {
            viewModel.initFromPersistedSettings()
        }

//         val editorControlTower = remember {
//             EditorControlTower(scope, page, history, editorState, context, appRepository).apply { registerObservers() }
        DisposableEffect(editorControlTower) {
            editorControlTower.registerObservers()
            onDispose {
                editorControlTower.unregisterObservers()
            }
        }

        // Collect UI Events from ViewModel (navigation )
        LaunchedEffect(Unit) {
            viewModel.uiEvents.collect { event ->
                when (event) {
                    is EditorUiEvent.NavigateToLibrary -> {
                        goToLibrary(event.folderId)
                    }

                    is EditorUiEvent.NavigateToPages -> {
                        goToPages(event.bookId)
                    }

                    EditorUiEvent.NavigateToBugReport -> {
                        goToBugReport()
                    }
                }
            }
        }

        // Collect Canvas Commands from ViewModel
        LaunchedEffect(Unit) {
            viewModel.canvasCommands.collect { command ->
                when (command) {
                    CanvasCommand.Undo -> editorControlTower.undo()
                    CanvasCommand.Redo -> editorControlTower.redo()
                    CanvasCommand.Paste -> editorControlTower.selection.paste()
                    CanvasCommand.ResetView -> editorControlTower.resetZoomAndScroll()
                    is CanvasCommand.ChangeFit -> editorControlTower.setFit(command.fit)
                    CanvasCommand.ClearAllStrokes -> {
                        editorControlTower.dropSelection() // so that one undo brings everything back
                        CanvasEventBus.clearPageSignal.emit(Unit)
                        snackManager.showOrUpdateSnack(
                            SnackConf(
                                text = "Cleared all strokes",
                                duration = 2000
                            )
                        )
                    }

                    CanvasCommand.RefreshCanvas -> {
                        CanvasEventBus.reloadFromDb.emit(Unit)
                    }

                    is CanvasCommand.CopyImageToCanvas -> {
                        CanvasEventBus.addImageByUri.value = command.uri
                    }
                }
            }
        }

        val toolbarState by viewModel.toolbarState.collectAsStateWithLifecycle()
        val scrollIndicatorsActive by viewModel.scrollIndicatorsActive.collectAsStateWithLifecycle()

        // Each page request applied: the view shows it, and the navigation state follows a change.
        LaunchedEffect(viewModel) {
            var pageId = page.currentPageId
            viewModel.pageRequest.filterNotNull().collect { request ->
                log.v("EditorView: page request ${request.number} for ${request.pageId}")
                // It floats where the view is now. A strip may leave that for the page in focus too.
                val leaves = request.pageId != page.currentPageId || page.showsStrip && request.move.setsView
                if (leaves) editorControlTower.dropSelection()
                page.changePage(request)
                if (request.pageId != pageId) onPageChange(request.pageId)
                pageId = request.pageId
            }
        }

        // Sync PageView state to ViewModel for Toolbar rendering.
        LaunchedEffect(page) { page.viewFit.collect(viewModel::showViewFit) }

        DisposableEffect(Unit) {
            onDispose {
                // Before the page closes: puts an open selection down, and ends its fast refresh.
                editorControlTower.dropSelection()
                viewModel.onDispose(page)
            }
        }



        InkaTheme {
            EditorGestureReceiver(actions = editorControlTower)
            EditorSurface(
                viewModel = viewModel,
                page = page,
                history = history,
                selection = editorControlTower.selection,
            )
            SelectedBitmap(editorControlTower.selection)
            PositionedToolbar(viewModel = viewModel)
            when (GlobalAppSettings.current.scrollIndicatorStyle) {
                AppSettings.ScrollIndicatorStyle.Strip -> ScrollIndicators(
                    page = page,
                    actions = editorControlTower,
                    active = scrollIndicatorsActive,
                    toolbarOpen = toolbarState.isToolbarOpen,
                    onHoldChange = viewModel::setScrollIndicatorHeld,
                )
                AppSettings.ScrollIndicatorStyle.Handle -> ScrollHandleIndicators(
                    page = page,
                    actions = editorControlTower,
                    active = scrollIndicatorsActive,
                    toolbarOpen = toolbarState.isToolbarOpen,
                    onHoldChange = viewModel::setScrollIndicatorHeld,
                )
                AppSettings.ScrollIndicatorStyle.Passive -> ScrollIndicators(
                    page = page,
                    actions = editorControlTower,
                    active = false,
                    toolbarOpen = toolbarState.isToolbarOpen,
                    onHoldChange = {},
                )
            }
        }
    }
}
