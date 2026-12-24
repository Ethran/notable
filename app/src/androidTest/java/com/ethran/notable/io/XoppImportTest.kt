package com.ethran.notable.io

import android.content.Context
import android.net.Uri
import android.util.Log
import android.util.Xml
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.data.datastore.A4_WIDTH
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.ImageRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokeDao
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.StrokeRepository
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.data.events.DefaultAppEventBus
import com.ethran.notable.data.tiles.TileOptimizer
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.testing.ScreenSizeRule
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

@RunWith(AndroidJUnit4::class)
class XoppImportTest {

    // XoppFile scales the A4 page to the screen's short side. Held sideways, so that isn't SCREEN_WIDTH.
    @get:Rule
    val screen = ScreenSizeRule(TEST_SCREEN_SHORT_SIDE * 4 / 3, TEST_SCREEN_SHORT_SIDE)

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private lateinit var db: AppDatabase
    private lateinit var importEngine: ImportEngine
    private val thumbnailQueue = mockk<ThumbnailQueue>(relaxed = true)

    /** Called on the importing thread before each batch of strokes is written. */
    private var beforeStrokeBatch: () -> Unit = {}

    private lateinit var tileOptimizer: TileOptimizer

    @Before
    fun setUp() {
        db = TestDatabaseFactory.createInMemory(context)
        val pageRepo = PageRepository(db.pageDao())
        val bookRepo = BookRepository(db.notebookDao(), db.pageDao())
        val appEventBus = DefaultAppEventBus()
        val strokeDao = db.strokeDao()
        val samplingStrokeDao = object : StrokeDao by strokeDao {
            override suspend fun create(strokes: List<Stroke>) {
                beforeStrokeBatch()
                strokeDao.create(strokes)
            }
        }
        tileOptimizer = TileOptimizer(db, TilePreviews(context, db))
        importEngine = ImportEngine(
            context, pageRepo, bookRepo, StrokeRepository(samplingStrokeDao),
            ImageRepository(db.ImageDao()), appEventBus, thumbnailQueue, tileOptimizer
        ).apply { xoppFile = XoppFile(context, pageRepo, bookRepo, appEventBus) }
    }

    @After
    fun tearDown() {
        tileOptimizer.cancelBackground()
        db.close()
    }

    /**
     * A real notebook, with a page as long as a long lecture's, is imported whole: its pages in
     * order, each with its images and the x, y of every stroke's points. The import streams it
     * rather than holding it in memory.
     *
     * The heap is measured as each batch of strokes is written, on the importing thread, so the
     * import is paused while the collection runs. Measured from another thread, it would also count
     * what the import allocates during the collection, which takes long on some devices.
     */
    @Test(timeout = 600_000)
    fun notebook_isImportedWhole_withoutBeingHeldInMemory() = runBlocking {
        val pages = fixture().use { readPages(it) }
        val file = copyFixture("Fixture.xopp")

        val heapBefore = liveHeap()
        var peakHeap = heapBefore
        val start = System.currentTimeMillis()
        beforeStrokeBatch = { peakHeap = maxOf(peakHeap, liveHeap()) }
        val pageIds = import(file).successData()
        beforeStrokeBatch = {}
        peakHeap = maxOf(peakHeap, liveHeap())
        val importGrowth = peakHeap - heapBefore

        val stored = pageIds.map { db.pageDao().getPageWithDataById(it)!! }
        val notebookSize = liveHeap() - heapBefore
        Log.i(TAG, "Imported in ${System.currentTimeMillis() - start} ms; live heap grew " +
            "${importGrowth / MIB} MiB at most, holding the notebook takes ${notebookSize / MIB} MiB")

        val book = db.notebookDao().getAll().single()
        assertEquals("Fixture", book.title)
        assertEquals(pageIds, book.pageIds)
        assertEquals(pages.size, stored.size)
        stored.zip(pages).forEach { (page, expected) ->
            assertEquals(book.id, page.page.notebookId)
            assertEquals(expected.images, page.images.size)
            assertSameStrokes(
                // The importer skips a stroke without points.
                expected = expected.strokes.filter { it.isNotEmpty() },
                imported = page.strokes.map { it.coordinates() },
            )
        }
        assertTrue("The fixture should have strokes", pages.any { it.strokes.isNotEmpty() })
        assertTrue("The fixture should have an image", pages.any { it.images > 0 })
        assertTrue(
            "Import took ${importGrowth / MIB} MiB, as if it held much of the notebook " +
                "(${notebookSize / MIB} MiB)",
            importGrowth < notebookSize / 2
        )
    }

