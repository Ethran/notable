package com.ethran.notable.data

import androidx.compose.ui.unit.IntOffset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Page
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
        val pageId = seedLoadedPage(strokes = 40)
        val random = Random(7)
        // What the page should hold, kept apart from the code under test.
        val strokes = pageDataManager.getStrokes(pageId).associateByTo(HashMap()) { it.id }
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
            return pageDataManager.applyEdit(pageId, edit)
        }

        fun <T> Collection<T>.pick(max: Int): List<T> = shuffled(random).take(random.nextInt(1, max + 1))

        suspend fun saveAndCompare() {
            assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
            assertEquals(strokes.values.toList().rows(), data.storedStrokes(pageId).rows())
            assertEquals(images.values.toList().imageRows(), data.storedImages(pageId).imageRows())
        }

        repeat(300) { step ->
            val some = PageContent((erased + strokes).values.pick(5), images.values.pick(2))
            when (random.nextInt(8)) {
                0, 1 -> testStroke(pageId, x = random.nextFloat() * 800, y = step * 5f)
                    .let { made += make(PageEdit(added = PageContent(listOf(it)))) }

                2 -> made += make(PageEdit(added = PageContent(images = listOf(testImage(pageId, y = step * 3)))))

                3 -> made += make(PageEdit(removed = some))

                4 -> PageContent(
                    some.strokes.map { it.movedDown(random.nextFloat() * 50) },
                    some.images.map { it.copy(y = it.y + 40) },
                ).let { moved -> made += make(PageEdit(some, moved)) }

                // Undo of the last edit not undone yet.
                5 -> made.removeLastOrNull()?.let { make(it.inverse) }

                6 -> saveAndCompare()

                7 -> {
                    assertTrue(pageDataManager.removePage(pageId))
                    pageDataManager.requestPageLoadJoin(pageId)
                }
            }
            val cached = pageDataManager.getContent(pageId)
            assertEquals("step $step", strokes.values.toList().rows(), cached.strokes.rows())
            assertEquals("step $step", images.values.toList().imageRows(), cached.images.imageRows())
        }
        saveAndCompare()
    }

    @Test(timeout = 30000)
    fun failedSave_keepsItsChangesUnderThoseMadeMeanwhile_andStoresTheNewestLater() = runBlocking {
        val pageId = seedLoadedPage(strokes = 5)
        // A stroke whose row can't be written yet: it refers to a page not in the database.
        val pageCreatedLater = "page-created-later"
        val stroke = testStroke(pageCreatedLater)
        pageDataManager.add(pageId, stroke)
        // Moved while the save is writing it.
        val newer = stroke.movedDown(100f)
        data.beforeStrokeWrite = {
            data.beforeStrokeWrite = {}
            pageDataManager.move(pageId, stroke, newer)
        }
        assertTrue(pageSaver.saveAll() is AppResult.Error)

        data.db.pageDao().create(Page(id = pageCreatedLater))
        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())

        assertEquals(listOf(newer.row()), data.storedStrokes(pageCreatedLater).map { it.row() })
    }

    /** Edits that can't be saved keep a warning up, so they never go unnoticed, until they are saved. */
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
            val pageId = seedLoadedPage(strokes = 1)
            // A stroke whose row can't be written yet: it refers to a page not in the database.
            val pageCreatedLater = "page-created-later"
            pageDataManager.add(pageId, testStroke(pageCreatedLater))

            assertTrue(pageSaver.saveAll() is AppResult.Error)
            assertTrue(waitForCondition(5000) { lastWarning() is AppEvent.EditsNotSaved })

            data.db.pageDao().create(Page(id = pageCreatedLater))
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
        pageDataManager.add(deletedPage, testStroke(deletedPage))
        val kept = testStroke(keptPage)
        pageDataManager.add(keptPage, kept)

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
        pageDataManager.add(pageId, testStroke(pageId))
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
        pageDataManager.add(pageId, testStroke(pageId))
        // Stamped after the edit by something else, e.g. a background change, then uploaded.
        val uploaded = Date(System.currentTimeMillis() + 60_000)
        data.db.pageDao().update(data.db.pageDao().getById(pageId)!!.copy(updatedAt = uploaded))

        assertEquals(AppResult.Success(Unit), pageSaver.saveAll())
        assertTrue(data.db.pageDao().getById(pageId)!!.updatedAt.after(uploaded))
    }
}
