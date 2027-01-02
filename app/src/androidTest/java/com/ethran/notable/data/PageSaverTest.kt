package com.ethran.notable.data

import androidx.compose.ui.unit.IntOffset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.TestNotebookSeeder
import com.ethran.notable.testing.add
import com.ethran.notable.testing.imageRows
import com.ethran.notable.testing.move
import com.ethran.notable.testing.movedDown
import com.ethran.notable.testing.row
import com.ethran.notable.testing.rows
import com.ethran.notable.testing.testImage
import com.ethran.notable.testing.testStroke
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.utils.AppResult
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.Date
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

/**
 * Edits made through [PageDataManager] reach the database through [PageSaver] exactly as they were
 * made, whatever order they come in and however saves and page reloads fall between them.
 */
@RunWith(AndroidJUnit4::class)
class PageSaverTest {

    private lateinit var data: PageDataTestHarness
    private val pageDataManager get() = data.pageDataManager
    private val pageSaver get() = data.pageSaver

    @Before
    fun setUp() {
        data = PageDataTestHarness(ApplicationProvider.getApplicationContext())
    }

    @After
    fun tearDown() {
        data.close()
    }

    private suspend fun seedLoadedPage(strokes: Int): String {
        val pageId = TestNotebookSeeder.seedNotebook(
            data.db, pageCount = 1, strokesPerPage = strokes
        ).pageIds.single()
        pageDataManager.requestPageLoadJoin(pageId)
        return pageId
    }

    @Test(timeout = 60000)
    fun randomEditsSavesAndReloads_keepTheCacheAndTheDatabaseAsEdited() = runBlocking {
        val pages = List(2) { seedLoadedPage(strokes = 20) }
        val random = Random(7)
        // What the pages should hold, kept apart from the code under test.
        val strokes = pages.flatMap { pageDataManager.getStrokes(it) }.associateByTo(HashMap()) { it.id }
        val images = HashMap<String, Image>()
        val erased = HashMap<String, Stroke>()
        val made = ArrayDeque<PageEdit>()

        fun make(edit: PageEdit): PageEdit {
            // Moving what was erased since doesn't bring it back.
            val lost = edit.removed.ids - strokes.keys - images.keys
            edit.removed.strokes.forEach { stroke -> strokes.remove(stroke.id)?.let { erased[it.id] = it } }
            edit.added.strokes.forEach { if (it.id !in lost) strokes[it.id] = it }
            edit.removed.images.forEach { images -= it.id }
            edit.added.images.forEach { images[it.id] = it }
            return pageDataManager.applyEdit(edit)
        }

        fun <T> Collection<T>.pick(max: Int): List<T> = shuffled(random).take(random.nextInt(1, max + 1))

        suspend fun saveAndCompare() {
            assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
            for (pageId in pages) {
                assertEquals(strokes.values.filter { it.pageId == pageId }.rows(), data.storedStrokes(pageId).rows())
                assertEquals(images.values.filter { it.pageId == pageId }.imageRows(), data.storedImages(pageId).imageRows())
            }
        }

        repeat(300) { step ->
            val some = PageContent(strokes.values.pick(5), images.values.pick(2))
            when (random.nextInt(9)) {
                0, 1 -> testStroke(pages.random(random), x = random.nextFloat() * 800, y = step * 5f)
                    .let { made += make(PageEdit(added = PageContent(listOf(it)))) }

                2 -> testImage(pages.random(random), y = step * 3)
                    .let { made += make(PageEdit(added = PageContent(images = listOf(it)))) }

                3 -> made += make(PageEdit(removed = some))

                4 -> PageContent(
                    some.strokes.map { it.movedDown(random.nextFloat() * 50).copy(pageId = pages.random(random)) },
                    some.images.map { it.copy(y = it.y + 40, pageId = pages.random(random)) },
                ).let { moved -> made += make(PageEdit(some, moved).withNewIdsForMovedContent()) }

                // Undo of the last edit not undone yet.
                5 -> made.removeLastOrNull()?.let { make(it.inverse) }

                6 -> saveAndCompare()

                // What the page has lost stays away. On another page it would come back, as new ink.
                8 -> erased.values.pick(3).let { lost ->
                    made += make(PageEdit(PageContent(lost), PageContent(lost.map { it.movedDown(30f) })))
                }

                7 -> pages.random(random).let {
                    assertTrue(pageDataManager.removePage(it))
                    pageDataManager.requestPageLoadJoin(it)
                }
            }
            for (pageId in pages) {
                assertEquals("step $step", strokes.values.filter { it.pageId == pageId }.rows(), pageDataManager.getStrokes(pageId).rows())
                assertEquals("step $step", images.values.filter { it.pageId == pageId }.imageRows(), pageDataManager.getImages(pageId).imageRows())
            }
        }
        saveAndCompare()
    }

