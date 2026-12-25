package com.ethran.notable.ui.viewmodels

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createAppRepositoryForTest
import com.ethran.notable.ui.DefaultSnackDispatcher
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickNavViewModelTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = TestDatabaseFactory.createInMemory(context)
    private val repository = createAppRepositoryForTest(context, db)

    @After
    fun tearDown() = db.close()

    /** QuickNav still shows a page that sync deleted meanwhile. What is written there would be lost. */
    @Test(timeout = 30000)
    fun favoriteDeletedMeanwhile_doesNotOpen() = runBlocking {
        val notebook = Notebook()
        val pageId = repository.bookRepository.create(notebook)
        val snacks = DefaultSnackDispatcher()
        val viewModel = QuickNavViewModel(repository, mockk(), snacks)

        assertEquals(notebook.id, viewModel.loadFavorite(pageId)?.notebookId)
        assertTrue(snacks.activeSnacks.value.isEmpty())
        repository.pageRepository.delete(pageId)
        assertNull(viewModel.loadFavorite(pageId))
        assertEquals("Page not found", snacks.activeSnacks.value.single().text)
    }
}
