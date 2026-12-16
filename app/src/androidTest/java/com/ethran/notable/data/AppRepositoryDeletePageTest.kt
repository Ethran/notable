package com.ethran.notable.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.PageDao
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createAppRepositoryForTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppRepositoryDeletePageTest {
    @Test(timeout = 30_000)
    fun failedDeletionKeepsThePageAndItsNotebookEntry() = runBlocking {
        val context: Context = ApplicationProvider.getApplicationContext()
        val db = TestDatabaseFactory.createInMemory(context)
        try {
            val pageDao = db.pageDao()
            val failure = IllegalStateException("Page deletion failed")
            val failingPageDao = object : PageDao by pageDao {
                override suspend fun delete(pageId: String) {
                    pageDao.delete(pageId)
                    throw failure
                }
            }
            val repo = createAppRepositoryForTest(context, db, pageDao = failingPageDao)
            val notebook = Notebook(title = "Notes")
            repo.bookRepository.create(notebook)
            val before = repo.bookRepository.getById(notebook.id)!!
            val pageId = before.pageIds.single()

            assertEquals(failure.message, runCatching { repo.deletePage(pageId) }.exceptionOrNull()?.message)

            assertNotNull(repo.pageRepository.getById(pageId))
            assertEquals(before, repo.bookRepository.getById(notebook.id))
        } finally {
            db.close()
        }
    }
}