    @Test(timeout = 30000)
    fun failedSave_keepsItsChangesUnderThoseMadeMeanwhile_andStoresTheNewestLater() = runBlocking {
        val pageId = seedLoadedPage(strokes = 1)
        val stroke = testStroke(pageId)
        pageDataManager.add(stroke)
        // Moved while the save is writing it, which then fails.
        val newer = stroke.movedDown(100f)
        data.beforeStrokeWrite = {
            pageDataManager.move(stroke, newer)
            throw IOException("not now")
        }
        assertTrue(pageSaver.saveAll() is AppResult.Error)

        data.beforeStrokeWrite = {}
        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())

        assertEquals(newer.row(), data.storedStrokes(pageId).single { it.id == stroke.id }.row())
    }

    /** Were only its old page saved, the ink would be on neither if the app ended before the next save. */
    @Test(timeout = 30000)
    fun inkMovedToAPageThatCannotBeSaved_isStillStoredOnItsOldOne_andOtherPagesAreSaved() = runBlocking {
        val [from, over, to] = List(3) { seedLoadedPage(strokes = 1) }
        val other = seedLoadedPage(strokes = 1)
        val content = pageDataManager.getStrokes(from).single()
        fun moveTo(pageId: String, stroke: Stroke) = pageDataManager.move(stroke, stroke.copy(pageId = pageId)).added.strokes.single()
        val moved = moveTo(to, moveTo(over, content))
        pageDataManager.add(testStroke(other))
        data.beforeStrokeWrite = { strokes -> if (strokes.any { it.pageId == to }) throw IOException("not now") }

        assertTrue(pageSaver.saveAll() is AppResult.Error)
        assertEquals(listOf(content.id), data.storedStrokes(from).map { it.id })
        assertEquals(2, data.storedStrokes(other).size)

        data.beforeStrokeWrite = {}
        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
        assertEquals(emptyList<Stroke>(), data.storedStrokes(from))
        assertEquals(1, data.storedStrokes(over).size)
        assertEquals(1, data.storedStrokes(to).count { it.id == moved.id })
    }

    @Test(timeout = 30000)
    fun warningStaysUp_whileEditsCannotBeSaved() = runBlocking {
        val warnings = mutableListOf<AppEvent>()
        val collector = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            data.appEventBus.events.collect {
                if (it is AppEvent.EditsNotSaved || it == AppEvent.DismissMessage(AppEvent.EDITS_NOT_SAVED_ID))
                    synchronized(warnings) { warnings += it }
            }
        }
        fun lastWarning() = synchronized(warnings) { warnings.lastOrNull() }
        try {
            pageDataManager.add(testStroke(seedLoadedPage(strokes = 1)))
            data.beforeStrokeWrite = { throw IOException("not now") }

            assertTrue(pageSaver.saveAll() is AppResult.Error)
            assertTrue(waitForCondition(5000) { lastWarning() is AppEvent.EditsNotSaved })

            data.beforeStrokeWrite = {}
            assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
            assertTrue(waitForCondition(5000) { lastWarning() is AppEvent.DismissMessage })
        } finally {
            collector.cancel()
        }
    }

    @Test(timeout = 30000)
    fun changesToADeletedPage_areDropped_andOtherPagesAreStillSaved() = runBlocking {
        val [deletedPage, keptPage] = TestNotebookSeeder.seedNotebook(
            data.db, pageCount = 2, strokesPerPage = 5
        ).pageIds
        pageDataManager.requestPageLoadJoin(deletedPage)
        pageDataManager.requestPageLoadJoin(keptPage)
        val kept = testStroke(keptPage)
        pageDataManager.add(testStroke(deletedPage), kept)

        data.db.pageDao().delete(deletedPage)
        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())

        assertTrue(kept.row() in data.storedStrokes(keptPage).rows())
        // Not kept around for a retry that could never succeed.
        assertTrue(pageDataManager.takeUnsaved().isEmpty())
    }

    @Test(timeout = 30000)
    fun editsAdvanceTheirPageAndNotebookTimestamps_scrollAloneDoesNot() = runBlocking {
        val notebook = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5)
        val otherNotebook = TestNotebookSeeder.seedNotebook(data.db, pageCount = 1, strokesPerPage = 5)
        val pageId = notebook.pageIds.single()
        pageDataManager.requestPageLoadJoin(pageId)
        val longAgo = Date(1_000L)
        for (id in notebook.pageIds + otherNotebook.pageIds) {
            data.db.pageDao().update(data.db.pageDao().getById(id)!!.copy(updatedAt = longAgo))
            data.db.notebookDao().touchUpdatedAtForPage(id, longAgo)
        }
        suspend fun pageUpdatedAt(id: String) = data.db.pageDao().getById(id)!!.updatedAt
        suspend fun notebookUpdatedAt(id: String) = data.db.notebookDao().getById(id)!!.updatedAt

        pageDataManager.recordPosition(pageId, IntOffset(120, 750))
        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
        assertEquals(750, data.db.pageDao().getById(pageId)!!.positionY)
        assertEquals(120, data.db.pageDao().getById(pageId)!!.positionX)
        assertEquals(longAgo, pageUpdatedAt(pageId))
        assertEquals(longAgo, notebookUpdatedAt(notebook.notebookId))

        val beforeEdit = System.currentTimeMillis()
        pageDataManager.add(testStroke(pageId))
        val afterEdit = System.currentTimeMillis()
        delay(50.milliseconds)
        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
        // The page is stamped with the time of its edit, the notebook with the time of the save.
        assertTrue(pageUpdatedAt(pageId).time in beforeEdit..afterEdit)
        assertTrue(notebookUpdatedAt(notebook.notebookId).time > afterEdit)
        assertEquals(750, data.db.pageDao().getById(pageId)!!.positionY)
        assertEquals(120, data.db.pageDao().getById(pageId)!!.positionX)
        assertEquals(longAgo, pageUpdatedAt(otherNotebook.pageIds.single()))
        assertEquals(longAgo, notebookUpdatedAt(otherNotebook.notebookId))
    }

    /** Sync finds edited pages by their timestamp having moved past the one it last uploaded. */
    @Test(timeout = 30000)
    fun savedEdit_movesItsPageTimestampPastAnyStampedMeanwhile() = runBlocking {
        val pageId = seedLoadedPage(strokes = 5)
        pageDataManager.add(testStroke(pageId))
        // Stamped after the edit by something else, e.g. a background change, then uploaded.
        val uploaded = Date(System.currentTimeMillis() + 60_000)
        data.db.pageDao().update(data.db.pageDao().getById(pageId)!!.copy(updatedAt = uploaded))

        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
        assertTrue(data.db.pageDao().getById(pageId)!!.updatedAt.after(uploaded))
    }
}
