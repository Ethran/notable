package com.ethran.notable.navigation

import android.content.Context
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.ComposeNavigator
import androidx.navigation.compose.composable
import androidx.navigation.createGraph
import androidx.navigation.navArgument
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Page
import com.ethran.notable.editor.EditorDestination
import com.ethran.notable.navigation.DeepLinkResolver.Target
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createAppRepositoryForTest
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The way back to the page QuickNav was opened on. */
@RunWith(AndroidJUnit4::class)
class QuickNavAnchorTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    /** The favorite opens in an editor of its own, which doesn't know where QuickNav was opened. */
    @Test
    fun afterAFavoriteFromAnotherNotebook_theAnchorKnowsThePage() =
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val navController = NavHostController(context).apply {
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
            assertEquals("page", navigator.quickNavSourcePageId)
        }

    /** The anchor opens its page like a link. In a deleted page, what is written would be lost. */
    @Test(timeout = 30_000)
    fun pageLink_opensThePageInItsNotebook_butNotOnceItIsDeleted() = runBlocking {
        val db = TestDatabaseFactory.createInMemory(context)
        try {
            val repository = createAppRepositoryForTest(context, db)
            val resolver = DeepLinkResolver(repository, mockk(), this)
            val notebook = Notebook(pageIds = listOf("page", "other page"))
            repository.bookRepository.create(notebook)
            for (id in notebook.pageIds) repository.pageRepository.create(Page(id = id, notebookId = notebook.id))

            assertEquals(Target.Editor("page", notebook.id), resolver.resolve(DeepLink.Page("page")))
            repository.deletePage("page")
            assertTrue(resolver.resolve(DeepLink.Page("page")) is Target.Failed)
        } finally {
            db.close()
        }
    }
}
