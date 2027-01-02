package com.ethran.notable.testing

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.core.graphics.blue
import androidx.core.graphics.createBitmap
import com.ethran.notable.R
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.createStroke
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import kotlin.math.floor
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

internal const val VIEW_WIDTH = 400
internal const val VIEW_HEIGHT = 600
private const val NOTEBOOK = "notebook"

// Black ink on white paper is darker than this. Zoomed far out it is all edges.
private const val DARK_FAR_OUT = 150

/** A point, as x and y. */
internal typealias Place = Pair<Int, Int>

/** Strokes and photos by page, place and size, and how many there are of each. */
internal typealias SeenContent = Map<StrokeRow, Int>

/** What is seen of this ink. Ids aren't: whether a stroke keeps its own is up to the app. */
internal fun PageContent.asSeen(): SeenContent = rows().groupingBy { it.copy(id = "") }.eachCount()

/** Fails with what is missing on the pages and what is there too often, if the ink isn't the [expected]. */
internal fun assertSameContent(moment: String, expected: Map<String, SeenContent>, actual: Map<String, SeenContent>) {
    fun SeenContent.beyond(other: SeenContent) = filter { [row, count] -> count > other.getOrDefault(row, 0) }.keys
        .map { "${if (it.pointCount == 0) "a photo" else "a stroke"} at ${it.left}, ${it.top}" }
    val pages = expected.keys.toList()
    val wrong = pages.flatMap { page ->
        val [wanted, found] = expected.getValue(page) to actual[page].orEmpty()
        val name = "page ${pages.indexOf(page)}"
        wanted.beyond(found).map { "$name lacks $it" } + found.beyond(wanted).map { "$name has too often $it" }
    }
    if (wrong.isNotEmpty()) throw AssertionError("$moment\n" + wrong.joinToString("\n"))
}

/**
 * Runs [test] in a [TestNotebook] with pages of these [sheets], ink and a photo on each, on the main thread. Once the
 * editor is left at its end, no page may be held any more.
 */
internal fun inNotebook(
    sheets: List<SheetSize?>, settings: (AppSettings) -> AppSettings, isStrip: Boolean = false, test: suspend TestNotebook.() -> Unit,
) = runBlocking {
    TestNotebook(isStrip).use { notebook ->
        notebook.open(sheets, settings)
        onMain {
            notebook.test()
            notebook.tower.dropSelection()
            notebook.view.disposeOldPage()
            notebook.until("every page is let go") { notebook.held().isEmpty() }
        }
    }
}

/** A few pages in a [TestEditor], shown one at a time, or below each other if it [isStrip]. Positions are on the screen, if nothing else is said. */
internal class TestNotebook(val isStrip: Boolean) : AutoCloseable {
    val editor = TestEditor()
    val data get() = editor.data
    val view get() = editor.view
    val model get() = editor.viewModel
    val tower get() = editor.tower
    val selection get() = editor.selection.state

    lateinit var pages: List<String>
        private set

    override fun close() = editor.close()

    /** Stores a page with ink and a photo for each of [sheets], and opens the editor on the first. Not on the main thread. */
    suspend fun open(sheets: List<SheetSize?>, settings: (AppSettings) -> AppSettings) {
        pages = sheets.map { editor.newPage(it) }
        if (isStrip) {
            data.db.notebookDao().create(Notebook(id = NOTEBOOK, pageIds = pages))
            for (page in pages) data.db.pageDao().update(checkNotNull(data.db.pageDao().getById(page)).copy(notebookId = NOTEBOOK))
        }
        val random = Random(7)
        val photo = editor.newPhoto(width = 120, height = 80).toString()
        for ([page, sheet] in pages.zip(sheets)) {
            val [width, height] = sheet ?: A6_SHEET
            fun anywhere() = random.nextInt(width) to random.nextInt(height)
            val strokes = List(8) { stroke(page, anywhere(), anywhere()) } + listOf(
                stroke(page, width / 3 to height - 80, width / 2 to height + 200), // over the edges of the paper
                stroke(page, 60 to 300, -90 to 420),
            )
            data.db.strokeDao().create(strokes)
            data.db.ImageDao().create(Image(x = 140, y = 200, width = 120, height = 80, uri = photo, pageId = page))
        }
        // Stored too: the view model loads the settings at the first page shown.
        data.appRepository.kvProxy.loadAppSettings()
        GlobalAppSettings.updateInMemory { settings(it).copy(verticalNotebooks = isStrip) }
        data.appRepository.kvProxy.loadAppSettings()
        editor.open(pages.first())
    }

