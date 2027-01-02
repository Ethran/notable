package com.ethran.notable.testing

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.blue
import androidx.core.graphics.createBitmap
import androidx.core.graphics.green
import androidx.core.graphics.red
import androidx.test.core.app.ApplicationProvider
import com.ethran.notable.data.BackgroundFileWatcher
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.events.DefaultAppEventBus
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.EditorControlTower
import com.ethran.notable.editor.PageBackground
import com.ethran.notable.editor.PageRenderer
import com.ethran.notable.editor.PageToDraw
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.AppStrokeRenderer
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.StrokeStyleRegistry
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.notebook.StripViewport
import com.ethran.notable.editor.notebook.VerticalNotebook
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.ImageHandler
import com.ethran.notable.io.ThumbnailResult
import com.ethran.notable.io.copyBitmapToClipboard
import com.ethran.notable.io.uriToBitmap
import com.ethran.notable.ui.DefaultSnackDispatcher
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.File
import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Of 255, in one colour channel. A stroke's edge is shaded a little differently when only a part of it is drawn:
// by up to 34 when this was written.
internal const val MAX_COLOR_DIFFERENCE = 64

// The functions of renderFromFile.kt.
private const val RENDER_FROM_FILE = "com.ethran.notable.io.RenderFromFileKt"

/** Strokes and photos alike. A photo has no points. */
internal fun PageContent.rows(): List<StrokeRow> = strokes.map { it.row() } + images.map {
    StrokeRow(
        it.id, it.pageId, top = it.y.toFloat(), bottom = (it.y + it.height).toFloat(),
        left = it.x.toFloat(), right = (it.x + it.width).toFloat(), pointCount = 0,
    )
}

/** The largest difference between two colours, of 255, in one of their channels. */
internal fun colorDifference(a: Int, b: Int): Int = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

internal fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

internal fun Any.field(name: String): Field = javaClass.getDeclaredField(name).apply { isAccessible = true }

/** What the private field [name] of this object holds. */
internal fun Any.privateField(name: String): Any? = field(name).get(this)

/**
 * The editor on real pages, wired as `EditorView` does, without its toolbar, gestures and pen device. The Onyx pens
 * are drawn as a ballpoint, because not every device has their native code, and are recorded all the same.
 *
 * All but [open] and [close] runs on the main thread. Positions are on the screen, if nothing else is said.
 */
internal class TestEditor(private val width: Int = 400, private val height: Int = 600) : AutoCloseable {
    private val app = PreviewContext(ApplicationProvider.getApplicationContext())
    private val settings = GlobalAppSettings.current
    private val views = SheetPageViews(app)
    private var scope = MainScope()
    val data get() = views.data
    val snacks = DefaultSnackDispatcher()
    val viewModel = createEditorViewModelForTest(
        app, data.db, data.pageDataManager, views.leases, data.appRepository, snacks, data.pageSaver,
    )

    lateinit var view: PageView
        private set
    lateinit var history: History
        private set
    lateinit var tower: EditorControlTower
        private set
    val selection: SelectionController get() = tower.selection

    /** The time that strokes are drawn at. */
    var nowMs = 0L

    /** How often a slow pen ran for each stroke, by its id, without those of [checkPicture]. */
    val penRuns = ConcurrentHashMap<String, Int>()

    /** How often the file of a photo was read, without those of [checkPicture]. */
    val photoReads = AtomicInteger()

    private val photos = mutableListOf<File>()
    @Volatile
    private var isDrawingForCheck = false

    init {
        app.data = data
        // Now, as they are stored: the first change the editor saves would bring them in place of those a test has set.
        runBlocking { data.appRepository.kvProxy.loadAppSettings() }
    }

    suspend fun newPage(sheet: SheetSize? = null): String = views.seedPage(sheet)

