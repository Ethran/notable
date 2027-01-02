package com.ethran.notable.io

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.utils.AppResult
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ExportEngineSelectionTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var dir: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        dir = File(context.cacheDir, "export-selection-test").apply {
            deleteRecursively()
            mkdirs()
        }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun newEngine(bookRepo: BookRepository, xoppFile: XoppFile): ExportEngine {
        val saver = mockk<PageSaver>().also { coEvery { it.saveAll() } returns AppResult.Success(Unit) }
        return ExportEngine(
            context, mockk(relaxed = true), mockk(relaxed = true), bookRepo,
            mockk(relaxed = true), mockk(relaxed = true), saver, Dispatchers.IO, scope,
        ).also { it.xoppFile = xoppFile }
    }

    @Test
    fun bookExport_usesOneSnapshot_forNameAndWrittenPages() = runBlocking {
        val bookRepo = mockk<BookRepository>().also {
            coEvery { it.getById("book") } returnsMany listOf(
                Notebook(id = "book", title = "Title", pageIds = listOf("a", "b", "c")),
                Notebook(id = "book", title = "Title", pageIds = listOf("c", "a", "b")),
            )
        }
        val xoppFile = mockk<XoppFile>(relaxed = true)
        val engine = newEngine(bookRepo, xoppFile)

        val result = engine.export(
            target = ExportTarget.Book("book", pageIds = setOf("a", "c")),
            format = ExportFormat.XOPP,
            options = ExportOptions(targetFolderUri = dir.toUri(), overwrite = true),
        )

        assertEquals("Saved Title-p1_3.xopp", result)
        assertTrue(File(dir, "Title-p1_3.xopp").exists())
        coVerify(exactly = 1) { bookRepo.getById("book") }
        coVerify(exactly = 1) { xoppFile.writePagesToXoppStream(listOf("a", "c"), any()) }
    }

    @Test
    fun xoppExport_emptySelection_preservesExistingDestination() = runBlocking {
        val existing = File(dir, "Title.xopp").apply { writeText("previous export") }
        val bookRepo = mockk<BookRepository>().also {
            coEvery { it.getById("book") } returns Notebook(id = "book", title = "Title", pageIds = listOf("a"))
        }
        val xoppFile = mockk<XoppFile>(relaxed = true)
        val engine = newEngine(bookRepo, xoppFile)

        val result = engine.export(
            target = ExportTarget.Book("book", pageIds = setOf("deleted")),
            format = ExportFormat.XOPP,
            options = ExportOptions(targetFolderUri = dir.toUri(), overwrite = true),
        )

        assertEquals("No pages to export", result)
        assertEquals("previous export", existing.readText())
        coVerify(exactly = 0) { xoppFile.writePagesToXoppStream(any(), any()) }
        coVerify(exactly = 0) { xoppFile.writeToXoppStream(any(), any()) }
    }
}
