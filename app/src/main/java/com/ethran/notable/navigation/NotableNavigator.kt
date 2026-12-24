package com.ethran.notable.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.compose.rememberNavController
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.EditorDestination
import com.ethran.notable.editor.utils.refreshScreen
import com.ethran.notable.ui.views.BugReportDestination
import com.ethran.notable.ui.views.LibraryDestination
import com.ethran.notable.ui.views.NewNotebookDestination
import com.ethran.notable.ui.views.PagesDestination
import com.ethran.notable.ui.views.SystemInformationDestination
import com.ethran.notable.ui.views.WelcomeDestination
import com.ethran.notable.utils.hasUsableStorage
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

private val log = ShipBook.getLogger("NotableAppState")

@Composable
fun rememberNotableAppState(
    navController: NavHostController = rememberNavController(),
    coroutineScope: CoroutineScope = rememberCoroutineScope()
): NotableNavigator {
    val context = LocalContext.current
    return remember(navController, context, coroutineScope) {
        NotableNavigator(navController, hasUsableStorage(context), coroutineScope)
    }
}

@Stable
class NotableNavigator(
    val navController: NavHostController,
    private val hasUsableStorage: Boolean,
    private val coroutineScope: CoroutineScope
) {
    var isQuickNavOpen by mutableStateOf(false)
    var currentPageId by mutableStateOf<String?>(null)

    /** The page QuickNav was opened on, to return to. */
    var quickNavSourcePageId by mutableStateOf<String?>(null)
        private set

    val startDestination: String
        get() = if (GlobalAppSettings.current.showWelcome || !hasUsableStorage) WelcomeDestination.route
        else LibraryDestination.route

    fun openQuickNav() {
        quickNavSourcePageId = currentPageId
        isQuickNavOpen = true
    }

    fun closeQuickNav() {
        isQuickNavOpen = false
        coroutineScope.launch { refreshScreen() }
    }

    fun shouldAnchorBeVisible(): Boolean {
        return isQuickNavOpen && quickNavSourcePageId != null && quickNavSourcePageId != currentPageId
    }

    fun goToLibrary(folderId: String?) {
        navController.navigate(LibraryDestination.createRoute(folderId))
    }

    fun goToEditor(pageId: String, bookId: String?) {
        navController.navigate(EditorDestination.createRoute(pageId, bookId))
    }

    /**
     * Like [goToEditor], but stays put when [pageId] is already open in the editor, and replaces
     * the editor when it has another page of the same notebook open, so following links doesn't
     * pile up pages to go back through.
     */
    fun showPage(pageId: String, bookId: String?) {
        val editor = navController.currentBackStackEntry
            ?.takeIf { it.destination.route == EditorDestination.routeWithArgs }
        if (editor != null && pageId == currentPageId) return
        val sameBook = editor?.takeIf {
            bookId != null && it.arguments?.getString(EditorDestination.BOOK_ID_ARG) == bookId
        }
        navController.navigate(EditorDestination.createRoute(pageId, bookId)) {
            if (sameBook != null) popUpTo(sameBook.destination.id) { inclusive = true }
        }
    }

    /** Opens a notebook just made on the new-notebook screen, in that screen's place. */
    fun openNewNotebook(pageId: String, bookId: String) {
        navController.navigate(EditorDestination.createRoute(pageId, bookId)) {
            popUpTo(NewNotebookDestination.routeWithArgs) { inclusive = true }
        }
    }

    val isOnWelcome: Boolean
        get() = navController.currentDestination?.route == WelcomeDestination.route

    fun goBack() {
        navController.popBackStack()
    }

    fun goToWelcome() {
        navController.navigate(WelcomeDestination.route)
    }

    fun goToSystemInfo() {
        navController.navigate(SystemInformationDestination.route)
    }

    fun goToBugReport(){
        navController.navigate(BugReportDestination.route)
    }

    fun goToPages(bookId: String) {
        navController.navigate(PagesDestination.createRoute(bookId))
    }

    fun onPageChange(backStackEntry: NavBackStackEntry, newPageId: String) {
        // SAVE new pageId in savedStateHandle - do not call navigate
        backStackEntry.savedStateHandle["pageId"] = newPageId
        currentPageId = newPageId
        log.d("Editor changed page -> saved pageId=$newPageId (no navigate, no recreate)")
    }

    /**
     * Resolves the pageId from the backStackEntry (prioritizing saved state),
     * synchronizes the internal state, and ensures the SavedStateHandle is updated.
     */
    fun resolveAndSyncPageId(backStackEntry: NavBackStackEntry): String {

        // Priority: SavedStateHandle (for process death/recomposition) > Nav Argument
        val newCurrentPageId =
            backStackEntry.savedStateHandle.get<String>(EditorDestination.PAGE_ID_ARG)
                ?: backStackEntry.arguments?.getString(EditorDestination.PAGE_ID_ARG)!!

        // Sync state
        currentPageId = newCurrentPageId
        backStackEntry.savedStateHandle[EditorDestination.PAGE_ID_ARG] = currentPageId
        return newCurrentPageId
    }

    fun cleanCurrentPageId() {
        currentPageId = null
    }
}