    @Test(timeout = 60_000)
    fun titleGivenInOptions_isUsed_andTheTypeStillComesFromTheFileName() = runBlocking {
        // A file: URI has no MIME type, so only the file name says this is a xopp file.
        import(firstPageOfFixture("FirstPage.xopp"), ImportOptions(bookTitle = "ManualTitle"))
            .successData()

        assertEquals("ManualTitle", db.notebookDao().getAll().single().title)
    }

    /**
     * The title is the file name without its extension, before the length cap could cut into it.
     * Its letters stay, in any script, and so does its punctuation.
     */
    @Test(timeout = 60_000)
    fun titleFromTheFileName_losesOnlyItsExtension() = runBlocking {
        val long = "a".repeat(98)
        for (name in listOf("Lecture (2).XOPP", "Zażółć gęślą jaźń.xopp", "$long.xopp")) {
            assertEquals(1, import(firstPageOfFixture(name)).successData().size)
        }

        assertEquals(
            listOf("Lecture (2)", "Zażółć gęślą jaźń", long),
            db.notebookDao().getAll().map { it.title }.sorted(),
        )
    }

    /** A document's address often ends in an id, as in Downloads. Its provider knows the name. */
    @Test(timeout = 60_000)
    fun titleOfADocument_isItsDisplayName_notItsId() = runBlocking {
        // The one folder that the app's own provider shares.
        File(context.cacheDir, "images").mkdirs()
        val file = firstPageOfFixture("images/1000001234")
        val uri = FileProvider.getUriForFile(context, "com.ethran.notable.provider", file, "Zażółć (2).XOPP")

        importEngine.import(uri).successData()

        assertEquals("Zażółć (2)", db.notebookDao().getAll().single().title)
    }

    /** As an interrupted download leaves a file. It may be the only copy, so what was read stays. */
    @Test(timeout = 60_000)
    fun fileCutOffInItsThirdPage_failsTheImport_andKeepsWhatWasRead() = runBlocking {
        val cut = File(context.cacheDir, "Cut.xopp")
        fixture().use { cut.writeBytes(it.readBytes().copyOf(200_000)) }

        assertTrue(import(cut).errorMessage().contains("page 3"))
        val pageIds = db.notebookDao().getAll().single().pageIds
        assertEquals(3, pageIds.size)
        for (pageId in pageIds) {
            assertTrue(db.pageDao().getPageWithDataById(pageId)!!.strokes.isNotEmpty())
        }
        // The library may have drawn the first page while it was still empty.
        verify { thumbnailQueue.enqueue(pageIds) }
    }

    /** To the parser, XML that ends early ends like any other. */
    @Test(timeout = 60_000)
    fun xmlThatEndsEarly_failsTheImport() = runBlocking {
        import(xoppOf("<xournal><page/></xournal>")).successData()
        for (cut in listOf("<xournal><page>", "<xournal><page/>")) {
            assertTrue(cut, import(xoppOf(cut)) is AppResult.Error)
        }
    }

    @Test(timeout = 60_000)
    fun fileWithoutPages_failsTheImport_andLeavesNoNotebook() = runBlocking {
        val notGzipped = File(context.cacheDir, "Text.xopp").apply { writeText("<xournal/>") }

        for (file in listOf(xoppOf("<xournal/>"), notGzipped)) {
            assertTrue(import(file) is AppResult.Error)
            assertTrue(db.notebookDao().getAll().isEmpty())
        }
    }

    /** Two-point lines, as a trim leaves beside a cut, survive an export with the gap between them. */
    @Test(timeout = 60_000)
    fun twoPointLines_surviveExportAndImport() = runBlocking {
        val page = Page()
        db.pageDao().create(page)
        db.strokeDao().create(listOf(line(page.id, 0f, 39f, y = 10f), line(page.id, 61f, 100f, y = 10f)))

        val file = File(context.cacheDir, "TwoPointLines.xopp")
        file.outputStream().use { importEngine.xoppFile.writeToXoppStream(ExportTarget.Page(page.id), it) }
        val pageId = import(file).successData().single()

        assertSameStrokes(
            expected = listOf(floatArrayOf(0f, 10f, 39f, 10f), floatArrayOf(61f, 10f, 100f, 10f)),
            imported = db.pageDao().getPageWithDataById(pageId)!!.strokes.map { it.coordinates() },
        )
    }

