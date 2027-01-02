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
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.AppStrokeRenderer
import com.ethran.notable.editor.drawing.ContentPainter
import com.ethran.notable.editor.drawing.StrokeStyleRegistry
import com.ethran.notable.editor.drawing.onyx.OnyxStrokeRenderer
import com.ethran.notable.editor.state.ClipboardStore
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.utils.ImageHandler
import com.ethran.notable.io.copyBitmapToClipboard
import com.ethran.notable.io.uriToBitmap
import com.ethran.notable.utils.AppResult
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private const val WIDTH = 400
private const val HEIGHT = 600

// Of 255, in one colour channel. A stroke's edge is shaded a little differently when only a part of it is drawn:
// by up to 34 when this was written.
private const val MAX_COLOR_DIFFERENCE = 64

// The functions of renderFromFile.kt.
private const val RENDER_FROM_FILE = "com.ethran.notable.io.RenderFromFileKt"

/** Strokes and photos alike. A photo has no points. */
internal fun PageContent.rows(): List<StrokeRow> = strokes.map { it.row() } + images.map {
    StrokeRow(
        it.id, it.pageId, top = it.y.toFloat(), bottom = (it.y + it.height).toFloat(),
        left = it.x.toFloat(), right = (it.x + it.width).toFloat(), pointCount = 0,
    )
}

/**
 * The editor on real pages, wired as `EditorView` does, without its toolbar, gestures and pen device. The Onyx pens
 * are drawn as a ballpoint, because not every device has their native code, and are recorded all the same.
 *
 * All but [open] and [close] runs on the main thread. Positions are on the screen, if nothing else is said.
 */
internal class TestEditor : AutoCloseable {
    private val app = ApplicationProvider.getApplicationContext<Context>()
    private val settings = GlobalAppSettings.current
    private val views = SheetPageViews(app)
    private val scope = MainScope()
    val data get() = views.data
    val pagesLeft: List<String> get() = views.left
    val viewModel = createEditorViewModelForTest(app, data.db, data.pageDataManager)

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

    /** How often a slow pen ran on the main thread, without those of [checkPicture]. */
    val penRunsOnMainThread = AtomicInteger()

    /** How often the file of a photo was read, without those of [checkPicture]. */
    val photoReads = AtomicInteger()

    private val photos = mutableListOf<File>()
    private var redrawCount = 0
    @Volatile
    private var isDrawingForCheck = false

    suspend fun newPage(sheet: SheetSize? = null): String = views.seedPage(sheet)

