package com.ethran.notable.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.CachedBackground
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.utils.writeThumbnail
import com.ethran.notable.io.getReceivedFilesDir
import com.ethran.notable.io.thumbnailFile
import com.ethran.notable.io.thumbnailKeyFor
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.TestNotebook
import com.ethran.notable.testing.VIEW_HEIGHT
import com.ethran.notable.testing.VIEW_WIDTH
import com.ethran.notable.testing.inNotebook
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

// The second page is narrower than the others, and the third one lies on its side.
private val SHEETS = listOf(A6_SHEET, SheetSize(420, 594), SheetSize(849, 600), A6_SHEET, A6_SHEET, A6_SHEET, A6_SHEET, A6_SHEET)

/** A notebook's pages below each other, to read: the screen has to show what a new drawing of it shows. */
@RunWith(AndroidJUnit4::class)
class NotebookStripTest {
    private fun inStrip(test: suspend TestNotebook.() -> Unit) =
        inNotebook(SHEETS, settings = { it.copy(fitPortrait = FitMode.FIT_TO_WIDTH) }, isStrip = true, test = test)

    private suspend fun TestNotebook.zoomBy(factor: Float) {
        view.settleTransform(view.currentShowing, listOf(ScreenTransform(scaleFactor = factor, zoomPivotPx = Offset(200f, 300f))), snapPivotPx = null)
        view.focusCentrePage()
    }

    /** Waits until the toolbar has the page in focus, and its place is [pageIndex]. */
    private suspend fun TestNotebook.awaitFocus(pageIndex: Int) =
        until("the toolbar shows page $pageIndex") { view.currentPageId == pages[pageIndex] && model.toolbarState.value.pageId == pages[pageIndex] }

    @Test(timeout = 60_000)
    fun scrolled_andZoomed() = inStrip {
        val random = Random(3)
        for (round in 0 until 12) {
            if (round % 3 == 2) zoomBy(.6f + random.nextFloat())
            repeat(6) {
                val by = Offset(random.nextInt(-40, 40) + random.nextFloat(), random.nextInt(-260, 90) + random.nextFloat())
                view.previewTransform(view.currentShowing, listOf(ScreenTransform(pan = by)))
            }
            if (round % 2 == 0) view.focusCentrePage()
            allLoaded()
            checkPicture("round $round", ignoredLinePx = 1) // the edge of a photo
        }
    }

    @Test(timeout = 60_000)
    fun theFocus_followsAScroll_andTurnsGoOnFromThere() = inStrip {
        allLoaded()
        val showing = view.currentShowing
        drag(y = -900)
        awaitFocus(3)
        assertEquals("nothing else was shown", showing, view.currentShowing)
        allLoaded()
        checkPicture("scrolled", ignoredLinePx = 1)

        turnTo(pages[5])
        assertEquals("at its top, to the pixel", 0f, view.scroll.y * view.zoom, 1f)
        allLoaded()
        checkPicture("turned")
        drag(y = 900)
        until("scrolled on") { view.currentPageId != pages[5] }
        assertEquals("no page is asked for any more", null, model.pageRequest.value)
        turnTo(pages[5])
        assertEquals("back there", 0f, view.scroll.y * view.zoom, 1f)
        val _ = data.pageSaver.saveAll()
        assertEquals("it opens there again", 0f, data.db.pageDao().getById(pages[5])!!.positionY * view.zoom, 1f)
    }

    /** The fingers still on the screen move neither the place turned to nor the focus, though the middle of the view is on the page after it. */
    @Test(timeout = 60_000)
    fun aScroll_endsWithATurn_alsoInTheSameStrip() = inStrip {
        val token = tower.beginTransform()
        tower.requestTransform(token, Offset(0f, -20f), 1f, Offset.Zero)
        turnTo(pages[2])
        allLoaded()
        val turned = view.viewport.value
        view.previewTransform(view.currentShowing - 1, listOf(ScreenTransform(pan = Offset(0f, -100f)))) // queued before
        tower.requestTransform(token, Offset(0f, -100f), 1f, Offset.Zero)
        tower.settleTransform(token)
        delay(200.milliseconds)
        assertEquals(turned, view.viewport.value)
        assertEquals(pages[2], view.currentPageId)
        assertEquals(pages[2], model.toolbarState.value.pageId)
    }

