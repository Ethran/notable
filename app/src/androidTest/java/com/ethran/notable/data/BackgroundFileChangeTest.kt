package com.ethran.notable.data

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.system.Os
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean

// An image is decoded at its own size, whatever width it is asked for.
private const val IMAGE_WIDTH = 1000

/** A page's background follows its file: once the file is there, and after the file changes. */
@RunWith(AndroidJUnit4::class)
class BackgroundFileChangeTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private lateinit var data: PageDataTestHarness
    private val pageDataManager get() = data.pageDataManager
    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dir = File(app.cacheDir, "background-file-change-test")
    private val screen = SCREEN_WIDTH to SCREEN_HEIGHT
    private val pageIds = mutableListOf<String>()

    @Before
    fun setUp() {
        // Off an Onyx device the screen size is unknown, and PDF pages are rendered to its width.
        SCREEN_WIDTH = 1200
        SCREEN_HEIGHT = 1600
        dir.deleteRecursively()
        dir.mkdirs()
        data = PageDataTestHarness(app)
    }

    @After
    fun tearDown() {
        viewScope.cancel()
        pageIds.forEach { data.backgroundFileWatcher.unwatch(it) }
        data.close()
        dir.deleteRecursively()
        SCREEN_WIDTH = screen.first
        SCREEN_HEIGHT = screen.second
    }

    @Test(timeout = 30000)
    fun backgroundWhoseFileIsMissing_isShownOnceTheFileIsThere() =
        unwatchedImageBackground_isShownOnceFixed { }

    @Test(timeout = 30000)
    fun backgroundFileThatFailsToRender_ofAnUnwatchedPage_isShownOnceFixed() =
        unwatchedImageBackground_isShownOnceFixed { it.writeText("not an image") }

    /** An unwatched page whose image file is [broken] draws it once the file is a good image. */
    private fun unwatchedImageBackground_isShownOnceFixed(broken: (File) -> Unit) = runBlocking {
        val image = File(dir, "background.png")
        broken(image)
        val pageId = createPage(notebookId = null, image, BackgroundType.Image)

        val view = PageView(
            context = app,
            coroutineScope = viewScope,
            pageDataManager = pageDataManager,
            pageLeases = PageLeases(pageDataManager),
            appRepository = data.appRepository,
            initialPageId = pageId,
            viewWidth = 400,
            viewHeight = 600,
            snackManager = SnackState(),
            onPageShown = {},
        )
        assertTrue(waitForCondition(5000) { pageDataManager.validatePageDataLoaded(pageId) })
        assertNull(view.getOrLoadBackground(pageId, image.path, -1, null, 1f))
        assertNull(view.getOrLoadBackground(pageId, image.path, -1, null, 1f))

        image.outputStream().use { solid(Color.BLUE).compress(Bitmap.CompressFormat.PNG, 100, it) }
        val shown = view.getOrLoadBackground(pageId, image.path, -1, null, 1f)
        view.disposeOldPage()
        assertNotNull("background drawn once its file is there", shown)
        assertEquals(Color.BLUE, shown!!.center())
    }

    @Test(timeout = 30000)
    fun changedBackgroundFile_isShownOnEveryPageUsingIt() = runBlocking {
        val pdf = File(dir, "background.pdf")
        writePdf(pdf, Color.RED)
        // Only pages of a notebook following a PDF are watched; the other page uses the same PDF
        // page without being watched, and is the one on screen.
        val watched = createPage(followingNotebook(pdf), pdf, BackgroundType.Pdf(0))
        val alsoUsing = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        for (pageId in listOf(watched, alsoUsing)) {
            pageDataManager.requestPageLoadJoin(pageId)
            assertEquals(Color.RED, pageDataManager.getBackground(pageId).bitmap?.center())
        }
        pageDataManager.hold(alsoUsing)
        val repainted = AtomicBoolean(false)
        val repaints = viewScope.launch(start = CoroutineStart.UNDISPATCHED) {
            CanvasEventBus.forceUpdate.collect { repainted.set(true) }
        }

        // Rewritten until the watcher, armed in the background, reports the change.
        assertTrue("change noticed", waitForCondition(10000) {
            writePdf(pdf, Color.BLUE)
            waitForCondition(500) { pageDataManager.getBackground(watched).bitmap == null }
        })
        assertTrue("page on screen repainted", waitForCondition(2000) { repainted.get() })
        repaints.cancel()
        pageDataManager.release(alsoUsing)

        for (pageId in listOf(watched, alsoUsing)) {
            pageDataManager.requestPageLoadJoin(pageId)
            assertEquals(
                "background of $pageId",
                Color.BLUE,
                pageDataManager.getBackground(pageId).bitmap?.center(),
            )
        }
    }

    @Test(timeout = 30000)
    fun backgroundFileThatFailsToRender_isShownOnceFixed() = runBlocking {
        val pdf = File(dir, "background.pdf")
        pdf.writeText("not a pdf")
        val pageId = createPage(followingNotebook(pdf), pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        assertNull(pageDataManager.getBackground(pageId).bitmap)

        // Rewritten until the watcher, armed in the background, reports the change.
        assertTrue("fixed file shown", waitForCondition(10000) {
            writePdf(pdf, Color.BLUE)
            waitForCondition(500) { shows(pageId, Color.BLUE) }
        })
    }

    @Test(timeout = 30000)
    fun backgroundFileReplacedByMovingTheOldOneAway_isStillFollowed() = runBlocking {
        val pdf = File(dir, "background.pdf")
        writePdf(pdf, Color.RED)
        val pageId = createPage(followingNotebook(pdf), pdf, BackgroundType.Pdf(0))
        assertTrue(shows(pageId, Color.RED))

        // As an editor that saves by moving the old file aside and writing a new one.
        assertTrue("replacement shown", waitForCondition(10000) {
            pdf.renameTo(File(dir, "background.pdf.old"))
            writePdf(pdf, Color.BLUE)
            waitForCondition(1000) { shows(pageId, Color.BLUE) }
        })
        // The new file is watched, not the old one moved away.
        assertTrue("later change shown", waitForCondition(10000) {
            writePdf(pdf, Color.GREEN)
            waitForCondition(500) { shows(pageId, Color.GREEN) }
        })
    }

    @Test(timeout = 30000)
    fun backgroundFileReplacedByRenamingANewOneOverIt_isStillFollowed() =
        backgroundFileReplacedByRenaming_isStillFollowed(keepOldOpen = false)

    // While the old file is open it isn't deleted, so its watch gets only ATTRIB for the rename:
    // what shared storage (FUSE) reports on some devices, also once the file is closed.
    @Test(timeout = 30000)
    fun backgroundFileReplacedByRenamingWhileTheOldOneIsOpen_isStillFollowed() =
        backgroundFileReplacedByRenaming_isStillFollowed(keepOldOpen = true)

    /**
     * A page following a file shows it after a new file is renamed over it, twice, as sync tools
     * and atomic writers replace files; with the replaced files kept open if [keepOldOpen].
     */
    private fun backgroundFileReplacedByRenaming_isStillFollowed(keepOldOpen: Boolean) = runBlocking {
        val pdf = File(dir, "background.pdf")
        writePdf(pdf, Color.RED)
        val pageId = createPage(followingNotebook(pdf), pdf, BackgroundType.Pdf(0))
        assertTrue(shows(pageId, Color.RED))

        val opened = mutableListOf<FileInputStream>()
        fun replace(color: Int) {
            if (keepOldOpen) opened += FileInputStream(pdf)
            val next = File(dir, "background.pdf.part")
            writePdf(next, color)
            assertTrue(next.renameTo(pdf))
        }
        try {
            assertTrue("replacement shown", waitForCondition(10000) {
                replace(Color.BLUE)
                waitForCondition(1000) { shows(pageId, Color.BLUE) }
            })
            assertTrue("later replacement shown", waitForCondition(10000) {
                replace(Color.GREEN)
                waitForCondition(1000) { shows(pageId, Color.GREEN) }
            })
        } finally {
            opened.forEach { it.close() }
        }
    }

    @Test(timeout = 30000)
    fun changedFile_isDroppedFromThePagesShowingIt_andOnlyFromThem() = runBlocking {
        val changed = File(dir, "changed.pdf").also { writePdf(it, Color.RED) }
        val other = File(dir, "other.pdf").also { writePdf(it, Color.RED) }
        val showingChanged = createPage(notebookId = null, changed, BackgroundType.Pdf(0))
        val showingOther = createPage(notebookId = null, other, BackgroundType.Pdf(0))
        for (pageId in listOf(showingChanged, showingOther)) {
            pageDataManager.requestPageLoadJoin(pageId)
            pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport())
        }
        pageDataManager.hold(showingOther)
        changed.changeTime()

        val repaint = pageDataManager.dropBackgroundsOf(setOf(changed.path))

        assertFalse("no repaint when no held page shows the file", repaint)
        assertNull("background dropped", pageDataManager.getBackground(showingChanged).bitmap)
        assertNull("screen bitmap dropped", pageDataManager.takeBitmapToSave(showingChanged))
        assertNotNull("other background kept", pageDataManager.getBackground(showingOther).bitmap)
        assertNotNull("other screen bitmap kept", pageDataManager.takeBitmapToSave(showingOther))
        pageDataManager.release(showingOther)
    }

    @Test(timeout = 30000)
    fun borrowedScreenBitmap_goesBack_unlessABackgroundFileChangedMeanwhile() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED) }
        val pageId = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport())

        // Taken by a view that then does not show it (a page change cancelled), and put back.
        val toShow = checkNotNull(pageDataManager.takeBitmapToShow(pageId, PageViewport())) {
            "on the shelf"
        }
        pageDataManager.putBack(pageId, toShow)
        // Taken to write the preview while the file changes.
        val toSave = checkNotNull(pageDataManager.takeBitmapToSave(pageId)) { "put back" }
        assertEquals("the same bitmap went back", toShow.bitmap, toSave.bitmap)
        pdf.changeTime()
        pageDataManager.dropBackgroundsOf(setOf(pdf.path))
        pageDataManager.putBack(pageId, toSave)

        assertNull("may show the old file: not put back", pageDataManager.takeBitmapToSave(pageId))
    }

    @Test(timeout = 30000)
    fun followedFileReplacedOnceDuringTheFirstLoad_isShown() = runBlocking {
        // An image in a notebook following a PDF: watched like the PDF's pages. The file is a pipe
        // at first, so that it is replaced while the first load reads it.
        val image = File(dir, "background.png")
        Os.mkfifo(image.path, "600".toInt(8))
        val book = File(dir, "book.pdf").also { writePdf(it, Color.RED) }
        val pageId = createPage(followingNotebook(book), image, BackgroundType.Image)
        val loading = async(Dispatchers.IO) { pageDataManager.requestPageLoadJoin(pageId) }
        // Opening the pipe for writing waits until the render has opened it for reading.
        val old = FileOutputStream(image)
        val next = File(dir, "background.png.part")
        next.outputStream().use { solid(Color.BLUE).compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(next.renameTo(image))
        old.use { solid(Color.RED).compress(Bitmap.CompressFormat.PNG, 100, it) }
        loading.await()

        // Only the watcher reports the replacement: nothing else is written or sent.
        assertTrue("replacement shown", waitForCondition(10000) { shows(pageId, Color.BLUE) })
    }

    @Test(timeout = 30000)
    fun followedFileMissingAtTheLoad_isWatchedOnceRendered() = runBlocking {
        val image = File(dir, "background.png")
        val book = File(dir, "book.pdf").also { writePdf(it, Color.RED) }
        val pageId = createPage(followingNotebook(book), image, BackgroundType.Image)
        pageDataManager.requestPageLoadJoin(pageId)

        // The file appears, and the page is drawn: rendered by the drawing path, not by a load.
        writeImage(image, Color.RED)
        pageDataManager.renderBackground(pageId, image.path, -1, IMAGE_WIDTH)
        writeImage(image, Color.BLUE)
        image.changeTime()

        assertTrue("render dropped", waitForCondition(10000) { !hasBackground(pageId) })
    }

    @Test(timeout = 30000)
    fun anotherFileRenderedForACachedPage_isWatched() = runBlocking {
        val first = File(dir, "first.png").also { writeImage(it, Color.RED) }
        val second = File(dir, "second.png").also { writeImage(it, Color.RED) }
        val book = File(dir, "book.pdf").also { writePdf(it, Color.RED) }
        val pageId = createPage(followingNotebook(book), first, BackgroundType.Image)
        pageDataManager.requestPageLoadJoin(pageId)

        // The page now shows another file; it stays cached, so it isn't loaded again.
        pageDataManager.renderBackground(pageId, second.path, -1, IMAGE_WIDTH)
        writeImage(second, Color.BLUE)

        assertTrue("render dropped", waitForCondition(10000) { !hasBackground(pageId) })
    }

    @Test(timeout = 30000)
    fun backgroundRenderedWhileItsFileChanges_showsTheFileAsItIsNow() = runBlocking {
        // The file is a pipe at first, so that it changes while the render reads it.
        val image = File(dir, "background.png")
        Os.mkfifo(image.path, "600".toInt(8))
        val rendering = async(Dispatchers.IO) { pageDataManager.renderBackground("page", image.path, -1, IMAGE_WIDTH) }
        // Opening the pipe for writing waits until the render has opened it for reading.
        val old = FileOutputStream(image)
        val next = File(dir, "background.png.part")
        next.outputStream().use { solid(Color.BLUE).compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(next.renameTo(image))
        pageDataManager.dropBackgroundsOf(setOf(image.path))
        old.use { solid(Color.RED).compress(Bitmap.CompressFormat.PNG, 100, it) }

        assertEquals("returned", Color.BLUE, rendering.await()?.center())
        assertEquals("cached", Color.BLUE, pageDataManager.getBackground("page").bitmap?.center())
    }

    @Test(timeout = 30000)
    fun fileChangedAgainBeforeThePageRendersIt_isDroppedAndRepaintedAgain() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED) }
        val pageId = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        pageDataManager.hold(pageId)
        pdf.changeTime()
        assertTrue(pageDataManager.dropBackgroundsOf(setOf(pdf.path)))

        // Drawn again before a render of the new file is cached.
        pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport())

        pdf.changeTime()
        assertTrue("repaint", pageDataManager.dropBackgroundsOf(setOf(pdf.path)))
        assertNull("screen bitmap dropped", pageDataManager.takeBitmapToSave(pageId))
        pageDataManager.release(pageId)
    }

    @Test(timeout = 30000)
    fun renderOfTheFileAsItIsNow_isKeptWhenTheChangeIsReported() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED, pages = 2) }
        val left = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(left)
        // The file changes, and another of its pages is opened before the change is reported, as
        // after a push that turns to another page.
        writePdf(pdf, Color.BLUE, pages = 2)
        pdf.changeTime()
        val opened = createPage(notebookId = null, pdf, BackgroundType.Pdf(1))
        pageDataManager.requestPageLoadJoin(opened)

        pageDataManager.dropBackgroundsOf(setOf(pdf.path))

        assertFalse("render of the old file dropped", hasBackground(left))
        assertEquals("render of the new file kept", Color.BLUE, pageDataManager.getBackground(opened).bitmap?.center())
    }

    /** Creates a notebook following [pdf]: the backgrounds of its pages are watched. */
    private suspend fun followingNotebook(pdf: File): String {
        val notebook = Notebook(
            defaultBackground = pdf.path,
            defaultBackgroundType = BackgroundType.AutoPdf.key,
        )
        data.db.notebookDao().create(notebook)
        return notebook.id
    }

    /** Whether [pageId], loaded, shows a background of [color]. */
    private fun shows(pageId: String, color: Int): Boolean = runBlocking {
        pageDataManager.requestPageLoadJoin(pageId)
        pageDataManager.getBackground(pageId).bitmap?.center() == color
    }

    private suspend fun createPage(notebookId: String?, file: File, type: BackgroundType): String {
        val page = Page(notebookId = notebookId, background = file.path, backgroundType = type.key)
        data.db.pageDao().create(page)
        pageIds += page.id
        return page.id
    }

    private fun hasBackground(pageId: String) = pageDataManager.getBackground(pageId).bitmap != null

    /** Writes a [color] image to [file] in place. */
    private fun writeImage(file: File, color: Int) {
        file.outputStream().use { solid(color).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun solid(color: Int): Bitmap = createBitmap(100, 100).apply { eraseColor(color) }

    /**
     * Moves [this] file's modification time on, as a write would. A change is told by the time and
     * length, and the test's quick rewrites may keep both.
     */
    private fun File.changeTime() = assertTrue(setLastModified(lastModified() + 2000))

    private fun writePdf(file: File, color: Int, pages: Int = 1) {
        val document = PdfDocument()
        try {
            for (number in 1..pages) {
                val page = document.startPage(PdfDocument.PageInfo.Builder(200, 280, number).create())
                page.canvas.drawColor(color)
                document.finishPage(page)
            }
            file.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
    }

    // Exact for a solid image; a rendered PDF page may be a shade off, so it is rounded to the
    // primary colour it is closest to.
    private fun Bitmap.center(): Int {
        val pixel = getPixel(width / 2, height / 2)
        fun channel(value: Int) = if (value > 127) 255 else 0
        return Color.rgb(channel(Color.red(pixel)), channel(Color.green(pixel)), channel(Color.blue(pixel)))
    }
}