    /** A ballpoint line from ([fromX], [y]) to ([toX], [y]), with only its two ends. */
    private fun line(pageId: String, fromX: Float, toX: Float, y: Float) = Stroke(
        size = 2f, pen = Pen.BALLPEN, maxPressure = 1,
        top = y - 2f, bottom = y + 2f, left = fromX - 2f, right = toX + 2f,
        points = listOf(StrokePoint(fromX, y, pressure = 0.5f), StrokePoint(toX, y, pressure = 0.5f)).toStrokePoints(),
        pageId = pageId,
    )

    /** The stroke's points as x, y pairs. */
    private fun Stroke.coordinates() =
        FloatArray(points.size * 2) { i -> points[i / 2].let { if (i % 2 == 0) it.x else it.y } }

    /** The same strokes, in any order, every point within the 0.01 px the database keeps. */
    private fun assertSameStrokes(expected: List<FloatArray>, imported: List<FloatArray>) {
        assertEquals(expected.size, imported.size)
        // Pairs the strokes up by their points as the database rounds them.
        val byRoundedPoints = Comparator<FloatArray> { a, b ->
            a.indices.asSequence().take(b.size)
                .map { (a[it] * 100).roundToInt().compareTo((b[it] * 100).roundToInt()) }
                .firstOrNull { it != 0 } ?: a.size.compareTo(b.size)
        }
        expected.sortedWith(byRoundedPoints).zip(imported.sortedWith(byRoundedPoints)).forEach { (e, i) ->
            assertEquals(e.size, i.size)
            e.indices.forEach {
                assertTrue("Expected ${e[it]}, imported ${i[it]}", abs(e[it] - i[it]) <= 0.01f)
            }
        }
    }

    /** Memory taken by reachable objects: the used heap right after a collection. */
    private fun liveHeap(): Long {
        val runtime = Runtime.getRuntime()
        runtime.gc()
        return runtime.totalMemory() - runtime.freeMemory()
    }

    private suspend fun import(file: File, options: ImportOptions = ImportOptions()) =
        importEngine.import(Uri.fromFile(file), options)

    private fun <T> AppResult<T, *>.successData(): T {
        assertTrue("Import failed: $this", this is AppResult.Success)
        return (this as AppResult.Success).data
    }

    private fun AppResult<*, DomainError>.errorMessage(): String {
        assertTrue("Import succeeded: $this", this is AppResult.Error)
        return (this as AppResult.Error).error.userMessage
    }

    private fun xoppOf(xml: String): File {
        val file = File(context.cacheDir, "Small.xopp")
        GZIPOutputStream(file.outputStream()).use { it.write(xml.toByteArray()) }
        return file
    }

    private fun fixture(): InputStream =
        InstrumentationRegistry.getInstrumentation().context.assets.open(FIXTURE)

    /** Copies the fixture as it is to the cache, to import it from a file. */
    private fun copyFixture(name: String): File {
        val file = File(context.cacheDir, name)
        fixture().use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }

    /** The fixture up to the end of its first page, which has strokes and an image. */
    private fun firstPageOfFixture(name: String): File {
        val file = File(context.cacheDir, name)
        GZIPOutputStream(file.outputStream()).bufferedWriter().use { out ->
            GZIPInputStream(fixture()).bufferedReader().useLines { lines ->
                for (line in lines) {
                    out.write(line)
                    out.write("\n")
                    if (line.trim() == "</page>") break
                }
            }
            out.write("</xournal>\n")
        }
        return file
    }

    /** What a `<page>` of a xopp file holds, read independently of the importer. */
    private class XoppPage(val strokes: MutableList<FloatArray> = mutableListOf(), var images: Int = 0)

    /**
     * The pages of the gzipped xopp file in [input], each stroke's x, y pairs scaled from the A4
     * page to the test screen's short side.
     */
    private fun readPages(input: InputStream): List<XoppPage> {
        val scale = TEST_SCREEN_SHORT_SIDE.toFloat() / A4_WIDTH
        val parser = Xml.newPullParser().apply { setInput(GZIPInputStream(input), "UTF-8") }
        val pages = mutableListOf<XoppPage>()
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.eventType != XmlPullParser.START_TAG) continue
            when (parser.name) {
                "page" -> pages += XoppPage()
                "image" -> pages.last().images++
                "stroke" -> pages.last().strokes += parser.nextText()
                    .split(' ', '\n', '\t', '\r').filter { it.isNotEmpty() }
                    .map { it.toFloat() * scale }.toFloatArray()
            }
        }
        return pages
    }

    private companion object {
        const val TAG = "XoppImportTest"
        const val FIXTURE = "test_notebook.xopp"
        const val MIB = 1024L * 1024
    }
}

private const val TEST_SCREEN_SHORT_SIDE = 1200
