package com.ethran.notable.editor

import android.content.Context
import android.graphics.Matrix
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.A5_SHEET
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.pinchAndSettle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * A [PageView] applying this device's fit for its orientation: when a page opens, when the fit is
 * chosen, after a resize, and in whether the view is off its fit. The zoom each fit gives is
 * [fitZoomFor]'s, tested on the JVM.
 */
@RunWith(AndroidJUnit4::class)
class FitModeViewportTests {

    private lateinit var views: SheetPageViews
    private lateinit var settings: AppSettings
    private val screen = SCREEN_WIDTH to SCREEN_HEIGHT

    @Before
    fun setUp() {
        // A portrait screen, so a discrete pinch out snaps to 1200 / 1600 = 0.75.
        SCREEN_WIDTH = 1200
        SCREEN_HEIGHT = 1600
        settings = GlobalAppSettings.current
        views = SheetPageViews(ApplicationProvider.getApplicationContext<Context>())
    }

    @After
    fun tearDown() {
        views.close()
        GlobalAppSettings.updateInMemory { settings }
        SCREEN_WIDTH = screen.first
        SCREEN_HEIGHT = screen.second
    }

    private fun useFits(portrait: FitMode, landscape: FitMode = FitMode.REAL) =
        GlobalAppSettings.updateInMemory {
            settings.copy(fitPortrait = portrait, fitLandscape = landscape)
        }

    /** Chooses [fit] as the fit button does: saved for the view's orientation, then applied. */
    private suspend fun choose(page: PageView, fit: FitMode) {
        GlobalAppSettings.updateInMemory { it.withFit(page.isLandscape, fit) }
        onMain { page.refit(page.currentShowing) }
    }

    private suspend fun open(sheet: SheetSize?, viewWidth: Int, viewHeight: Int): PageView =
        views.open(views.seedPage(sheet), viewWidth, viewHeight)

    private fun fitted(viewWidth: Int, sheet: SheetSize) = viewWidth / sheet.width.toFloat()

    @Test(timeout = 60_000)
    fun aPageOpensAtItsFit_andChoosingAnotherAppliesIt() = runBlocking {
        useFits(portrait = FitMode.FIT_TO_WIDTH)
        val viewWidth = (A5_SHEET.width * 1.5f).toInt()
        val viewHeight = (viewWidth * 1.4f).toInt()
        val page = open(A5_SHEET, viewWidth, viewHeight)
        assertEquals(PageViewport(zoom = fitted(viewWidth, A5_SHEET)), page.viewport.value)
        assertEquals(FitMode.FIT_TO_WIDTH, page.viewFit.first().fit)

        // At its own size the sheet is smaller than the view both ways, so it is centred both ways.
        choose(page, FitMode.REAL)
        val centred = Offset(-(viewWidth - A5_SHEET.width) / 2f, -(viewHeight - A5_SHEET.height) / 2f)
        assertEquals(PageViewport(centred), page.viewport.value)
        assertEquals(FitMode.REAL, page.viewFit.first().fit)
    }

    /**
     * A resize applies the fit of the view's new orientation, to the viewport and to the screen
     * canvas, which is what scales the drawing.
     */
    @Test(timeout = 60_000)
    fun aResize_appliesTheNewOrientationsFit_onTheCanvasToo() = runBlocking {
        useFits(portrait = FitMode.FIT_TO_WIDTH, landscape = FitMode.REAL)
        val portraitWidth = (A5_SHEET.width * 1.5f).toInt()
        val page = open(A5_SHEET, portraitWidth, (portraitWidth * 1.4f).toInt())

        onMain { page.updateDimensions(A5_SHEET.width * 2, (A5_SHEET.width * 0.8f).toInt()) }
        assertEquals(FitMode.REAL, page.viewFit.first().fit)
        assertEquals(1f, page.zoom, 0.001f)

        val backWidth = (A5_SHEET.width * 1.2f).toInt()
        onMain { page.updateDimensions(backWidth, (backWidth * 1.6f).toInt()) }
        assertEquals(fitted(backWidth, A5_SHEET), page.zoom, 0.001f)
        @Suppress("DEPRECATION") // Canvas.getMatrix() is the only public way to read the transform.
        val values = FloatArray(9).also { page.windowedCanvas.matrix.getValues(it) }
        assertEquals("the canvas draws at the fitted zoom", page.zoom, values[Matrix.MSCALE_X], 0.001f)
    }

    /**
     * A page left before a resize is fitted for its own sheet when it comes back, not given the zoom
     * the shown page's sheet got at the new size.
     */
    @Test(timeout = 60_000)
    fun aPageLeftBeforeAResize_isFittedForItsOwnSheet() = runBlocking {
        useFits(portrait = FitMode.FIT_TO_WIDTH)
        val viewWidth = A5_SHEET.width
        val page = open(A6_SHEET, viewWidth, viewWidth * 2)
        val narrowPageId = page.currentPageId
        val widerPageId = views.seedPage(A5_SHEET)
        views.show(page, widerPageId)
        views.show(page, narrowPageId)

        val newWidth = (viewWidth * 1.2f).toInt()
        onMain { page.updateDimensions(newWidth, newWidth * 2) }
        views.show(page, widerPageId)
        assertEquals(fitted(newWidth, A5_SHEET), page.zoom, 0.001f)
    }

