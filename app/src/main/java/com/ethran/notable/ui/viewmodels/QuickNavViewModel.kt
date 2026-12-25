package com.ethran.notable.ui.viewmodels


import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Folder
import com.ethran.notable.data.db.Page
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.io.ThumbnailQueue
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.SnackDispatcher
import dagger.hilt.android.lifecycle.HiltViewModel
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject


/** Scrubber data for a notebook with 2+ pages; null in [QuickNavUiState] means no scrubber. */
data class ScrubberState(
    val pageIds: List<String>,
    val favoriteIndexes: List<Int> = emptyList(),
) {
    fun pageAt(index: Int): String? = pageIds.getOrNull(index)
}

/** Everything QuickNav shows about one page, loaded and published together. */
data class QuickNavUiState(
    /** The page this state describes. May lag the page on screen. */
    val pageId: String? = null,
    val folderId: String? = null,
    val breadcrumbFolders: List<Folder> = emptyList(),
    val bookId: String? = null,
    val isCurrentPageFavorite: Boolean = false,
    val favoritePages: List<Page> = emptyList(),
    val scrubber: ScrubberState? = null,
)


@HiltViewModel
class QuickNavViewModel @Inject constructor(
    private val appRepository: AppRepository,
    private val thumbnailQueue: ThumbnailQueue,
    private val snackDispatcher: SnackDispatcher,
) : ViewModel() {
    private val pageRepository = appRepository.pageRepository
    private val bookRepository = appRepository.bookRepository
    private val kv = appRepository.kvProxy
    private val log = ShipBook.getLogger("QuickNavViewModel")

    private val _uiState = MutableStateFlow(QuickNavUiState())
    val uiState: StateFlow<QuickNavUiState> = _uiState.asStateFlow()
    private var lastScrubEndTargetPageId: String? = null

    /** The id of this scrubber's last scrub ([CanvasEventBus.quickNav]); null before the first. */
    private var scrub: Int? = null

    private var loadJob: Job? = null

    // Publish the whole state in one write; cancelling the previous job guarantees a stale load never lands.
    fun loadPageData(pageId: String?) {
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            _uiState.value = withContext(Dispatchers.IO) {
                try {
                    loadState(pageId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.e("Failed to load QuickNav state for page $pageId: ${e.message}")
                    QuickNavUiState()
                }
            }
        }
    }

    private suspend fun loadState(pageId: String?): QuickNavUiState {
        val page = pageId?.let { runCatching { pageRepository.getById(it) }.getOrNull() }
        val favorites = GlobalAppSettings.current.quickNavPages

        return QuickNavUiState(
            pageId = page?.id,
            folderId = page?.parentFolderId,
            breadcrumbFolders = appRepository.folderRepository.getFolderPath(page?.parentFolderId),
            bookId = page?.notebookId,
            isCurrentPageFavorite = page?.id in favorites,
            favoritePages = pageRepository.getByIds(favorites),
            scrubber = page?.notebookId?.let { loadScrubber(it, favorites) },
        )
    }

    private suspend fun loadScrubber(bookId: String, favorites: List<String>): ScrubberState? {
        val book = bookRepository.getById(bookId)
        if (book == null || book.pageIds.size < 2) return null

        val favIndexes = book.pageIds.mapIndexedNotNull { idx, id ->
            if (favorites.contains(id)) idx else null
        }
        return ScrubberState(pageIds = book.pageIds, favoriteIndexes = favIndexes)
    }

    fun toggleFavorite() {
        val state = _uiState.value
        val pageId = state.pageId ?: return
        // Sets the opposite of the heart shown rather than toggling, so the change means the same
        // if it is applied again to settings loaded later.
        val favorite = !state.isCurrentPageFavorite

        kv.updateAppSettings { settings ->
            val favorites = settings.quickNavPages
            settings.copy(
                quickNavPages = when {
                    !favorite -> favorites.filterNot { it == pageId }
                    pageId in favorites -> favorites
                    else -> favorites + pageId
                }
            )
        }
    }

    /**
     * The favorite to open. Null, with a message, if sync has deleted it since the row was loaded:
     * what is written there would be lost.
     */
    suspend fun loadFavorite(pageId: String): Page? {
        val page = pageRepository.getById(pageId)
        if (page == null) snackDispatcher.showOrUpdateSnack(SnackConf(text = "Page not found", duration = 3000))
        return page
    }

    // --- Scrubber Actions ---

    fun onScrubStart() {
        lastScrubEndTargetPageId = null
        // Now, not in a coroutine: previews requested from here on belong to this scrub.
        scrub = CanvasEventBus.quickNav.start()
    }

    /** The gesture was abandoned (the scrubber left the screen mid-drag): end it, change nothing. */
    fun onScrubAbandoned() {
        scrub?.let(CanvasEventBus.quickNav::end)
    }

    fun onScrubPreview(index: Int) {
        val pageId = _uiState.value.scrubber?.pageAt(index) ?: return
        // Taken now, not in a coroutine: the request keeps the scrub it was made in.
        val _ = CanvasEventBus.quickNav.requestPreview(pageId)
    }

    fun onScrubEnd(index: Int) {
        val targetPageId = _uiState.value.scrubber?.pageAt(index)
        val ended = scrub
        log.v("onScrubEnd: $index")
        // Gesture end callbacks can fire more than once; ignore repeated commit for same target.
        val repeated = targetPageId != null && targetPageId == lastScrubEndTargetPageId
        if (repeated) log.e("Events can be send multiple times, really")
        if (targetPageId != null) lastScrubEndTargetPageId = targetPageId
        // Numbered at the release: the preview's hand-over and the page change are the same request.
        val request = targetPageId?.takeIf { !repeated }?.let { PageRequest.to(it, PageMove.PICK) }
        // Ends the preview (CanvasObserverRegistry): at once if no page change is asked for, or
        // else once the request, asked for below, is shown.
        ended?.let { CanvasEventBus.quickNav.end(it, chosen = request) }
        request?.let { viewModelScope.launch { CanvasEventBus.changePage.emit(it) } }
    }

    fun onReturnClick(quickNavSourcePageId: String?) {
        // A page of another notebook can't be shown in this one; the anchor goes back to it.
        if (quickNavSourcePageId == null || quickNavSourcePageId !in _uiState.value.scrubber?.pageIds.orEmpty()) {
            snackDispatcher.showOrUpdateSnack(
                SnackConf(text = "Can't go back, QuickNav wasn't opened in this notebook", duration = 4000)
            )
        } else {
            CanvasEventBus.changePage.tryEmit(PageRequest.to(quickNavSourcePageId, PageMove.RETURN))
        }
    }

    fun generateThumbnailsForCurrentBook() {
        val pageIds = _uiState.value.scrubber?.pageIds ?: return
        thumbnailQueue.enqueue(pageIds)
    }
}