    /** A file with a photo, all in [PHOTO_COLOR]. */
    fun newPhoto(width: Int, height: Int): Uri {
        val file = File.createTempFile("photo", ".png").also { photos += it }
        val photo = createBitmap(width, height).apply { eraseColor(PHOTO_COLOR) }
        file.outputStream().use { assertTrue(photo.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return Uri.fromFile(file)
    }

    /** Opens the editor on [pageId], and returns once it shows the page with its ink, or at once if [awaitsPage] isn't set. */
    suspend fun open(pageId: String, awaitsPage: Boolean = true) = onMain {
        GlobalAppSettings.updateInMemory { it.copy(scribbleToEraseEnabled = true) }
        mockkObject(OnyxStrokeRenderer)
        every { OnyxStrokeRenderer.drawStroke(any(), any(), any()) } answers {
            val stroke = secondArg<Stroke>()
            val isCounted = !isDrawingForCheck || !Looper.getMainLooper().isCurrentThread
            if (isCounted && StrokeStyleRegistry.forPen(stroke.pen)?.worthRecording == true) penRuns.merge(stroke.id, 1, Int::plus)
            AppStrokeRenderer.drawStroke(firstArg(), secondArg(), thirdArg())
        }
        every { OnyxStrokeRenderer.shapesOf(any()) } returns null
        mockkStatic(RENDER_FROM_FILE)
        every { uriToBitmap(any(), any(), any()) } answers {
            if (firstArg<Context>() === app) photoReads.incrementAndGet()
            callOriginal()
        }
        // The picture of what is copied is for other apps.
        mockkStatic(::copyBitmapToClipboard)
        every { copyBitmapToClipboard(any(), any()) } returns Unit
        compose(pageId, width, height)
        if (awaitsPage) awaitPage(pageId)
    }

    /** What the app sets up around the view model as it opens the editor on [pageId]. */
    private suspend fun compose(pageId: String, width: Int, height: Int) {
        val notebookId = data.db.pageDao().getById(pageId)?.notebookId
        view = views.create(
            pageId, width, height, onPageShown = { viewModel.onPageShown(it, notebookId) },
            onFocusMoved = { viewModel.onFocusMoved(it, notebookId) }, liftedIds = { viewModel.selectionState.liftedIds },
        )
        history = History(view, data.appEventBus).apply { clock = { nowMs } }
        tower = EditorControlTower(scope, view, history, viewModel, ClipboardStore)
        tower.registerObservers()
        viewModel.loadToolbarState(notebookId, pageId)
        isOpen = true
        scope.launch {
            var shown = pageId
            viewModel.pageRequest.filterNotNull().collect { request ->
                if (request.pageId != view.currentPageId || view.showsStrip && request.move.setsView) tower.dropSelection()
                view.changePage(request)
                // The navigation keeps the page, and the toolbar is filled for it.
                if (request.pageId != shown) viewModel.loadToolbarState(notebookId, request.pageId)
                shown = request.pageId
            }
        }
        scope.launch {
            CanvasEventBus.redrawPages.collect {
                view.redrawBackgrounds(it)
            }
        }
        ImageHandler(app, view, viewModel, selection, scope).observeImageUri()
    }

    /** Whether [open] was called, and [leave] not yet. */
    var isOpen = false
        private set

    /** Leaves the editor, as going back to the library does. */
    fun leave() {
        tower.unregisterObservers()
        tower.dropSelection()
        viewModel.onDispose(view)
        views.closed(view)
        scope.cancel()
        isOpen = false
    }

    /** Leaves the editor and opens it again on the page it was left at. */
    suspend fun reopen() {
        val pageId = view.currentPageId
        val [width, height] = view.viewWidth to view.viewHeight
        leave()
        scope = MainScope()
        compose(pageId, width, height)
        awaitPage(pageId)
    }

    /** Renders the previews of [pageIds] as they are stored. */
    suspend fun renderPreviews(pageIds: Iterable<String>) {
        for (pageId in pageIds) {
            val result = app.generator.ensureThumbnail(pageId, fullWidth = true)
            assertTrue("a preview of $pageId: $result", result == ThumbnailResult.PUBLISHED || result == ThumbnailResult.CURRENT)
        }
    }

    override fun close() {
        runBlocking { onMain { viewModel.selectionState.reset() } } // ends its fast refresh, also after a failed test
        scope.cancel()
        views.close()
        app.close()
        unmockkObject(OnyxStrokeRenderer)
        unmockkStatic(RENDER_FROM_FILE)
        unmockkStatic(::copyBitmapToClipboard)
        photos.forEach { it.delete() }
        GlobalAppSettings.updateInMemory { settings }
    }

    /** Turns to [pageId] and waits until it is shown with its content. */
    suspend fun turnTo(pageId: String) {
        viewModel.changePage(pageId)
        awaitPage(pageId)
    }

    suspend fun awaitPage(pageId: String) = await("page $pageId opens") {
        view.currentPageId == pageId && view.isTransformationAllowed && view.isPageDataLoaded
    }

    /** Gives the view another size, as a turned device does: it is drawn in that at once. */
    fun resize(width: Int, height: Int) {
        if (view.viewWidth == width && view.viewHeight == height) return
        view.updateDimensions(width, height)
    }

    /** Adds the photo in [file], as large as it is, to the middle of the view: it is selected then. */
    suspend fun insertPhoto(file: Uri) {
        CanvasEventBus.addImageByUri.value = file
        await("the photo is selected") { selection.state.selection?.content?.images?.singleOrNull()?.uri == file.toString() }
        val at = view.viewport.value.toScreen(checkNotNull(selection.state.selection).bounds)
        val beside = maxOf(abs(at.centerX() - view.viewWidth / 2), abs(at.centerY() - view.viewHeight / 2))
        assertTrue("in the middle of the view: $at, ${view.viewport.value}", beside <= 2 * view.zoom + 2)
    }

    /** Lets the main thread go on until [condition]. */
    suspend fun await(what: String, condition: () -> Boolean) =
        assertTrue(what, withContext(Dispatchers.IO) { waitForCondition(10_000, condition) })

    /** Saves what was edited, and reads the content of [pageId] as the app does after a restart. */
    suspend fun savedContent(pageId: String): PageContent {
        assertTrue("saved", data.pageSaver.saveAll() is AppResult.Success)
        val events = DefaultAppEventBus()
        val restarted = PageDataManager(data.appRepository, events, BackgroundFileWatcher(events))
        restarted.requestPageLoadJoin(pageId)
        return PageContent(restarted.getStrokes(pageId), restarted.getImages(pageId))
    }

    /**
     * The screen must show what a painter that has drawn nothing yet draws, to the pixel if [isExact]. If not, [steps]
     * tell how it came to that.
     * Lines up to [ignoredLinePx] pixels thick may differ. Known are those: a zoomed page that was scrolled can lie half a pixel
     * beside its drawing, the edge of the paper a whole one, and a photo taken off a zoomed page can leave its last two
     * columns or rows behind.
     */
    suspend fun checkPicture(ignoredLinePx: Int = 0, isExact: Boolean = false, steps: () -> String) {
        // Photos may still be read, and come with a redraw then.
        val areRead = withTimeoutOrNull(10.seconds) { while (view.preparer.isReadingImages) delay(10.milliseconds) } != null
        assertTrue("the photos are read", areRead)
        assertTrue("the page is loaded", view.isDrawable)
        // Another context, so that its reads aren't counted.
        val newPainter = ContentPainter(ContextWrapper(app))
        val [width, height] = view.viewWidth to view.viewHeight
        val pages = view.shownPages
        val photos = pages.pagesUnder(IntRect(0, 0, width, height)).flatMap { data.pageDataManager.getImages(it.pageId) }
        newPainter.readImages(pages.inCoordinatesOf(view.currentPageId, PageContent(images = photos)).images, view.zoom)

        val screen = Rect(0, 0, width, height)
        val shown = createBitmap(width, height).also { view.drawScreen(Canvas(it), screen) }.pixels()
        val newBitmap = createBitmap(width, height)
        val canvas = Canvas(newBitmap).apply { scale(view.zoom, view.zoom) }
        isDrawingForCheck = true
        try {
            assertNull("drawn", drawAnew(canvas, screen, newPainter))
        } finally {
            isDrawingForCheck = false
        }
        val drawn = newBitmap.pixels()
        if (shown.contentEquals(drawn)) return
        fun isWrong(x: Int, y: Int) = x in 0 until width && y in 0 until height &&
            colorDifference(shown[y * width + x], drawn[y * width + x]) > (if (isExact) 0 else MAX_COLOR_DIFFERENCE)

        // Whether it is in a block of wrong pixels larger than that on both sides.
        fun isThick(x: Int, y: Int) = (-ignoredLinePx..0).any { left ->
            (-ignoredLinePx..0).any { top ->
                (0..ignoredLinePx).all { dx -> (0..ignoredLinePx).all { dy -> isWrong(x + left + dx, y + top + dy) } }
            }
        }
        val wrong = shown.indices.filter { isWrong(it % width, it / width) && isThick(it % width, it / width) }
        if (wrong.isEmpty()) return
        val [x, y] = wrong.map { it % width } to wrong.map { it / width }
        val largest = wrong.maxOf { colorDifference(shown[it], drawn[it]) }
        val files = listOf("shown" to shown, "drawn" to drawn).map { [name, pixels] -> save(name, pixels, width, height) }
        fail(
            "${wrong.size} pixels differ from a new drawing, by up to $largest, x ${x.min()}..${x.max()}, y ${y.min()}..${y.max()}, " +
                "${view.viewport.value}, after ${steps()}\n$files"
        )
    }

    /** Draws what the view shows, with [painter]. Returns what went wrong, or null. */
    private fun drawAnew(canvas: Canvas, screen: Rect, painter: ContentPainter): DomainError? {
        val [page, viewport] = view.openPage to view.viewport.value
        val vertical = view.privateField("vertical") as VerticalNotebook
        val strip = vertical.strip?.run { StripViewport(layout, placedPage(page.pageId), viewport, IntSize(screen.width(), screen.height())) }
        if (strip == null) {
            val toDraw = PageToDraw(
                page, viewport, IntSize(screen.width(), screen.height()), strip = null,
                GlobalAppSettings.current.writeBesideSheet, selection.state.liftedIds,
            )
            return PageRenderer(view.pageDataManager, painter, PageBackground(app, view.pageDataManager)).draw(canvas, screen, toDraw)
        }
        val renderer = checkNotNull(vertical.privateField("renderer"))
        val kept = renderer.privateField("contentPainter")
        renderer.field("contentPainter").set(renderer, painter)
        try {
            return vertical.draw(canvas, strip, screen)
        } finally {
            renderer.field("contentPainter").set(renderer, kept)
        }
    }

    private fun save(name: String, pixels: IntArray, width: Int, height: Int): File = File(app.baseContext.cacheDir, "editor-$name.png").also { file ->
        val picture = createBitmap(width, height).apply { setPixels(pixels, 0, width, 0, 0, width, height) }
        file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** [at] in page coordinates. */
    fun path(vararg at: Pair<Int, Int>): List<SimplePointF> = at.map { [x, y] ->
        val [scroll, zoom] = view.viewport.value
        Offset(x / zoom + scroll.x, y / zoom + scroll.y).let { SimplePointF(it.x, it.y) }
    }

    /** [at] as the eraser and the lasso take it, on the screen. */
    fun track(vararg at: Pair<Int, Int>): List<SimplePointF> = at.map { [x, y] -> SimplePointF(x.toFloat(), y.toFloat()) }

    /** What the pen reports on its way through [at], in page coordinates. */
    fun points(vararg at: Pair<Int, Int>): List<StrokePoint> = path(*at).zipWithNext().flatMap { [a, b] ->
        List(31) { StrokePoint(a.x + (b.x - a.x) * it / 30, a.y + (b.y - a.y) * it / 30, pressure = 0.5f) }
    }

    companion object {
        val PHOTO_COLOR = Color.rgb(250, 180, 60)
    }
}