    /** A file with a photo, all in [PHOTO_COLOR]. */
    fun newPhoto(width: Int, height: Int): Uri {
        val file = File.createTempFile("photo", ".png").also { photos += it }
        val photo = createBitmap(width, height).apply { eraseColor(PHOTO_COLOR) }
        file.outputStream().use { assertTrue(photo.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return Uri.fromFile(file)
    }

    /** A view of [pageId] that tells the view model what it shows. Not on the main thread. */
    fun newView(pageId: String): PageView {
        // Of what the view model does for a new page. The rest stores it as the last one opened, and loads the settings again.
        val closeSelection: (String, Boolean) -> Unit = { page, inStrip ->
            if (inStrip) viewModel.onPageShown(page, notebookId = null, inStrip = true) else viewModel.selectionState.reset()
        }
        return views.open(pageId, WIDTH, HEIGHT, closeSelection,
            onFocusMoved = { page, shown -> val _ = viewModel.onFocusMoved(page, notebookId = null, shown) },
        ) {
            viewModel.selectionState.liftedIds
        }
    }

    /** Opens the editor on [pageId]. Not on the main thread: that has to show the page meanwhile. */
    suspend fun open(pageId: String) {
        GlobalAppSettings.updateInMemory { it.copy(scribbleToEraseEnabled = true) }
        mockkObject(OnyxStrokeRenderer)
        every { OnyxStrokeRenderer.drawStroke(any(), any(), any()) } answers {
            val stroke = secondArg<Stroke>()
            val isCounted = !isDrawingForCheck || !Looper.getMainLooper().isCurrentThread
            if (isCounted && StrokeStyleRegistry.forPen(stroke.pen)?.worthRecording == true) {
                penRuns.merge(stroke.id, 1, Int::plus)
                if (Looper.getMainLooper().isCurrentThread) penRunsOnMainThread.incrementAndGet()
            }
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
        view = newView(pageId)
        history = History(view, data.appEventBus).apply { clock = { nowMs } }
        tower = EditorControlTower(scope, view, history, viewModel, ClipboardStore)
        tower.registerObservers()
        scope.launch {
            viewModel.pageRequest.filterNotNull().collect { request ->
                if (request.pageId != view.currentPageId) tower.dropSelection()
                view.changePage(request)
            }
        }
        scope.launch {
            CanvasEventBus.redrawPages.collect { pageIds ->
                val _ = view.redrawPages(pageIds)
                redrawCount++
            }
        }
        ImageHandler(app, view, viewModel, selection, scope).observeImageUri()
    }

    override fun close() {
        runBlocking { onMain { viewModel.selectionState.reset() } } // ends its fast refresh, also after a failed test
        scope.cancel()
        views.close()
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

    /** Gives the view another size, as a turned device does. */
    fun resize(width: Int, height: Int) = view.updateDimensions(width, height)

    /** Adds the photo in [file], as large as it is, to the middle of the view: it is selected then. */
    suspend fun insertPhoto(file: Uri) {
        CanvasEventBus.addImageByUri.value = file
        await("the photo is selected") { selection.state.selection?.content?.images?.singleOrNull()?.uri == file.toString() }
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
     * The screen must show what a painter that has drawn nothing yet draws. If not, [steps] tell how it came to that.
     * Lines up to [ignoredLinePx] pixels thick may differ. Known are those: a zoomed page that was scrolled can lie half a pixel
     * beside its drawing, the edge of the paper a whole one, and a photo taken off a zoomed page can leave its last two
     * columns or rows behind.
     */
    suspend fun checkPicture(ignoredLinePx: Int = 0, steps: () -> String) {
        // Photos may still be read, and come with a redraw then.
        val areRead = withTimeoutOrNull(10.seconds) { while (view.preparer.isReadingImages) delay(10.milliseconds) } != null
        assertTrue("the photos are read", areRead)
        assertTrue("the page is loaded", view.isPageDataLoaded)
        // Another context, so that its reads aren't counted.
        val newPainter = ContentPainter(ContextWrapper(app))
        val toDraw = view.pageToDraw(view.viewport.value)
        newPainter.readImages(toDraw.pages.flatMap { data.pageDataManager.getImages(it.page.pageId) }, view.zoom)

        val [width, height] = view.viewWidth to view.viewHeight
        val screen = Rect(0, 0, width, height)
        val shown = createBitmap(width, height).also { view.drawScreen(Canvas(it), screen) }.pixels()
        val newBitmap = createBitmap(width, height)
        val background = PageBackground(app, view.pageDataManager)
        isDrawingForCheck = true
        try {
            val error = PageRenderer(view.pageDataManager, newPainter, background).draw(
                Canvas(newBitmap).apply { scale(view.zoom, view.zoom) },
                screen,
                toDraw,
            )
            assertNull("drawn", error)
        } finally {
            isDrawingForCheck = false
        }
        val drawn = newBitmap.pixels()
        if (shown.contentEquals(drawn)) return
        fun isWrong(x: Int, y: Int) = x in 0 until width && y in 0 until height &&
            colorDifference(shown[y * width + x], drawn[y * width + x]) > MAX_COLOR_DIFFERENCE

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

    private fun Bitmap.pixels() = IntArray(width * height).also { getPixels(it, 0, width, 0, 0, width, height) }

    private fun colorDifference(a: Int, b: Int) = maxOf(abs(a.red - b.red), abs(a.green - b.green), abs(a.blue - b.blue))

    private fun save(name: String, pixels: IntArray, width: Int, height: Int): File = File(app.cacheDir, "editor-$name.png").also { file ->
        val picture = createBitmap(width, height).apply { setPixels(pixels, 0, width, 0, 0, width, height) }
        file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    /** A pen's track through [at]. */
    fun track(vararg at: Pair<Int, Int>): List<SimplePointF> = at.map { [x, y] -> SimplePointF(x.toFloat(), y.toFloat()) }

    /** [at] in page coordinates. */
    fun path(vararg at: Pair<Int, Int>): List<SimplePointF> = at.map { [x, y] ->
        val [scroll, zoom] = view.viewport.value
        Offset(x / zoom + scroll.x, y / zoom + scroll.y).let { SimplePointF(it.x, it.y) }
    }

    /** What the pen reports on its way through [at], in page coordinates. */
    fun points(vararg at: Pair<Int, Int>): List<StrokePoint> = path(*at).zipWithNext().flatMap { [a, b] ->
        List(31) { StrokePoint(a.x + (b.x - a.x) * it / 30, a.y + (b.y - a.y) * it / 30, pressure = 0.5f) }
    }

    companion object {
        val PHOTO_COLOR = Color.rgb(250, 180, 60)
    }
}
