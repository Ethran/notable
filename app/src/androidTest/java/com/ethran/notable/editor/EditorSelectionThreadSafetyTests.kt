package com.ethran.notable.editor

import androidx.compose.runtime.snapshots.Snapshot
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.createEditorViewModelForTest
import com.ethran.notable.testing.dummySelection
import com.ethran.notable.testing.observeOffMainThreadWrites
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Page switches and the selection. A SelectionState write off the main thread crashes composition
 * with "Unsupported concurrent change during composition".
 */
@RunWith(AndroidJUnit4::class)
class EditorSelectionThreadSafetyTests {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = TestDatabaseFactory.createInMemory(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test(timeout = 30_000)
    fun aPageRequest_leavesTheSelectionToTheSwap_andWritesNothingOffMainThread() {
        val seeded = runBlocking { TestNotebookSeeder.seedNotebook(db, pageCount = 3, strokesPerPage = 10) }
        val viewModel = createEditorViewModelForTest(ApplicationProvider.getApplicationContext(), db)
        runBlocking { viewModel.loadToolbarState(seeded.notebookId, seeded.pageIds.first()) }

        runOnMain {
            viewModel.selectionState.open(dummySelection(seeded.pageIds.first()))
        }

        val violations = observeOffMainThreadWrites(viewModel.selectionState)
        try {
            viewModel.goToNextPage()
            runBlocking {
                withTimeout(5.seconds) { viewModel.toolbarState.first { it.pageId == seeded.pageIds[1] } }
            }
            // The page left is still shown until the view swaps pages (no view here): its
            // selection stays until then.
            runOnMain { assertNotNull(viewModel.selectionState.selection) }

            assertTrue(
                "Detected writes to SelectionState outside the Main thread: ${violations.queue.joinToString()}",
                violations.queue.isEmpty(),
            )
        } finally {
            violations.dispose()
            runOnMain { viewModel.selectionState.reset() } // ends its fast refresh
        }
    }

    @Test(timeout = 30_000)
    fun theSwapClearsTheSelectionOfThePageLeft_notOneMadeOnTheNextPage() {
        val seeded = runBlocking { TestNotebookSeeder.seedNotebook(db, pageCount = 3, strokesPerPage = 1) }
        val viewModel = createEditorViewModelForTest(ApplicationProvider.getApplicationContext(), db)
        runBlocking { viewModel.loadToolbarState(seeded.notebookId, seeded.pageIds.first()) }
        val next = seeded.pageIds[1]

        runOnMain {
            viewModel.selectionState.open(dummySelection(seeded.pageIds.first()))
            viewModel.changePage(next)
            assertEquals(next, viewModel.toolbarState.value.pageId)
            // The page left is still shown while the next one is prepared: a selection made on it
            // now must not reach the next page either.
            viewModel.selectionState.open(dummySelection(seeded.pageIds.first()))
            viewModel.onPageShown(next, seeded.notebookId)
            assertNull("cleared as the pages swap", viewModel.selectionState.selection)
            // Selected on the next page before the notebook's open page is written.
            viewModel.selectionState.open(dummySelection(next))
        }
        runBlocking {
            withTimeout(5.seconds) {
                while (db.notebookDao().getById(seeded.notebookId)?.openPageId != next) delay(10.milliseconds)
            }
        }
        runOnMain {
            assertNotNull("kept once the write is done", viewModel.selectionState.selection)
            viewModel.selectionState.reset() // ends its fast refresh
        }
    }

    @Test(timeout = 30_000)
    fun aPageRequestMadeBeforeALaterOne_isDroppedWhenItsLookupFinishesLast() {
        val seeded = runBlocking { TestNotebookSeeder.seedNotebook(db, pageCount = 3, strokesPerPage = 1) }
        val viewModel = createEditorViewModelForTest(ApplicationProvider.getApplicationContext(), db)
        runBlocking { viewModel.loadToolbarState(seeded.notebookId, seeded.pageIds.first()) }

        runOnMain {
            val next = viewModel.newPageRequest() // as goToNextPage, still looking its page up
            viewModel.changePage(seeded.pageIds[2]) // a QuickNav choice made after it
            viewModel.changePage(seeded.pageIds[1], next) // the lookup finishes last
            assertEquals(seeded.pageIds[2], viewModel.toolbarState.value.pageId)
            assertEquals(seeded.pageIds[2], viewModel.pageRequest.value?.pageId)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            block()
            Snapshot.sendApplyNotifications()
        }
    }
}
