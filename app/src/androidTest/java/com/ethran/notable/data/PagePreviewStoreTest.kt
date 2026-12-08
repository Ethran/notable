package com.ethran.notable.data

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageView
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The pages an editor leaves: handed to the thumbnail queue once their edits are saved, even once
 * the editor has closed.
 */
@RunWith(AndroidJUnit4::class)
class PagePreviewStoreTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var data: PageDataTestHarness

    @Before
    fun setUp() {
        data = PageDataTestHarness(app)
    }

    @After
    fun tearDown() {
        data.close()
    }

    // Opens an editor view on [pageId], waits until the page is loaded, lets [edit] change it, and
    // closes the view and its scope, as closing the editor does.
    private fun showAndClose(store: PagePreviewStore, pageId: String, edit: (PageView) -> Unit = {}) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val view = PageView(
            context = app,
            coroutineScope = scope,
            pageDataManager = data.pageDataManager,
            pageLeases = PageLeases(data.pageDataManager),
            appRepository = data.appRepository,
            initialPageId = pageId,
            viewWidth = 400,
            viewHeight = 600,
            snackManager = SnackState(),
            onPageLeft = store::request,
        )
        assertTrue(waitForCondition(5000) {
            view.isTransformationAllowed && data.pageDataManager.validatePageDataLoaded(pageId)
        })
        edit(view)
        view.disposeOldPage()
        scope.cancel()
    }

    @Test(timeout = 60000)
    fun pagesLeft_areHandedOver_onceTheirEditsAreSaved() = runBlocking {
        val store = PagePreviewStore(app, data.appRepository, data.pageSaver)
        val (untouched, edited) = TestNotebookSeeder.seedNotebook(data.db, pageCount = 2, strokesPerPage = 5).pageIds
        val before = data.db.pageDao().getById(edited)!!.updatedAt.time

        showAndClose(store, untouched)
        showAndClose(store, edited) { it.addStrokes(listOf(testStroke(edited, y = 300f))) }

        val handedOver = mutableSetOf<String>()
        withTimeout(20000) {
            while (edited !in handedOver) handedOver += store.pagesLeft.receive()
        }
        assertTrue("untouched page handed over", untouched in handedOver)
        assertTrue("edit saved before the hand-over", data.db.pageDao().getById(edited)!!.updatedAt.time > before)
    }
}
