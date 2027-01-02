package com.ethran.notable.testing

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntOffset
import androidx.core.graphics.blue
import androidx.core.graphics.createBitmap
import androidx.room.withTransaction
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.ScreenTransform
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.notebook.NearbyPages
import com.ethran.notable.editor.notebook.NotebookStrip
import com.ethran.notable.editor.notebook.StripViewport
import com.ethran.notable.editor.notebook.VerticalNotebook
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.handleDraw
import com.ethran.notable.editor.utils.handleErase
import com.ethran.notable.editor.utils.createStroke
import com.ethran.notable.utils.AppResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import java.io.File
import java.util.Date
import kotlin.math.floor
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

/** The view of a [TestNotebook]: smaller than [A4_SHEET], so that there is something to scroll both ways. */
internal const val VIEW_WIDTH = 820
internal const val VIEW_HEIGHT = 1100

internal val A4_SHEET = SheetSize(1000, 1400)

/** One and a half fit on the screen. */
internal val SLIDE_SHEET = SheetSize(1000, 700)

// Black ink on white paper is darker than this, its shaded edges aside. Zoomed far out it is all edges.
private const val DARK = 90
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
    val wrong = (expected.keys + actual.keys).flatMap { page ->
        val [wanted, found] = expected[page].orEmpty() to actual[page].orEmpty()
        wanted.beyond(found).map { "$page lacks $it" } + found.beyond(wanted).map { "$page has too often $it" }
    }
    if (wrong.isNotEmpty()) throw AssertionError("$moment\n" + wrong.joinToString("\n"))
}

/**
 * Runs [test] in a [TestNotebook] with pages of these [sheets], on the main thread. Once the editor is left at its end,
 * every page has to be let go.
 */
internal fun inNotebook(
    sheets: List<SheetSize?> = List(12) { A4_SHEET }, background: String = "blank", isStrip: Boolean = true,
    settings: (AppSettings) -> AppSettings = { it }, test: suspend TestNotebook.() -> Unit,
) = runBlocking {
    TestNotebook(sheets, background, isStrip, settings).use { notebook ->
        onMain {
            notebook.test()
            notebook.leave()
        }
    }
}

/**
 * A notebook in a [TestEditor], which shows its pages p0, p1 and so on below each other if it [isStrip], or else one at a
 * time. All of it runs on the main thread. Positions are on the screen, if nothing else is said.
 */