    /** Back from another screen, the view is a new one that has shown no request yet. */
    @Test(timeout = 60_000)
    fun theFocus_followsAScroll_inAViewOpenedAgain() = inStrip {
        turnTo(pages[3])
        drag(y = -900)
        until("scrolled on") { view.currentPageId != pages[3] }
        val left = view.currentPageId
        val again = withContext(Dispatchers.IO) { editor.newView(left) }
        again.previewTransform(again.currentShowing, listOf(ScreenTransform(pan = Offset(0f, -900f))))
        again.focusCentrePage()
        assertTrue("scrolled on", again.currentPageId != left)
        assertEquals(again.currentPageId, model.toolbarState.value.pageId)
        again.disposeOldPage()
    }

    @Test(timeout = 60_000)
    fun aPageStillLoading_isScrolledOver_andComesLater() = inStrip {
        val read = CompletableDeferred<Unit>()
        data.beforePageRead = { if (it == pages[4]) read.await() }
        turnTo(pages[0])
        model.changePage(pages[4])
        until("it is shown") { view.currentPageId == pages[4] }
        drag(y = -50)
        until("it is scrolled") { view.scroll.y > 0f }
        delay(200.milliseconds)
        read.complete(Unit)
        allLoaded()
        val [scroll, zoom] = view.viewport.value
        val ink = data.pageDataManager.getStrokes(pages[4]).map { it.points[it.points.size / 2] }
            .map { Offset((it.x - scroll.x) * zoom, (it.y - scroll.y) * zoom) }
            .filter { it.x in 0f..<VIEW_WIDTH.toFloat() && it.y in 0f..<VIEW_HEIGHT.toFloat() }
        assertTrue("with its ink", ink.isNotEmpty() && ink.all { isInkAt(it.x, it.y) })
        checkPicture("loaded late", ignoredLinePx = 1)
    }

    @Test(timeout = 60_000)
    fun afterAScroll_thePageAtTheMiddleIsLoadedFirst() = inStrip {
        allLoaded()
        val read = ConcurrentLinkedQueue<String>()
        data.beforePageRead = { read += it }
        view.previewTransform(view.currentShowing, listOf(ScreenTransform(pan = Offset(0f, -1500f))))
        allLoaded()
        val centre = view.pageToDraw(view.viewport.value).strip!!.view.centrePage.pageId
        assertEquals(pages.indexOf(centre), pages.indexOf(read.first()))
        assertTrue("others came too", read.size > 1)
    }

    @Test(timeout = 60_000)
    fun aPageInMemory_opensWithoutItsPensOnTheMainThread() = inStrip {
        allLoaded()
        data.pageDataManager.requestPageLoadJoin(pages[5])
        val before = editor.penRunsOnMainThread.get()
        turnTo(pages[5])
        allLoaded()
        assertEquals(before, editor.penRunsOnMainThread.get())
        checkPicture("turned")
    }

    /** Pages come, go and change by a sync, and by QuickNav, while the strip shows. */
    @Test(timeout = 60_000)
    fun pagesChangedElsewhere_changeTheStrip_andTheViewStays() = inStrip {
        turnTo(pages[4])
        allLoaded()
        val at = view.viewport.value
        fun shown() = view.pageToDraw(view.viewport.value).strip!!.view.layout

        data.appRepository.deletePage(pages[0])
        until("the page is gone") { shown()[pages[0]] == null }
        assertEquals(pages[4], view.currentPageId)
        assertEquals("not a pixel away", 0f, (view.viewport.value.scroll - at.scroll).getDistance() * at.zoom, 1f)
        allLoaded()
        checkPicture("a page above is gone")

        val page = checkNotNull(data.db.pageDao().getById(pages[5]))
        data.db.pageDao().update(page.copy(sheet = SheetSize(300, 300)))
        until("the page has its new size") { shown()[pages[5]]?.sheet?.height == 300 }
        allLoaded()
        checkPicture("the page below is smaller")

        data.appRepository.deletePage(pages[4])
        until("the page after it has the focus") { view.currentPageId == pages[5] && model.toolbarState.value.pageId == pages[5] }
        allLoaded()
        checkPicture("the page shown is gone")
    }

