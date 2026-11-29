package com.ethran.notable.io

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.events.DefaultAppEventBus
import com.ethran.notable.data.model.SheetLayout
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.ScreenSizeRule
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream

/**
 * A .xopp page is the page's export size, A4 wide. A page with a sheet is the sheet, and every
 * stroke is kept, beside the sheet too, since a .xopp stays editable (a linked notebook's is
 * rewritten on every close). An infinite page is as wide as its ink, at least the screen upright.
 */
@RunWith(AndroidJUnit4::class)
class XoppPageSizeTest {

    // Held sideways: the export must not take this screen's width.
    @get:Rule
    val screen = ScreenSizeRule(1800, 1200)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var xopp: XoppFile

    @Before
    fun setUp() {
        db = TestDatabaseFactory.createInMemory(context)
        xopp = XoppFile(
            context, PageRepository(db.pageDao()), BookRepository(db.notebookDao(), db.pageDao()), DefaultAppEventBus(),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun aSheetPage_isItsSheet_withEveryStrokeKept() = runBlocking {
        val sheet = SheetSize(1190, 1684) // A4's proportions
        val page = Page(sheet = sheet)
        db.pageDao().create(page)
        db.strokeDao().create(
            listOf(
                testStroke(page.id, x = 100f, y = 100f),
                testStroke(page.id, x = sheet.width - 20f, y = 200f), // crosses the right edge
                testStroke(page.id, x = sheet.width + 100f, y = 300f), // beside the sheet
                testStroke(page.id, x = 100f, y = sheet.height + 100f), // below it
            ),
        )

        val xml = export(page.id)

        val (width, height) = Regex("<page width=\"([\\d.]+)\" height=\"([\\d.]+)\"").find(xml)!!.destructured
        assertEquals(595f, width.toFloat(), 0.01f)
        assertEquals(842f, height.toFloat(), 0.5f)
        assertEquals(4, Regex("<stroke ").findAll(xml).count())
    }

    @Test
    fun anEndlessSheetPage_isTheSheetsItsInkReaches() = runBlocking {
        val sheet = SheetSize(1190, 1684, SheetLayout.ENDLESS)
        val page = Page(sheet = sheet)
        db.pageDao().create(page)
        db.strokeDao().create(listOf(testStroke(page.id, x = 100f, y = sheet.height + 100f)))

        val xml = export(page.id)

        val (height) = Regex("<page width=\"[\\d.]+\" height=\"([\\d.]+)\"").find(xml)!!.destructured
        assertEquals("two A4 pages tall", 2 * 842f, height.toFloat(), 0.5f)
    }

    /** Ink beyond the screen's short side widens the page, so it fits A4's width. */
    @Test
    fun anInfinitePage_isAsWideAsItsInk() = runBlocking {
        val page = Page()
        db.pageDao().create(page)
        // Spans 1,500 to 1,540; with the 50-pixel border the page is 1,590 wide.
        db.strokeDao().create(listOf(testStroke(page.id, x = 1500f, y = 100f)))

        assertEquals(1500f * 595f / 1590f, firstStrokeX(export(page.id)), 0.01f)
    }

    /** Narrow ink leaves an infinite page as wide as the screen's short side, held either way. */
    @Test
    fun anInfinitePage_isAsWideAsTheScreensShortSide() = runBlocking {
        val page = Page()
        db.pageDao().create(page)
        // 600 pixels in from the left: halfway across at the short side, 1200.
        db.strokeDao().create(listOf(testStroke(page.id, x = 600f, y = 100f)))

        assertEquals(595f / 2, firstStrokeX(export(page.id)), 0.01f)
    }

    private suspend fun export(pageId: String): String {
        val out = ByteArrayOutputStream()
        xopp.writeToXoppStream(ExportTarget.Page(pageId), out)
        return GZIPInputStream(out.toByteArray().inputStream()).bufferedReader().readText()
    }

    /** The x of the first stroke's first point, in points. */
    private fun firstStrokeX(xml: String): Float =
        Regex("<stroke [^>]*>([\\d.]+) ").find(xml)!!.groupValues[1].toFloat()
}
