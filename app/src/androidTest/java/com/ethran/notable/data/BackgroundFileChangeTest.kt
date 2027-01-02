package com.ethran.notable.data

import android.app.Application
import android.graphics.Canvas
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.os.Looper
import android.system.Os
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.PageBackground
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.PageViewport
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.io.canonicalPath
import com.ethran.notable.io.getReceivedFilesDir
import com.ethran.notable.io.loadBackgroundBitmap
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.waitForCondition
import com.ethran.notable.ui.SnackState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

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
            onPageShown = { _, _ -> },
        )
        // Until it is open, the page draws a file that appears by itself, without asking for a repaint.
        assertTrue("opened", waitForView { view.pageReady })
        val surface = createBitmap(400, 600)
        fun drawBackground(): Int {
            surface.eraseColor(Color.WHITE)
            PageBackground(app, pageDataManager).drawForEditor(Canvas(surface), view.openPage, view.viewport.value)
            return surface.center()
        }
        withContext(Dispatchers.Main) { assertEquals(Color.WHITE, drawBackground()) }

        val repainted = AtomicBoolean(false)
        val repaints = viewScope.launch(start = CoroutineStart.UNDISPATCHED) {
            CanvasEventBus.redrawPages.collect { repainted.set(true) }
        }
        image.outputStream().use { solid(Color.BLUE).compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue("background drawn once its file is there", waitForView {
            drawBackground() == Color.BLUE
        })
        // The draw only asked for the render; the repaint puts it on screen.
        assertTrue("repainted", waitForCondition(2000) { repainted.get() })
        repaints.cancel()
        view.disposeOldPage()
        surface.recycle()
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
            CanvasEventBus.redrawPages.collect { repainted.set(true) }
        }

        // Rewritten until the watcher, armed in the background, reports the change.
        assertTrue("change noticed", waitForCondition(10000) {
            writePdf(pdf, Color.BLUE)
            // The page not on screen gets the render made for the one on screen.
            waitForCondition(500) { pageDataManager.getBackground(watched).bitmap?.center() == Color.BLUE }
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

    /** Received files aren't watched: the check of another page finds the change, after the one on screen was drawn. */
    @Test(timeout = 30000)
    fun aReceivedFileChangedByAnotherApp_isDrawnAgainOnThePageOnScreen() = runBlocking {
        val image = File.createTempFile("received", ".png", getReceivedFilesDir().apply { mkdirs() })
        fun write(color: Int, size: Int) =
            image.outputStream().use { solid(color, size).compress(Bitmap.CompressFormat.PNG, 100, it) }
        write(Color.RED, size = 100)
        val [onScreen, next] = List(2) { createPage(notebookId = null, image, BackgroundType.Image) }
        try {
            for (pageId in listOf(onScreen, next)) pageDataManager.requestPageLoadJoin(pageId)
            pageDataManager.hold(onScreen)
            val atRepaint = CompletableDeferred<Int?>()
            val _ = viewScope.launch(start = CoroutineStart.UNDISPATCHED) {
                CanvasEventBus.redrawPages.collect {
                    if (onScreen in it) atRepaint.complete(pageDataManager.getBackground(onScreen).bitmap?.center())
                }
            }
            write(Color.BLUE, size = 200)
            withContext(Dispatchers.IO) { pageDataManager.revalidateReceivedBackground(next) }
            assertEquals("background at the repaint", Color.BLUE, withTimeout(5.seconds) { atRepaint.await() })
        } finally {
            pageDataManager.release(onScreen)
            image.delete()
        }
    }

    @Test(timeout = 30000)
    fun changedFile_isRenderedForThePageOnScreen_beforeTheRepaint() = runBlocking {
        val pdf = File(dir, "background.pdf")
        writePdf(pdf, Color.RED)
        val pageId = createPage(followingNotebook(pdf), pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        pageDataManager.hold(pageId)
        // What the repaint finds, with no load in between: without a render, the drawing would
        // make one on the main thread.
        val atRepaint = CompletableDeferred<Int?>()
        val repaints = viewScope.launch(start = CoroutineStart.UNDISPATCHED) {
            CanvasEventBus.redrawPages.collect {
                atRepaint.complete(pageDataManager.getBackground(pageId).bitmap?.center())
            }
        }

        // Rewritten until the watcher, armed in the background, reports the change.
        assertTrue("repainted", waitForCondition(10000) {
            writePdf(pdf, Color.BLUE)
            waitForCondition(500) { atRepaint.isCompleted }
        })
        repaints.cancel()
        pageDataManager.release(pageId)
        assertEquals("background at the repaint", Color.BLUE, atRepaint.await())
    }

    @Test(timeout = 30000)
    fun aReceivedReplacement_updatesTheOpenPageAndLoadsTheRequestedPageOffMain() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED, Color.RED) }
        val sheet = SheetSize(width = 300, height = 450)
        val first = createPage(null, File(dir, "./background.pdf"), BackgroundType.Pdf(0), sheet)
        val second = createPage(null, pdf, BackgroundType.Pdf(1), sheet)
        val originalSettings = GlobalAppSettings.current
        GlobalAppSettings.updateInMemory { it.copy(fitPortrait = FitMode.FIT_TO_WIDTH) }
        val view = PageView(app, viewScope, pageDataManager, PageLeases(pageDataManager), data.appRepository,
            first, 450, 600, SnackState())
        val renderedOnMain = AtomicBoolean(false)
        val filePath = pdf.canonicalPath
        CachedBackground.read = { path, pageNumber, renderWidth ->
            if (path == filePath && Looper.myLooper() == Looper.getMainLooper()) renderedOnMain.set(true)
            loadBackgroundBitmap(path, pageNumber, renderWidth)
        }
        try {
            suspend fun showsInView(pageId: String, color: Int): Boolean = waitForView {
                view.currentPageId == pageId && view.isPageDataLoaded && view.zoom > 1f &&
                    view.windowedBitmap.center() == color
            }
            val repaints = viewScope.launch(Dispatchers.Main, start = CoroutineStart.UNDISPATCHED) {
                CanvasEventBus.redrawPages.collect { view.drawAreaScreenCoordinates(Rect(0, 0, 450, 600)) }
            }
            try {
                assertTrue("first page loaded", waitForCondition(5000) { view.isPageDataLoaded })
                withContext(Dispatchers.Main) { view.drawAreaScreenCoordinates(Rect(0, 0, 450, 600)) }
                assertTrue("initial background", showsInView(first, Color.RED))

                writePdf(pdf, Color.BLUE, Color.BLUE)
                assertTrue(pageDataManager.refreshReceivedBackground(pdf.path, null) { commit -> commit(); true })
                assertTrue("replacement drawn without changing page", showsInView(first, Color.BLUE))

                writePdf(pdf, Color.GREEN, Color.YELLOW)
                assertTrue(pageDataManager.refreshReceivedBackground(pdf.path, second) { commit -> commit(); true })
                assertEquals(
                    "requested page rendered before it opens",
                    Color.YELLOW,
                    pageDataManager.getBackground(second).bitmap?.center(),
                )
                view.changePage(PageRequest.to(second))
                assertTrue("requested page shows the replacement", showsInView(second, Color.YELLOW))
                assertFalse("PDF decode on Main", renderedOnMain.get())
            } finally {
                repaints.cancel()
            }
        } finally {
            CachedBackground.read = ::loadBackgroundBitmap
            withContext(Dispatchers.Main) { view.disposeOldPage() }
            GlobalAppSettings.updateInMemory { originalSettings }
        }
    }

    @Test(timeout = 30000)
    fun aSupersededDecode_cannotReplaceTheVisibleBackground() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED) }
        val page = createPage(null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(page)
        pageDataManager.hold(page)
        writePdf(pdf, Color.BLUE)
        val decoding = CompletableDeferred<Unit>()
        val releaseDecode = CountDownLatch(1)
        val current = AtomicBoolean(true)
        CachedBackground.read = { path, pageNumber, renderWidth ->
            decoding.complete(Unit)
            check(releaseDecode.await(5, TimeUnit.SECONDS))
            loadBackgroundBitmap(path, pageNumber, renderWidth)
        }
        val refresh = async {
            pageDataManager.refreshReceivedBackground(pdf.path, null) { commit ->
                current.get().also { if (it) commit() }
            }
        }
        try {
            withTimeout(5.seconds) { decoding.await() }
            current.set(false)
            releaseDecode.countDown()
            assertFalse(refresh.await())
            assertEquals(Color.RED, pageDataManager.getBackground(page).bitmap?.center())
        } finally {
            releaseDecode.countDown()
            CachedBackground.read = ::loadBackgroundBitmap
            pageDataManager.release(page)
        }
    }

    @Test(timeout = 30000)
    fun aScreenDrawnBeforeReplacement_cannotPutItsOldPixelsBackOnTheShelf() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED) }
        val page = createPage(null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(page)
        pageDataManager.hold(page)
        val before = pageDataManager.cachedBackgroundFrame(page)
        writePdf(pdf, Color.BLUE)
        assertTrue(pageDataManager.refreshReceivedBackground(pdf.path, null) { commit -> commit(); true })

        pageDataManager.onExit(page, solid(Color.RED), PageViewport(), before)
        assertNull("stale pixels were shelved", pageDataManager.takeBitmapToShow(page, PageViewport()))
        pageDataManager.onExit(page, solid(Color.BLUE), PageViewport(), pageDataManager.cachedBackgroundFrame(page))
        assertEquals(Color.BLUE, pageDataManager.takeBitmapToShow(page, PageViewport())?.bitmap?.center())
        pageDataManager.release(page)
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
            pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport(), pageDataManager.cachedBackgroundFrame(pageId))
        }
        pageDataManager.hold(showingOther)

        val repaint = pageDataManager.dropBackgroundsOf(setOf(changed.path))

        assertFalse("no repaint when no held page shows the file", repaint)
        assertNull("background dropped", pageDataManager.getBackground(showingChanged).bitmap)
        assertNull("screen bitmap dropped", pageDataManager.takeBitmapToShow(showingChanged, PageViewport()))
        assertNotNull("other background kept", pageDataManager.getBackground(showingOther).bitmap)
        assertNotNull("other screen bitmap kept", pageDataManager.takeBitmapToShow(showingOther, PageViewport()))
        pageDataManager.release(showingOther)
    }

    @Test(timeout = 30000)
    fun borrowedScreenBitmap_goesBack_unlessABackgroundFileChangedMeanwhile() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED) }
        val pageId = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport(), pageDataManager.cachedBackgroundFrame(pageId))

        // Taken by a view that then does not show it (a page change cancelled), and put back.
        val toShow = checkNotNull(pageDataManager.takeBitmapToShow(pageId, PageViewport())) {
            "on the shelf"
        }
        pageDataManager.putBack(pageId, toShow)
        // Taken again while the file changes.
        val again = checkNotNull(pageDataManager.takeBitmapToShow(pageId, PageViewport())) { "put back" }
        assertEquals("the same bitmap went back", toShow.bitmap, again.bitmap)
        pageDataManager.dropBackgroundsOf(setOf(pdf.path))
        pageDataManager.putBack(pageId, again)

        assertNull("may show the old file: not put back", pageDataManager.takeBitmapToShow(pageId, PageViewport()))
    }

    @Test(timeout = 30000)
    fun aShelvedScreenRepaintsWhenASharperPdfBackgroundIsReady() = runBlocking {
        val pdf = File(dir, "sharper.pdf").also { writePdf(it, Color.BLUE) }
        val pageId = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        val ready = checkNotNull(pageDataManager.cachedBackgroundFrame(pageId))
        val shelf = createBitmap(400, 600).apply { eraseColor(Color.RED) }
        val style = OpenPage(pageId, data.db.pageDao().getById(pageId)).backgroundStyle
        pageDataManager.onExit(pageId, shelf, PageViewport(), ready.copy(renderWidth = ready.renderWidth / 2, style = style))
        val view = PageView(app, viewScope, pageDataManager, PageLeases(pageDataManager), data.appRepository,
            pageId, 400, 600, SnackState())
        try {
            assertTrue("loaded", waitForView { view.pageReady })
            withContext(Dispatchers.Main) {
                assertTrue("opened from the shelf", view.windowedBitmap === shelf)
                assertEquals("redrawn once loaded", Color.BLUE, view.windowedBitmap.center())
            }
        } finally {
            withContext(Dispatchers.Main) { view.disposeOldPage() }
        }
    }

    @Test(timeout = 30000)
    fun turningRepeatOnOrOffDropsTheShelvedScreen_builtInImage() = runBlocking {
        val page = Page(background = BackgroundType.BUILT_IN_IMAGE, backgroundType = BackgroundType.Image.key)
        data.db.pageDao().create(page)
        shelvedScreenIsDroppedWhenRepeatChanges(page)
    }

    @Test(timeout = 30000)
    fun turningRepeatOnOrOffDropsTheShelvedScreen_imageFile() = runBlocking {
        val image = File(dir, "repeat.png").also { writeImage(it, Color.BLUE) }
        val pageId = createPage(notebookId = null, image, BackgroundType.Image)
        shelvedScreenIsDroppedWhenRepeatChanges(checkNotNull(data.db.pageDao().getById(pageId)))
    }

    // Shelves a screen of [page], then reads it back once as drawn and once with repeat turned on.
    private suspend fun shelvedScreenIsDroppedWhenRepeatChanges(page: Page) {
        pageDataManager.requestPageLoadJoin(page.id)
        val drawn = OpenPage(page.id, page)
        val repeating = OpenPage(page.id, page.copy(backgroundType = BackgroundType.ImageRepeating.key))
        fun shelve() {
            val frame = pageDataManager.frameForFullDraw(page.id, drawn.backgroundStyle, drawn.backgroundFilePage != null)
            pageDataManager.onExit(page.id, createBitmap(400, 600), PageViewport(), checkNotNull(frame))
        }
        shelve()
        assertNotNull("same style reused", pageDataManager.takeBitmapToShow(page.id, PageViewport(), drawn.backgroundStyle))
        shelve()
        assertNull("drawn without repeat", pageDataManager.takeBitmapToShow(page.id, PageViewport(), repeating.backgroundStyle))
    }

    @Test(timeout = 30000)
    fun reopeningUsesTheNewTemplateAndDoesNotShelveAFailedDraw() = runBlocking {
        val page = Page(background = "dotted")
        data.db.pageDao().create(page)
        val missing = File(dir, "missing.png")
        data.db.ImageDao().create(Image(width = 40, height = 40, uri = missing.toURI().toString(), pageId = page.id))
        pageDataManager.requestPageLoadJoin(page.id)
        val oldFrame = createBitmap(400, 600).apply { eraseColor(Color.RED) }
        val frame = pageDataManager.frameForFullDraw(page.id, OpenPage(page.id, page).backgroundStyle, hasFile = false)
        pageDataManager.onExit(page.id, oldFrame, PageViewport(), frame)
        assertNotNull("fixture was shelved", pageDataManager.peekCachedBitmap(page.id))
        data.db.pageDao().update(page.copy(background = "blank"))

        val shown = CompletableDeferred<Unit>()
        val view = PageView(app, viewScope, pageDataManager, PageLeases(pageDataManager), data.appRepository,
            page.id, 400, 600, SnackState(), onPageShown = { _, _ -> shown.complete(Unit) })
        try {
            withTimeout(5.seconds) { shown.await() }
            withContext(Dispatchers.Main) {
                assertEquals("the old template was not reused", Color.WHITE, view.windowedBitmap.center())
                view.drawAreaScreenCoordinates(Rect(0, 0, 400, 600))
            }
        } finally {
            withContext(Dispatchers.Main) { view.disposeOldPage() }
        }
        assertNull("an incomplete draw cannot go on the shelf", pageDataManager.peekCachedBitmap(page.id))
    }

    @Test(timeout = 30000)
    fun screenBitmap_isGivenOnlyForTheBackgroundPageShownNow() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED, Color.BLUE) }
        val pageId = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport(), pageDataManager.cachedBackgroundFrame(pageId))

        // As after a reorder of an automatic PDF notebook: the page shows page 1 of the file now,
        // before anything asked for that page's background (a QuickNav preview).
        val nowShown = BackgroundPage(canonicalPath(pdf.path), 1)
        assertNull("drawn over page 0", pageDataManager.takeBitmapToShow(pageId, PageViewport(), background = nowShown))
        val drawnOver = BackgroundPage(canonicalPath(pdf.path), 0)
        assertNotNull("left on the shelf", pageDataManager.takeBitmapToShow(pageId, PageViewport(), background = drawnOver))
    }

    @Test(timeout = 30000)
    fun aPreviewWarmingAnotherFilePage_leavesThePageAsItIs() = runBlocking {
        val pdf = File(dir, "background.pdf").also { writePdf(it, Color.RED, Color.BLUE) }
        val pageId = createPage(notebookId = null, pdf, BackgroundType.Pdf(0))
        pageDataManager.requestPageLoadJoin(pageId)
        pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport(), pageDataManager.cachedBackgroundFrame(pageId))

        // A preview read before the page's background changed warms page 1 of the file.
        assertNotNull(pageDataManager.warmBackground(pdf.path, 1, 100))
        assertNotNull("shared", pageDataManager.readyBackground(pdf.path, 1))
        val shown = BackgroundPage(canonicalPath(pdf.path), 0)
        assertNotNull("still the page's request", pageDataManager.takeBitmapToShow(pageId, PageViewport(), background = shown))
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
        assertTrue(pageDataManager.dropBackgroundsOf(setOf(pdf.path)))

        // Drawn again before a render of the new file is cached.
        pageDataManager.onExit(pageId, createBitmap(10, 10), PageViewport(), pageDataManager.cachedBackgroundFrame(pageId))

        assertTrue("repaint", pageDataManager.dropBackgroundsOf(setOf(pdf.path)))
        assertNull("screen bitmap dropped", pageDataManager.takeBitmapToShow(pageId, PageViewport()))
        pageDataManager.release(pageId)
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

    private suspend fun waitForView(condition: () -> Boolean): Boolean = withTimeoutOrNull(5000) {
        while (!withContext(Dispatchers.Main) { condition() }) delay(20.milliseconds)
        true
    } ?: false

    private suspend fun createPage(notebookId: String?, file: File, type: BackgroundType, sheet: SheetSize? = null): String {
        val page = Page(notebookId = notebookId, background = file.path, backgroundType = type.key, sheet = sheet)
        data.db.pageDao().create(page)
        pageIds += page.id
        return page.id
    }

    private fun hasBackground(pageId: String) = pageDataManager.getBackground(pageId).bitmap != null

    /** Writes a [color] image to [file] in place. */
    private fun writeImage(file: File, color: Int) {
        file.outputStream().use { solid(color).compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun solid(color: Int, size: Int = 100): Bitmap = createBitmap(size, size).apply { eraseColor(color) }

    /** Writes a PDF to [file] with a page of each of [colors]. */
    private fun writePdf(file: File, vararg colors: Int) {
        val document = PdfDocument()
        try {
            colors.forEachIndexed { index, color ->
                val page = document.startPage(PdfDocument.PageInfo.Builder(200, 280, index + 1).create())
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