internal class TestNotebook(
    private val sheets: List<SheetSize?>, background: String, private val isStrip: Boolean, settings: (AppSettings) -> AppSettings,
) : AutoCloseable {
    private val screen = SCREEN_WIDTH to SCREEN_HEIGHT
    private val id = "notebook"
    private val files = mutableListOf<File>()
    val editor = TestEditor(VIEW_WIDTH, VIEW_HEIGHT)
    val data get() = editor.data
    val view: PageView get() = editor.view
    val model get() = editor.viewModel
    val tower get() = editor.tower
    val selection get() = model.selectionState

    /** The pages the notebook lists. */
    var pages: List<String> = sheets.indices.map { "p$it" }
        private set

    init {
        SCREEN_WIDTH = VIEW_WIDTH
        SCREEN_HEIGHT = VIEW_HEIGHT
        GlobalAppSettings.updateInMemory { settings(it.copy(verticalNotebooks = isStrip)) }
        runBlocking {
            data.db.notebookDao().create(Notebook(id = id, pageIds = pages, defaultSheet = sheets.last()))
            data.db.withTransaction {
                for ([i, sheet] in sheets.withIndex())
                    data.db.pageDao().create(Page(id = pages[i], notebookId = id, background = background, sheet = sheet))
            }
        }
    }

    override fun close() {
        editor.close()
        files.forEach { it.delete() }
        SCREEN_WIDTH = screen.first
        SCREEN_HEIGHT = screen.second
    }

    suspend fun leave() {
        if (!editor.isOpen) return
        editor.leave()
        until("every page is let go") { held().isEmpty() }
    }

    /* ---------------- what is stored before the editor opens ---------------- */

    /** A stroke of the slow pen through [at] on [page], in its coordinates. */
    fun stroke(page: String, vararg at: Place, id: String): Stroke =
        createStroke(page, pointsThrough(at.asList()), strokeSize = 5f, Color.BLACK, Pen.FOUNTAIN).copy(id = id)

    suspend fun store(vararg strokes: Stroke) = data.db.strokeDao().create(strokes.asList())

    /** Stores ink on every page, some of it over the page's bottom, its top and its left side. */
    suspend fun storeStrokes() {
        val random = Random(7)
        val strokes = pages.zip(sheets).flatMap { [page, sheet] ->
            val [width, height] = sheet ?: A4_SHEET
            fun anywhere() = random.nextInt(width) to random.nextInt(height)
            List(12) { stroke(page, anywhere(), anywhere(), id = "$page-$it") } + listOf(
                stroke(page, width * 3 / 10 to height - 80, width / 2 to height + 300, id = "$page-bottom"),
                stroke(page, width * 6 / 10 to 60, width * 7 / 10 to -250, id = "$page-top"),
                stroke(page, 60 to 300, -90 to 420, id = "$page-side"),
            )
        }
        store(*strokes.toTypedArray())
    }

    /** Stores a photo on every page. */
    suspend fun storePhotos() {
        val photo = editor.newPhoto(width = 160, height = 120).toString()
        for (page in pages) data.db.ImageDao().create(Image(x = 240, y = 150, width = 160, height = 120, uri = photo, pageId = page))
    }

    /** Changes the record of [page]. */
    suspend fun change(page: String, change: (Page) -> Page) =
        data.db.pageDao().update(change(checkNotNull(data.db.pageDao().getById(page))))

    /** Gives every page a file of its own with a picture for its background: [PICTURE], with a black bar at the top. */
    suspend fun storePictures() {
        val [width, height] = checkNotNull(sheets.first())
        val picture = createBitmap(width, height)
        Canvas(picture).run {
            drawColor(PICTURE)
            drawRect(Rect(100, 100, 900, 130), Paint().apply { color = Color.BLACK })
        }
        for (page in pages) {
            val file = File.createTempFile("background", ".png").also { files += it }
            file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
            change(page) { it.copy(backgroundType = "image", background = file.absolutePath) }
        }
    }

    /* ---------------- the editor ---------------- */

    /** Opens the editor on [page]. With [awaitsPages] the pages in view are loaded then. */
    suspend fun open(page: String = "p0", awaitsPages: Boolean = true) {
        editor.open(page, awaitsPages)
        if (awaitsPages) ready()
    }

    suspend fun reopen() {
        editor.reopen()
        settle("come back to")
    }

    /** Lets everything else go on until [condition]. */
    suspend fun until(what: String, ms: Long = 5000, condition: () -> Boolean) {
        val end = System.nanoTime() + ms * 1_000_000
        while (!condition()) {
            assertTrue("$what: waited in vain, ${describeView()}", System.nanoTime() < end)
            delay(5.milliseconds)
        }
    }

    /** Waits until the pages in view take the pen, or in an overview, until each shows its preview or its ink. */
    suspend fun ready() = until("the pages in view are loaded") { view.pageReady || view.isOverview && blankPages().isEmpty() }

    /** Waits until the pages are loaded, and the toolbar shows the page in focus. */
    suspend fun settle(what: String) {
        delay(60.milliseconds)
        until("$what: the page in the toolbar") { model.toolbarState.value.pageId == view.currentPageId }
        ready()
        until("$what: its number") { model.toolbarState.value.currentPageNumber == pages.indexOf(view.currentPageId) }
    }

    /** Waits as [settle]. Then the screen must show what a new drawing of it shows. */
    suspend fun check(what: String) {
        settle(what)
        checkPicture(what)
    }

    /** The screen must show what a new drawing of it shows, to the pixel if [isExact], or but for lines of up to [ignoredLinePx] pixels. */
    suspend fun checkPicture(what: String, ignoredLinePx: Int = 0, isExact: Boolean = false) = editor.checkPicture(ignoredLinePx, isExact) { what }

    fun describeView() = "on ${view.currentPageId} at ${view.viewport.value}"

    /* ---------------- moving the view ---------------- */

    /** A step of a scroll. */
    suspend fun pan(x: Float, y: Float) = view.previewTransform(view.currentPageId, listOf(ScreenTransform(pan = Offset(x, y))))

    /** The end of a scroll or a zoom. */
    suspend fun rest() {
        view.settleTransform(view.currentPageId, emptyList(), snapPivotPx = null)
        view.focusCentrePage()
    }

    suspend fun zoomTo(zoom: Float) {
        view.settleTransform(view.currentPageId, listOf(ScreenTransform(scaleFactor = zoom / view.zoom)), snapPivotPx = null)
        view.focusCentrePage()
    }

    /** A finger's scroll by [y] and [x] in [steps], as the gestures ask for it: it is done later. Goes on if not [ended]. */
    fun drag(y: Int, x: Int = 0, steps: Int = 5, ended: Boolean = true): Int {
        val token = tower.beginTransform()
        repeat(steps) { tower.requestTransform(token, Offset(x.toFloat() / steps, y.toFloat() / steps), 1f, Offset.Zero) }
        if (ended) tower.settleTransform(token)
        return token
    }

    /** Scrolls by [y] with a finger, and waits until everything has followed. */
    suspend fun scroll(y: Int) {
        drag(y)
        settle("scrolled by $y")
    }

    suspend fun turnTo(page: String) {
        model.changePage(page)
        settle("turned to $page")
    }

    /** Asks for [page] as QuickNav does, and waits until it is shown. */
    suspend fun goTo(page: String, move: PageMove) {
        val request = PageRequest.to(page, move)
        CanvasEventBus.changePage.emit(request)
        until("$page is shown") { view.shownRequests.value >= request.number }
    }

    /** Has [page] in focus without moving the view, as the view does with the one at its middle once it rests. */
    fun focusOn(page: String) {
        if (page == view.currentPageId) return
        PageView::class.java.getDeclaredMethod("focusOn", NotebookStrip::class.java, String::class.java)
            .apply { isAccessible = true }.invoke(view, vertical.strip, page)
    }

    /* ---------------- changing the ink ---------------- */

    /**
     * Draws through [at] as the pen does: a stroke each time it comes into the area it may write in. Returns how many.
     * They are an undo step of their own, unless they are [soon] after the ones before.
     */
    fun write(vararg at: Place, soon: Boolean = false): Int {
        editor.nowMs += if (soon) 50 else 1000
        val strokes = strokesIn(at.asList())
        for (points in strokes) commit(points)
        return strokes.size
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
        return strokes
    }

    fun commit(onScreen: List<StrokePoint>) {
        val [scroll, zoom] = view.viewport.value
        val points = onScreen.map { it.copy(x = it.x / zoom + scroll.x, y = it.y / zoom + scroll.y) }
        handleDraw(view, editor.history, strokeSize = 5f, Color.BLACK, Pen.FOUNTAIN, points)
    }

    fun erase(vararg at: Place, eraser: Eraser = Eraser.PEN) = handleErase(view, editor.history, editor.track(*at), eraser)

    /** Encloses [area] with the lasso eraser. */
    fun eraseIn(area: Rect, eraser: Eraser = Eraser.SELECT) = area.run {
        erase(left to top, right to top, right to bottom, left to bottom, left to top, eraser = eraser)
    }

    /** Selects what is in [area], and returns the ids of its strokes. */
    fun select(area: Rect): Set<String> {
        tower.selectRectangle(area)
        return selection.selection?.content?.ids.orEmpty()
    }

    fun moveSelection(x: Int = 0, y: Int = 0) = selection.update { it.copy(displacement = IntOffset(x, y)) }

    /** Puts down what is selected [x] and [y] pages' pixels from where it was. */
    fun putDown(x: Int = 0, y: Int = 0) {
        assertTrue("something is selected", selection.selection != null)
        moveSelection(x, y)
        tower.dropSelection()
    }

    suspend fun undo() {
        tower.undo()
        delay(40.milliseconds)
    }

    suspend fun redo() {
        tower.redo()
        delay(40.milliseconds)
    }

    /* ---------------- what a sync or QuickNav changes meanwhile ---------------- */

    /** Changes the notebook's list of pages. A page no longer in it is deleted, a new one is like the first was. */
    suspend fun changePages(change: MutableList<String>.() -> Unit) {
        val before = pages
        pages = before.toMutableList().apply(change)
        data.db.withTransaction {
            for (page in before - pages.toSet()) data.db.pageDao().delete(page)
            for (page in pages - before.toSet()) data.db.pageDao().create(Page(id = page, notebookId = id, sheet = sheets.first()))
            data.db.notebookDao().setPageIds(id, pages, Date())
        }
    }

    /** Takes the records of [missing] pages away, which the notebook still lists, and returns what brings one back. */
    suspend fun withhold(vararg missing: String): suspend (page: String) -> Unit {
        val records = missing.associateWith { checkNotNull(data.db.pageDao().getById(it)) }
        for (page in missing) data.db.pageDao().delete(page)
        return { page -> data.db.pageDao().create(records.getValue(page)) }
    }

    suspend fun deleteNotebook() {
        data.db.notebookDao().delete(id)
        pages = emptyList()
    }

    /** Waits until the strip has the pages that the last [changePages] left. */
    suspend fun awaitPagesThereAre() {
        // A page asked for just before it was deleted shows by itself, empty.
        if (!view.showsStrip) model.changePage(pages.first())
        until("the strip has the pages there are") { view.showsStrip && pages.all(view::shows) }
    }

    /** As the app does when memory runs short, if [page] isn't in use. */
    fun dropFromMemory(page: String) {
        if (page !in held() && data.pageDataManager.validatePageDataLoaded(page)) data.pageDataManager.removePage(page)
    }

    /* ---------------- what there is now ---------------- */

    private val vertical: VerticalNotebook get() = view.privateField("vertical") as VerticalNotebook
    private val stripView: StripViewport? get() = vertical.privateField("viewport") as StripViewport?

    /** What is read of the pages on the screen and next to it. */
    val nearby: NearbyPages get() = vertical.privateField("nearby") as NearbyPages

    /** The pages on the screen, those aside of which only a few rows show. */
    fun pagesOnScreen(): List<String> =
        checkNotNull(stripView).pagesBetween(SLIVER, view.viewHeight - SLIVER).map { it.pageId }

    private fun blankPages() = pagesOnScreen().filterNot { nearby.isReady(it) || nearby.previewOf(it) != null }

    /** The pages that show as their previews, or are about to. */
    fun previewed(): List<String> = (nearby.privateField("nearbyPages") as Map<*, *>).keys.map { it as String }
        .filter { !nearby.isHeld(it) || nearby.previewOf(it) != null }

    /** The pages that may not drop out of memory. */
    fun held(): Set<String> {
        val held = data.pageDataManager.privateField("held") as Set<*>
        // It has a lock of its own, which isn't taken here.
        while (true) try {
            return held.mapTo(HashSet()) { it as String }
        } catch (_: ConcurrentModificationException) {
        }
    }

    fun strokesOn(page: String): List<Stroke> = data.pageDataManager.getStrokes(page)

    private fun inkOn(page: String) = PageContent(strokesOn(page), data.pageDataManager.getImages(page))

    /** Reads every page that isn't in memory, and returns what ink each has. */
    suspend fun allContent(): Map<String, SeenContent> {
        for (page in pages) data.pageDataManager.requestPageLoadJoin(page)
        return pages.associateWith { inkOn(it).asSeen() }
    }

    /** How many strokes and photos all pages have. What is selected counts where it was, and what is pasted only once it is put down. */
    suspend fun contentCount(): Int = allContent().values.sumOf { it.values.sum() }

    /** As [contentCount], once what is selected is put down: what it adds to the pages counts, what it has lifted off them not twice. */
    suspend fun contentCountPutDown(): Int = contentCount() +
        (selection.selection?.run { content.ids.size - lifted.ids.size } ?: 0)

    /** Whether the page that commands go to is on the screen, if only by the room beside it. */
    fun isFocusOnScreen(): Boolean = !view.showsStrip || view.currentPageId in pagesOnScreen() ||
        on(view.currentPageId, 0, 0, 1, checkNotNull(view.sheet).height).let { it.bottom > 0 && it.top < view.viewHeight }

    /** The ids of the strokes on each page that has some, of those in memory. */
    fun idsByPage(): Map<String, Set<String>> =
        pages.associateWith { page -> strokesOn(page).mapTo(HashSet()) { it.id } }.filterValues { it.isNotEmpty() }

    /** Where each stroke starts: its page, and how far down that. It gets another id with another page. */
    fun starts(): Set<Pair<String, Int>> =
        pages.flatMapTo(HashSet()) { page -> strokesOn(page).map { page to it.points.first().y.toInt() } }

    /** Saves, and returns the strokes each page has in the database then, by their ids. */
    suspend fun savedIdsByPage(): Map<String, Set<String>> {
        assertTrue("saved", data.pageSaver.saveAll() is AppResult.Success)
        return pages.associateWith { page -> data.storedStrokes(page).mapTo(HashSet()) { it.id } }.filterValues { it.isNotEmpty() }
    }

    /** Where the part [left], [top], [right], [bottom] of [page] lies. */
    fun on(page: String, left: Int, top: Int, right: Int, bottom: Int): Rect =
        checkNotNull(view.shownPages[page]).viewport.toScreen(Rect(left, top, right, bottom))

    /** How far down the strip the top of the view is, in its pixels. */
    fun topOfView(): Float = pages.zip(sheets).takeWhile { it.first != view.currentPageId }.sumOf { it.second!!.height } +
        view.viewport.value.scroll.y

    /* ---------------- what shows ---------------- */

    fun picture(): IntArray = createBitmap(view.viewWidth, view.viewHeight)
        .also { view.drawScreen(Canvas(it), Rect(0, 0, it.width, it.height)) }.pixels()

    /** How many dark pixels there are in [rows] and [columns]. */
    fun dark(rows: IntRange, columns: IntRange = 0 until view.viewWidth, below: Int = DARK): Int =
        picture().let { picture -> rows.sumOf { y -> columns.count { x -> picture[y * view.viewWidth + x].blue < below } } }

    fun darkIn(area: Rect, below: Int = DARK): Int {
        val inView = Rect(area)
        if (!inView.intersect(0, 0, view.viewWidth, view.viewHeight)) return 0
        return dark(inView.top until inView.bottom, inView.left until inView.right, below)
    }

    /** Whether ink shows at ([x], [y]) on the screen, or next to it. */
    fun isInkAt(x: Float, y: Float): Boolean =
        darkIn(Rect(x.toInt() - 2, y.toInt() - 2, x.toInt() + 3, y.toInt() + 3), DARK_FAR_OUT) > 0

    /** How many pixels with ink [page] shows, also far out, apart from its edges. */
    fun inkShownOn(page: String): Int {
        val sheet = checkNotNull(stripView).run { screenAreaOf(checkNotNull(layout[page])) }
        return darkIn(Rect(sheet.left + 3, sheet.top + 3, sheet.right - 3, sheet.bottom - 3), DARK_FAR_OUT)
    }

    /** In how many pixels [picture] differs from what shows now by more than a stroke's edge may. */
    fun differenceTo(picture: IntArray): Int = picture().let { now -> now.indices.count { colorDifference(now[it], picture[it]) > MAX_COLOR_DIFFERENCE } }

    fun checkShows(what: String, picture: IntArray) =
        assertEquals("$what: pixels that differ, ${describeView()}", 0, differenceTo(picture))

    private fun pointsThrough(at: List<Place>): List<StrokePoint> = at.zipWithNext().flatMap { [a, b] ->
        List(12) { StrokePoint(a.first + (b.first - a.first) * it / 12f, a.second + (b.second - a.second) * it / 12f, pressure = 0.5f) }
    } + at.last().let { StrokePoint(it.first.toFloat(), it.second.toFloat(), pressure = 0.5f) }

    companion object {
        val PICTURE = Color.rgb(150, 150, 150)
        private const val SLIVER = 6
    }
}