    /** Under Fit to width, a pinch away offers the reset, and the reset goes back to the fit. */
    @Test(timeout = 60_000)
    fun reset_returnsToTheFit() = runBlocking<Unit> {
        useFits(portrait = FitMode.FIT_TO_WIDTH)
        val viewWidth = (A5_SHEET.width * 1.5f).toInt()
        val page = open(A5_SHEET, viewWidth, (viewWidth * 1.4f).toInt())
        assertEquals(false, page.viewFit.first().isOffFit)

        onMain { page.pinchAndSettle(page.currentShowing, 0.75f) }
        assertEquals(true, page.viewFit.first().isOffFit)

        onMain { page.resetView(page.currentShowing) }
        assertEquals(fitted(viewWidth, A5_SHEET), page.zoom, 0.001f)
        assertEquals(false, page.viewFit.first().isOffFit)
    }

    /** A pan away from the framed sheet, at the fit's zoom, offers the reset too, and the reset frames it again. */
    @Test(timeout = 60_000)
    fun aPanAwayFromTheFramedSheet_offersTheReset() = runBlocking<Unit> {
        useFits(portrait = FitMode.FIT_TO_WIDTH)
        val viewWidth = (A5_SHEET.width * 1.5f).toInt()
        val page = open(A5_SHEET, viewWidth, (viewWidth * 1.4f).toInt())
        val framed = page.viewport.value
        assertEquals(false, page.viewFit.first().isOffFit)

        onMain { page.moveViewBy(page.currentShowing, Offset(200f, 0f)) }
        assertEquals("panned at the fit's zoom", framed.zoom, page.zoom, 0f)
        assertEquals(true, page.viewFit.first().isOffFit)

        onMain { page.resetView(page.currentShowing) }
        assertEquals(framed, page.viewport.value)
        assertEquals(false, page.viewFit.first().isOffFit)
    }

    /**
     * Whether the view is off its fit depends on the view's size too: a resize that leaves the
     * viewport as it was can still bring it to the fit. Watched the whole time, as the toolbar does.
     */
    @Test(timeout = 60_000)
    fun aResizeThatKeepsTheViewport_updatesWhetherTheViewIsOffItsFit() = runBlocking<Unit> {
        useFits(portrait = FitMode.REAL)
        val page = open(SheetSize(1000, 2000), viewWidth = 1000, viewHeight = 1500)
        val watcher = CoroutineScope(Dispatchers.Default)
        val isOffFit = page.viewFit.map { it.isOffFit }.stateIn(watcher, SharingStarted.Eagerly, null)
        try {
            // Panned 100 px sideways off a sheet as wide as the view: off the fit.
            onMain { page.moveViewBy(page.currentShowing, Offset(100f, 0f)) }
            withTimeout(2.seconds) { isOffFit.first { it == true } }

            // 100 px narrower, the sheet framed there is at the same scroll.
            onMain { page.updateDimensions(900, 1500) }
            assertEquals(PageViewport(Offset(100f, 0f)), page.viewport.value)
            withTimeout(2.seconds) { isOffFit.first { it == false } }
        } finally {
            watcher.cancel()
        }
    }

    /**
     * Choosing a fit whose zoom the page already shows leaves the viewport as it is, and the reset
     * has to go all the same. Watched the whole time, as the toolbar watches it, so a fresh read
     * can't hide a stale value.
     */
    @Test(timeout = 60_000)
    fun theReset_followsAFitChangeThatKeepsTheViewport() = runBlocking<Unit> {
        useFits(portrait = FitMode.REAL)
        // Fitted to the width, this sheet is drawn at 900 / 1200 = 0.75.
        val page = open(SheetSize(1200, 1600), viewWidth = 900, viewHeight = 1200)
        val watcher = CoroutineScope(Dispatchers.Default)
        val isOffFit = page.viewFit.map { it.isOffFit }.stateIn(watcher, SharingStarted.Eagerly, null)
        try {
            // About the origin, so the view stays framed: at 0.75 it spans the sheet exactly.
            onMain { page.pinchAndSettle(page.currentShowing, 0.75f) }
            assertEquals(PageViewport(zoom = 0.75f), page.viewport.value)
            withTimeout(2.seconds) { isOffFit.first { it == true } }

            val before = page.viewport.value
            choose(page, FitMode.FIT_TO_WIDTH)
            assertEquals(before, page.viewport.value)
            withTimeout(2.seconds) { isOffFit.first { it == false } }
        } finally {
            watcher.cancel()
        }
    }

    /**
     * The fit's zoom depends on the shown page's sheet too: switching to a page whose fit is the
     * viewport already shown leaves both the viewport and the fit as they were, and the reset has
     * to go all the same.
     */
    @Test(timeout = 60_000)
    fun theReset_followsAPageSwitchThatKeepsTheViewport() = runBlocking<Unit> {
        useFits(portrait = FitMode.FIT_TO_WIDTH)
        // Fitted at 900 / 1200 = 0.75; a pinch in about the origin, settled, snaps it to 1 at (0, 0).
        val page = open(SheetSize(1200, 1600), viewWidth = 900, viewHeight = 1200)
        val watcher = CoroutineScope(Dispatchers.Default)
        val isOffFit = page.viewFit.map { it.isOffFit }.stateIn(watcher, SharingStarted.Eagerly, null)
        try {
            onMain {
                // Settled as a pinch ends: 0.975 snaps to 1.
                page.settleTransform(page.currentShowing, listOf(ScreenTransform(scaleFactor = 1.3f)), Offset.Zero)
            }
            assertEquals(PageViewport(), page.viewport.value)
            withTimeout(2.seconds) { isOffFit.first { it == true } }

            // A sheet as wide as the view: fitted, it is shown at 1 at (0, 0) too.
            views.show(page, views.seedPage(SheetSize(900, 1200)))
            assertEquals(PageViewport(), page.viewport.value)
            withTimeout(2.seconds) { isOffFit.first { it == false } }
        } finally {
            watcher.cancel()
        }
    }
}
