package com.ethran.notable.ui.viewmodels

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.data.db.Folder
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createAppRepositoryForTest
import com.ethran.notable.testing.waitForCondition
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Date

@RunWith(AndroidJUnit4::class)
class FolderConfigViewModelTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val db = TestDatabaseFactory.createInMemory(context)
    private val folders = createAppRepositoryForTest(context, db).folderRepository

    @After
    fun tearDown() = db.close()

    /**
     * The sync keeps the newer of the two folders, or else the old name comes back. That one may
     * have been given on a device whose clock is ahead.
     */
    @Test(timeout = 30000)
    fun renamedFolder_isNewerThanBefore() = runBlocking {
        val ahead = Date(System.currentTimeMillis() + 60_000)
        val folder = Folder(title = "Old name", createdAt = ahead, updatedAt = ahead)
        folders.create(folder)
        val viewModel = FolderConfigViewModel(folders)

        InstrumentationRegistry.getInstrumentation().runOnMainSync { viewModel.setTitle(folder, "New name") }

        val stored = { runBlocking { folders.get(folder.id)!! } }
        assertTrue(waitForCondition(5000) { stored().title == "New name" })
        assertTrue(stored().updatedAt.after(folder.updatedAt))
    }
}