    @Test(timeout = 60_000)
    fun aPageAddedAtTheEnd_isShown_asLargeAsTheLast() = inStrip {
        turnTo(pages.last())
        assertNotNull("there is a place for the button", view.stripEnd.first())
        val notebook = checkNotNull(data.db.pageDao().getById(pages[0])?.notebookId)
        val added = checkNotNull(data.appRepository.newPageAtEnd(notebook))
        turnTo(added)
        allLoaded()
        assertEquals(SHEETS.last(), view.openPage.sheet)
        assertEquals("it is the last", added, view.pageToDraw(view.viewport.value).strip!!.view.layout.pages.last().pageId)
        checkPicture("added")
    }

    /** Received files aren't watched, so a turn has to look. */
    @Test(timeout = 60_000)
    fun aTurn_showsABackgroundThatAnotherAppChanged() = inStrip {
        val folder = getReceivedFilesDir().apply { val _ = mkdirs() }
        val file = File.createTempFile("received", ".png", folder)
        fun write(color: Int, size: Int) = createBitmap(size, size).apply { eraseColor(color) }
            .let { image -> file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) } }
        fun shows(color: Int) = createBitmap(VIEW_WIDTH, VIEW_HEIGHT).run {
            view.drawScreen(Canvas(this), Rect(0, 0, width, height))
            (0 until height).any { getPixel(width / 2, it) == color }
        }
        try {
            write(Color.RED, size = 300)
            val page = checkNotNull(data.db.pageDao().getById(pages[1]))
            data.db.pageDao().update(page.copy(background = file.path, backgroundType = BackgroundType.Image.key))
            turnTo(pages[1])
            until("the background shows") { shows(Color.RED) }
            turnTo(pages[0])
            allLoaded()
            write(Color.BLUE, size = 400)
            turnTo(pages[1])
            until("the new one shows") { shows(Color.BLUE) && !shows(Color.RED) }
        } finally {
            file.delete()
        }
    }

    /** Zoomed in, one takes tens of megabytes. */
    @Test(timeout = 60_000)
    fun backgrounds_areOnlyAsLargeAsTheyShow() = inStrip {
        val widths = ConcurrentHashMap<Int, Int>() // the widest render, by page
        val read = CachedBackground.read
        CachedBackground.read = { _, number, width -> widths.merge(number, width, ::maxOf); createBitmap(20, 20) }
        try {
            for ([index, id] in pages.withIndex()) {
                val page = checkNotNull(data.db.pageDao().getById(id))
                data.db.pageDao().update(page.copy(background = "strip.pdf", backgroundType = BackgroundType.Pdf(index).key))
            }
            until("the strip has the backgrounds") { view.pageToDraw(view.viewport.value).strip!!.run { pages.all { page(it).backgroundName == "strip.pdf" } } }
            turnTo(pages[2])
            allLoaded()
            view.settleTransform(view.currentShowing, listOf(ScreenTransform(scaleFactor = 4f, zoomPivotPx = Offset(200f, 300f))), snapPivotPx = null)
            view.focusCentrePage()
            allLoaded()
            val toDraw = view.pageToDraw(view.viewport.value)
            assertTrue("one is next to the view", toDraw.pages.any { !it.isOnScreen })
            for (drawn in toDraw.pages) {
                val page = pages.indexOf(drawn.page.pageId)
                val isLarge = (widths[page] ?: 0) > checkNotNull(drawn.page.sheet).width
                assertEquals("page $page at ${view.zoom}, widths: $widths", drawn.isOnScreen, isLarge)
            }
            // Turned to the top of a page, the one before it ends where the screen begins: only its border is drawn.
            turnTo(pages[5])
            allLoaded()
            assertTrue(view.redrawIfLoaded())
            until("the page is sharp") { (widths[5] ?: 0) > A6_SHEET.width }
            delay(200.milliseconds)
            assertTrue("the page before it, widths: $widths", (widths[4] ?: 0) <= A6_SHEET.width)
        } finally {
            CachedBackground.read = read
        }
    }

    /** The strip lies on whole pixels, here a bit past where the fit puts it. */
    @Test(timeout = 60_000)
    fun theLastPage_isAtItsFit() =
        inNotebook(List(2) { SheetSize(2480, 1995) }, settings = { it.copy(fitPortrait = FitMode.FIT_TO_WIDTH) }, isStrip = true) {
            turnTo(pages[1])
            assertFalse(view.viewFit.first().isOffFit)
        }

    @Test(timeout = 60_000)
    fun aPageStillLoading_showsItsThumbnail() = inStrip {
        allLoaded()
        fun isPreview() = isInkAt(VIEW_WIDTH / 2f, VIEW_HEIGHT / 2f)
        val page = checkNotNull(data.db.pageDao().getById(pages[4]))
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = checkNotNull(thumbnailFile(context.cacheDir, page.id, thumbnailKeyFor(page, BackgroundType.Native)))
        try {
            assertTrue(writeThumbnail(createBitmap(40, 40).apply { eraseColor(Color.BLACK) }, file))
            val read = CompletableDeferred<Unit>()
            data.beforePageRead = { if (it == page.id) read.await() }
            model.changePage(page.id)
            until("it is shown") { view.currentPageId == page.id }
            assertTrue("from the start", isPreview())
            read.complete(Unit)
            allLoaded()
            checkPicture("loaded")
        } finally {
            file.delete()
        }
    }

    @Test(timeout = 60_000)
    fun nothing_canBeChanged() = inStrip {
        allLoaded()
        val before = allContent()
        val _ = editor.history.commit(PageEdit(removed = data.pageDataManager.getContent(pages[0])))
        tower.clearPage()
        tower.undo()
        editor.selection.paste()
        assertFalse("nothing is selected", select(Rect(0, 0, VIEW_WIDTH, VIEW_HEIGHT)))
        delay(100.milliseconds)
        assertEquals(before, allContent())
        checkPicture("as before")

        turnTo(pages.last())
        model.loadToolbarState("notebook", pages.last())
        until("the toolbar has the notebook") { model.toolbarState.value.notebookId == "notebook" }
        model.onToolbarAction(ToolbarAction.AddPage)
        model.onToolbarAction(ToolbarAction.BackgroundChanged("native", "lined"))
        model.onToolbarAction(ToolbarAction.ToggleBackgroundSelector(true))
        assertFalse("no background can be picked", model.toolbarState.value.isBackgroundSelectorModalOpen)
        model.goToNextPage() // there is none
        delay(200.milliseconds)
        assertEquals("no new page", pages, data.db.notebookDao().getById("notebook")?.pageIds)
        assertEquals("its background", "blank", data.db.pageDao().getById(pages.last())?.background)
    }

    /** Those beyond that show as paper, whichever they are by then. */
    @Test(timeout = 60_000)
    fun morePages_thanAreKeptLoaded() = inNotebook(List(24) { SheetSize(849, 300) }, settings = { it }, isStrip = true) {
        zoomBy(.13f)
        turnTo(pages[4])
        fun loaded() = view.pageToDraw(view.viewport.value).pages.size
        for (y in listOf(-60f, -60f, -60f, 60f, 60f, 60f)) {
            until("as many as are kept") { loaded() == 12 }
            delay(200.milliseconds)
            view.previewTransform(view.currentShowing, listOf(ScreenTransform(pan = Offset(0f, y))))
            checkPicture("moved by $y", ignoredLinePx = 1)
            view.focusCentrePage()
            checkPicture("at rest after $y", ignoredLinePx = 1)
        }
    }

    @Test(timeout = 60_000)
    fun theViewTurned_andZoomedFarOut() = inStrip {
        drag(y = -900)
        awaitFocus(3)
        editor.resize(VIEW_HEIGHT, VIEW_WIDTH)
        allLoaded()
        checkPicture("on its side")
        zoomBy(.25f)
        allLoaded()
        checkPicture("zoomed out")
    }
}
