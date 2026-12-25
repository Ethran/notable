package com.ethran.notable.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.Image
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Folder
import com.ethran.notable.data.db.Page
import com.ethran.notable.editor.ui.toolbar.ToolbarButton
import com.ethran.notable.ui.noRippleClickable
import com.ethran.notable.ui.viewmodels.QuickNavUiState
import com.ethran.notable.ui.viewmodels.QuickNavViewModel
import com.ethran.notable.ui.viewmodels.ScrubberState
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.launch

private val logQuickNav = ShipBook.getLogger("QuickNav")

@Composable
fun QuickNav(
    currentPageId: String?,
    quickNavSourcePageId: String?,
    onClose: () -> Unit,
    goToPage: (Page) -> Unit,
    goToFolder: (String?) -> Unit,
    viewModel: QuickNavViewModel = hiltViewModel(),
) {
    // Observe the UI State lifecycle-safely
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    // Load data when the page changes, or the favorites do: by the heart, or a page's menu
    LaunchedEffect(currentPageId, GlobalAppSettings.current.quickNavPages) {
        viewModel.loadPageData(currentPageId)
    }

    QuickNavContent(
        currentPageId = currentPageId,
        uiState = uiState,
        onClose = {
            logQuickNav.d("outside tap -> close")
            onClose()
        },
        onNavigateBreadcrumb = { goToFolder(it) },
        onToggleFavorite = viewModel::toggleFavorite,
        onGenerateBookPreviews = viewModel::generateThumbnailsForCurrentBook,
        onScrubStart = viewModel::onScrubStart,
        onScrubPreview = viewModel::onScrubPreview,
        onScrubEnd = viewModel::onScrubEnd,
        onScrubAbandoned = viewModel::onScrubAbandoned,
        onReturnClick = { viewModel.onReturnClick(quickNavSourcePageId) },
        goToPage = { scope.launch { viewModel.loadFavorite(it.id)?.let(goToPage) } },
    )
}

@Composable
fun QuickNavContent(
    currentPageId: String?,
    uiState: QuickNavUiState,
    onClose: () -> Unit,
    onNavigateBreadcrumb: (String?) -> Unit,
    onToggleFavorite: () -> Unit,
    onGenerateBookPreviews: () -> Unit,
    onScrubStart: () -> Unit,
    onScrubPreview: (Int) -> Unit,
    onScrubEnd: (Int) -> Unit,
    onScrubAbandoned: () -> Unit,
    onReturnClick: () -> Unit,
    goToPage: (Page) -> Unit,
) {
    // uiState may still describe the previous page while its load is in flight.
    // The scrubber is gated on notebook membership, not page identity, so it stays mounted across a scrub.
    val isStateForPage = uiState.pageId != null && uiState.pageId == currentPageId
    val scrubber = uiState.scrubber
    val scrubberIndex = scrubber?.pageIds?.indexOf(currentPageId) ?: -1

    Column(
        Modifier
            .fillMaxWidth()
            .fillMaxHeight()
    ) {
        // Tap outside to dismiss
        Spacer(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .noRippleClickable(onClick = onClose)
        )

        // Top divider above the sheet
        Box(
            modifier = Modifier
                .height(1.dp)
                .fillMaxWidth()
                .background(Color.Black)
        )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                // Takes the touches that miss its controls (around the slider, its padding): the
                // editor below would take a hold there for a selection.
                .pointerInput(Unit) {}
                .padding(10.dp)
        ) {

            // Header row: Breadcrumb on the left, Favorite toggle on the right
            QuickNavHeaderRow(
                folders = if (isStateForPage) uiState.breadcrumbFolders else emptyList(),
                isFavorite = isStateForPage && uiState.isCurrentPageFavorite,
                canToggleFavorite = isStateForPage,
                canGeneratePreviews = scrubberIndex >= 0,
                onNavigateBreadcrumb = onNavigateBreadcrumb,
                onToggleFavorite = onToggleFavorite,
                onGenerateBookPreviews = onGenerateBookPreviews
            )

            ShowPagesRow(
                pages = uiState.favoritePages,
                currentPageId = currentPageId,
                title = "Favorite pages",
                onSelectPage = goToPage
            )

            if (scrubber != null && scrubberIndex >= 0) {
                Spacer(modifier = Modifier.height(12.dp))

                Row(modifier = Modifier.fillMaxWidth()) {
                    PageHorizontalSliderWithReturn(
                        pageCount = scrubber.pageIds.size,
                        currentIndex = scrubberIndex,
                        favIndexes = scrubber.favoriteIndexes,
                        onDragStart = onScrubStart,
                        onPreviewIndexChanged = onScrubPreview,
                        onDragEnd = onScrubEnd,
                        onDragAbandoned = onScrubAbandoned,
                        onReturnClick = onReturnClick
                    )
                }
            }
        }
    }
}

@Composable
private fun QuickNavHeaderRow(
    folders: List<Folder>,
    isFavorite: Boolean,
    canToggleFavorite: Boolean,
    canGeneratePreviews: Boolean,
    onNavigateBreadcrumb: (String?) -> Unit,
    onToggleFavorite: () -> Unit,
    onGenerateBookPreviews: () -> Unit
) {
    Row(modifier = Modifier.fillMaxWidth()) {
        BreadCrumb(
            folders = folders, fontSize = 16, onSelectFolderId = onNavigateBreadcrumb
        )

        Spacer(modifier = Modifier.weight(1f))

        ToolbarButton(
            imageVector = if (isFavorite) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
            onSelect = {
                if (canToggleFavorite) {
                    onToggleFavorite()
                } else {
                    logQuickNav.w("favorite toggle ignored, page not loaded")
                }
            })

        ToolbarButton(
            imageVector = Icons.Filled.Image,
            onSelect = {
                if (canGeneratePreviews) {
                    onGenerateBookPreviews()
                } else {
                    logQuickNav.w("generate previews ignored, no book pages")
                }
            }
        )
    }
}


@Preview(showBackground = true)
@Composable
fun QuickNavContentPreview() {
    QuickNavContent(
        currentPageId = "page4",
        uiState = QuickNavUiState(
            favoritePages = listOf(Page(id = "page4")),
            pageId = "page4",
            folderId = "folder1",
            isCurrentPageFavorite = true,
            scrubber = ScrubberState(
                pageIds = List(10) { "page$it" },
                favoriteIndexes = listOf(0, 4, 9),
            ),
        ),
        onClose = {},
        onNavigateBreadcrumb = {},
        onToggleFavorite = {},
        onGenerateBookPreviews = {},
        onScrubStart = {},
        onScrubPreview = {},
        onScrubEnd = {},
        onScrubAbandoned = {},
        onReturnClick = {},
        goToPage = {},
    )
}