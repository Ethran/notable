package com.ethran.notable.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.ethran.notable.editor.utils.autoEInkAnimationOnScroll
import com.ethran.notable.gestures.quickNavGesture
import com.ethran.notable.navigation.DeepLink
import com.ethran.notable.navigation.DeepLinkHandler
import com.ethran.notable.navigation.DeepLinkResolver
import com.ethran.notable.navigation.NavRequests
import com.ethran.notable.navigation.NotableNavHost
import com.ethran.notable.navigation.rememberNotableAppState
import com.ethran.notable.ui.SnackBar
import com.ethran.notable.ui.SnackDispatcher
import com.ethran.notable.ui.SnackState


@Composable
fun NotableApp(
    snackState: SnackState,
    snackDispatcher: SnackDispatcher,
    navRequests: NavRequests,
    deepLinkResolver: DeepLinkResolver,
) {
    val appNavState = rememberNotableAppState()
    DeepLinkHandler(navRequests.requests, deepLinkResolver, appNavState, snackDispatcher)
    Box(
        Modifier
            .background(Color.White)
            .fillMaxSize()
            .autoEInkAnimationOnScroll()
            .quickNavGesture { appNavState.openQuickNav() }
    ) {
        NotableNavHost(appNavigator = appNavState)


        // overlays
        if (appNavState.isQuickNavOpen) {
            QuickNav(
                currentPageId = appNavState.currentPageId,
                quickNavSourcePageId = appNavState.quickNavSourcePageId,
                onClose = { appNavState.closeQuickNav() },
                goToPage = { page -> appNavState.goToEditor(page.id, page.notebookId) },
                goToFolder = { folderId -> appNavState.goToLibrary(folderId) }
            )
        }

        if (appNavState.shouldAnchorBeVisible()) {
            Anchor(
                onClose = {
                    // Like a link: with the notebook the page is in, and not if it was deleted.
                    appNavState.quickNavSourcePageId?.let { navRequests.open(DeepLink.Page(it)) }
                    appNavState.closeQuickNav()
                }
            )
        }
    }
    Box(
        Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(Color.Black)
    )
    SnackBar(state = snackState, dispatcher = snackDispatcher)
}