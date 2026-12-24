package com.ethran.notable.navigation

import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.navigation.navArgument
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.editor.EditorDestination
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickNavAnchorTest {

    /** The favorite opens in an editor of its own, which doesn't know where QuickNav was opened. */
    @Test
    fun afterAFavoriteFromAnotherNotebook_theAnchorGoesBackToThePageAndItsNotebook() =
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val navController = NavHostController(ApplicationProvider.getApplicationContext()).apply {
                navigatorProvider.addNavigator(ComposeNavigator())
                graph = createGraph(startDestination = "library") {
                    composable("library") {}
                    composable(
                        EditorDestination.routeWithArgs,
                        listOf(navArgument(EditorDestination.BOOK_ID_ARG) { type = NavType.StringType; nullable = true }),
                    ) {}
                }
            }
            val navigator = NotableNavigator(navController, hasUsableStorage = true)
            fun open(pageId: String, bookId: String) {
                navigator.goToEditor(pageId, bookId)
                navigator.currentPageId = pageId
            }

            open("page", "notebook")
            navigator.openQuickNav()
            open("favorite", "another notebook")
            assertTrue(navigator.shouldAnchorBeVisible())
            navigator.goToAnchor()

            val shown = navController.currentBackStackEntry!!.arguments!!
            assertEquals("page", shown.getString(EditorDestination.PAGE_ID_ARG))
            assertEquals("notebook", shown.getString(EditorDestination.BOOK_ID_ARG))
        }
}