    /** A stroke of the slow pen through [at] on [page], in its coordinates. */
    fun stroke(page: String, vararg at: Place): Stroke =
        createStroke(page, pointsThrough(at.asList()), strokeSize = 5f, Color.BLACK, Pen.FOUNTAIN)

    /** Lets everything else go on until [condition]. */
    suspend fun until(what: String, ms: Long = 5000, condition: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!condition()) {
            assertTrue("$what: waited in vain, ${describeView()}", System.nanoTime() < end)
            delay(5.milliseconds)
        }
    }

    /** Waits until the page asked for last is loaded, and the view has come to rest. */
    suspend fun settle(what: String) {
        delay(60.milliseconds)
        val page = model.pageRequest.value?.pageId ?: pages.first()
        until("$what: the page asked for takes the pen") {
            val isZoomedOut = view.readOnlyReason == R.string.zoom_in_to_edit
            view.currentPageId == page && view.isPageDataLoaded && (!view.isReadOnly || isZoomedOut)
        }
        until("$what: the zoom is over") { view.restingViewport.value == view.viewport.value }
    }

    /** Waits until every page on the screen is loaded, and all is drawn. */
    suspend fun allLoaded() {
        // Those next to them too, whose ink may run over.
        until("the pages on the screen are loaded") { view.pageToDraw(view.viewport.value).strip!!.run { view.pagesToDraw().all { isLoaded(it.pageId) } } }
        until("the zoom is over") { view.restingViewport.value == view.viewport.value }
    }

    /** The screen must show what a new drawing of it shows, but for lines of up to [ignoredLinePx] pixels. */
    suspend fun checkPicture(what: String, ignoredLinePx: Int = 0) = editor.checkPicture(ignoredLinePx) { what }

    fun describeView() = "on page ${pages.indexOf(view.currentPageId)} at ${view.viewport.value}"

    /** A finger's scroll by [y] and [x] in [steps], as the gestures ask for it: it is done later. */
    fun drag(y: Int, x: Int = 0, steps: Int = 5) {
        val token = tower.beginTransform()
        repeat(steps) { tower.requestTransform(token, Offset(x.toFloat() / steps, y.toFloat() / steps), 1f, Offset.Zero) }
        tower.settleTransform(token)
    }

    suspend fun turnTo(page: String) {
        model.changePage(page)
        settle("turned to page ${pages.indexOf(page)}")
    }

    /* ---------------- changing the ink ---------------- */

    /** Draws through [at] as the pen does: a stroke each time it comes into the area it may write in, each an undo step. */
    fun write(vararg at: Place) {
        for (points in strokesIn(at.asList())) {
            editor.nowMs += 1000
            val [scroll, zoom] = view.viewport.value
            val onPage = points.map { it.copy(x = it.x / zoom + scroll.x, y = it.y / zoom + scroll.y) }
            val _ = handleDraw(view, view.currentPageId, editor.history, strokeSize = 5f, Color.BLACK, Pen.FOUNTAIN, onPage)
        }
    }

    /** What the firmware reports of a pen's way through [at], on the screen. */
    fun strokesIn(at: List<Place>): List<List<StrokePoint>> {
        val area = view.penArea
        val strokes = mutableListOf<MutableList<StrokePoint>>()
        var wasIn = false
        for (point in pointsThrough(at)) {
            val isIn = area.contains(IntOffset(floor(point.x).toInt(), floor(point.y).toInt()))
            if (isIn && !wasIn) strokes += mutableListOf<StrokePoint>()
            if (isIn) strokes.last() += point
            wasIn = isIn
        }
        return strokes.filter { it.size > 1 }
    }

    fun erase(vararg at: Place, eraser: Eraser = Eraser.PEN) {
        val _ = handleErase(view, editor.history, editor.track(*at), eraser)
    }

    /** Encloses [area] with the lasso eraser. */
    fun eraseIn(area: Rect) = area.run {
        erase(left to top, right to top, right to bottom, left to bottom, left to top, eraser = Eraser.SELECT)
    }

    /** Selects what is in [area], and returns whether there was something. */
    fun select(area: Rect): Boolean {
        tower.selectRectangle(area)
        return selection.selection != null
    }

    fun moveSelection(x: Int, y: Int) = selection.update { it.copy(displacement = IntOffset(x, y)) }

    /** As the app does when memory runs short, if [page] isn't in use. */
    fun dropFromMemory(page: String) {
        if (page !in held() && data.pageDataManager.validatePageDataLoaded(page)) data.pageDataManager.removePage(page)
    }

    /* ---------------- what there is now ---------------- */

    /** The pages that may not drop out of memory. */
    fun held(): Set<String> {
        val held = data.pageDataManager.javaClass.getDeclaredField("held").apply { isAccessible = true }.get(data.pageDataManager)
        // It has a lock of its own, which isn't taken here.
        while (true) try {
            return (held as Set<*>).mapTo(HashSet()) { it as String }
        } catch (_: ConcurrentModificationException) {
        }
    }

    /** Reads every page that isn't in memory, and returns what ink each has. */
    suspend fun allContent(): Map<String, SeenContent> {
        for (page in pages) data.pageDataManager.requestPageLoadJoin(page)
        return pages.associateWith {
            PageContent(data.pageDataManager.getStrokes(it), data.pageDataManager.getImages(it)).asSeen()
        }
    }

    /** What ink each page has in the database, once all is saved. */
    suspend fun savedContent(): Map<String, SeenContent> = pages.associateWith { editor.savedContent(it).asSeen() }

    /** How many strokes and photos all pages have. */
    suspend fun contentCount(): Int = allContent().values.sumOf { it.values.sum() }

    /** As [contentCount], once what is selected is put down: what it adds to the pages counts, what it has lifted off them not twice. */
    suspend fun contentCountPutDown(): Int = contentCount() +
        (selection.selection?.run { content.ids.size - lifted.ids.size } ?: 0)

    /** Whether ink shows at ([x], [y]) on the screen, or next to it. */
    fun isInkAt(x: Float, y: Float): Boolean {
        val near = Rect(x.toInt() - 2, y.toInt() - 2, x.toInt() + 3, y.toInt() + 3)
        if (!near.intersect(0, 0, view.viewWidth, view.viewHeight)) return false
        val picture = createBitmap(view.viewWidth, view.viewHeight)
        view.drawScreen(Canvas(picture), Rect(0, 0, view.viewWidth, view.viewHeight))
        return (near.top until near.bottom).any { down ->
            (near.left until near.right).any { across -> picture.getPixel(across, down).blue < DARK_FAR_OUT }
        }
    }

    private fun pointsThrough(at: List<Place>): List<StrokePoint> = at.zipWithNext().flatMap { [a, b] ->
        List(12) { StrokePoint(a.first + (b.first - a.first) * it / 12f, a.second + (b.second - a.second) * it / 12f, pressure = 0.5f) }
    } + at.last().let { StrokePoint(it.first.toFloat(), it.second.toFloat(), pressure = 0.5f) }
}
