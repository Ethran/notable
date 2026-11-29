package com.ethran.notable.editor

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.SheetLayout
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.drawing.MARGIN_COLOR
import com.ethran.notable.testing.A5_SHEET
import com.ethran.notable.testing.A6_SHEET
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.moveViewBy
import com.ethran.notable.testing.onMain
import com.ethran.notable.testing.pinchAndSettle
import com.ethran.notable.testing.testStroke
import com.ethran.notable.utils.AppResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.roundToInt

/**
 * A [PageView] on pages with a sheet: every scroll and zoom step goes through the sheet's fit, the
 * screen bitmap follows it, and the scroll it settles on is the one saved. Where a viewport may be
 * is [SheetLayout]'s, tested on the JVM; these tests check the view applies it.
 */
@RunWith(AndroidJUnit4::class)
class SheetViewportTest {

    private lateinit var views: SheetPageViews
    private val screen = SCREEN_WIDTH to SCREEN_HEIGHT

    @Before
    fun setUp() {
        // A portrait screen, so a discrete pinch out snaps to 1200 / 1600 = 0.75.
        SCREEN_WIDTH = 1200
        SCREEN_HEIGHT = 1600
        views = SheetPageViews(ApplicationProvider.getApplicationContext<Context>())
    }

    @After
    fun tearDown() {
        views.close()
        SCREEN_WIDTH = screen.first
        SCREEN_HEIGHT = screen.second
    }

    private suspend fun open(sheet: SheetSize?, viewWidth: Int, viewHeight: Int): PageView =
        views.open(views.seedPage(sheet), viewWidth, viewHeight)

    @Test(timeout = 60_000)
    fun aDrag_stopsHalfAViewPastTheSheetEdge() = runBlocking {
        val sheetWidth = A5_SHEET.width
        val viewWidth = sheetWidth / 2
        val page = open(A5_SHEET, viewWidth, viewHeight = 400)
        onMain { page.moveViewBy(page.currentPageId, Offset(sheetWidth * 2f, 30f)) }
        assertEquals(PageViewport(Offset(sheetWidth - viewWidth / 2f, 30f)), page.viewport.value)
    }

    @Test(timeout = 60_000)
    fun aDrag_onAnEndlessSheet_goesOnDownPastItsHeight() = runBlocking {
        val page = open(ENDLESS_A5, viewWidth = A5_SHEET.width, viewHeight = 400)
        val down = A5_SHEET.height * 5f
        onMain { page.moveViewBy(page.currentPageId, Offset(0f, down)) }
        assertEquals(down, page.scroll.y, 0.01f)
        assertEquals("the sheet reaches the bottom of the view", 400, page.sheetArea.bottom)
    }

    /**
     * A pinch's preview scales the screen it started from: what it leaves uncovered must be filled
     * (an unfilled pixel shows as black). The page point under the fingers stays under them, on a
     * narrow sheet too, where the scroll is negative.
     */
    @Test(timeout = 60_000)
    fun aPinchOnANarrowSheet_keepsThePointUnderTheFingers_andTheScreenWhole() = runBlocking {
        val sheetWidth = A6_SHEET.width.toFloat()
        val viewWidth = (sheetWidth * 2f).toInt()
        val viewHeight = (viewWidth * 0.6f).toInt()
        val page = open(A6_SHEET, viewWidth, viewHeight)
        // Off-centre, as fingers rarely pinch around the middle of the screen.
        val pivot = Offset(viewWidth * 0.7f, viewHeight * 0.4f)
        for ((factor, zoom) in listOf(0.75f to 0.75f, 4f / 3f to 1f)) {
            val underFingers = page.scroll + pivot / page.zoom
            val sample = ScreenTransform(scaleFactor = factor, zoomPivotPx = pivot)
            onMain { page.previewTransform(page.currentPageId, listOf(sample)) }
            assertEquals(zoom, page.zoom, 0.001f)
            assertEquals("x under the fingers at $zoom", underFingers.x, (page.scroll + pivot / zoom).x, 0.01f)
            assertEquals("y under the fingers at $zoom", underFingers.y, (page.scroll + pivot / zoom).y, 0.01f)
            assertEveryScreenPixelDrawn(page, "at zoom $zoom")
        }
    }

    /** Every redraw paints its area opaque, so a pixel that is not opaque was never drawn. */
    private fun assertEveryScreenPixelDrawn(page: PageView, situation: String) {
        val bitmap = page.windowedBitmap
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            val x = row.indexOfFirst { Color.alpha(it) != 255 }
            assertTrue("screen pixel ($x, $y) was never drawn $situation", x < 0)
        }
    }

    /**
     * A resize drops the zoom, fits the sheet in the new width, and saves
     * the scroll it fits: the record says where the sheet sits now, not where it sat before.
     */
    @Test(timeout = 60_000)
    fun aResize_dropsTheZoom_andSavesTheScrollItFits() = runBlocking {
        val sheetWidth = A5_SHEET.width.toFloat()
        val page = open(A5_SHEET, viewWidth = (sheetWidth / 2f).toInt(), viewHeight = 400)
        onMain { page.moveViewBy(page.currentPageId, Offset(sheetWidth * 2f, 60f)) }
        onMain { page.pinchAndSettle(page.currentPageId, 0.75f) }
        assertTrue("the page is zoomed", page.zoom != 1f)

        val newWidth = (sheetWidth * 2f).toInt()
        onMain { page.updateDimensions(newWidth, 600) }

        val centred = -(newWidth - sheetWidth) / 2f
        assertEquals(PageViewport(Offset(centred, page.scroll.y)), page.viewport.value)
        assertEquals(AppResult.Success(Unit), views.data.pageSaver.saveAll())
        assertEquals(centred.roundToInt(), views.data.db.pageDao().getById(page.currentPageId)!!.positionX)
    }

    /** A page left before a resize comes back unzoomed and fitted to the new width too. */
    @Test(timeout = 60_000)
    fun aPageLeftBeforeAResize_comesBackUnzoomed() = runBlocking {
        val sheetWidth = A6_SHEET.width.toFloat()
        val page = open(A6_SHEET, viewWidth = (sheetWidth * 2f).toInt(), viewHeight = 700)
        val firstPageId = page.currentPageId
        val otherPageId = views.seedPage(A6_SHEET)
        views.show(page, otherPageId)
        onMain { page.pinchAndSettle(otherPageId, 0.75f) }
        assertTrue("the other page is zoomed", page.zoom != 1f)
        views.show(page, firstPageId)

        val newWidth = (sheetWidth * 1.2f).toInt()
        onMain { page.updateDimensions(newWidth, 900) }
        views.show(page, otherPageId)
        assertEquals(1f, page.zoom, 0.001f)
        assertEquals(-(newWidth - sheetWidth) / 2f, page.scroll.x, 0.01f)
    }

    /**
     * Page content shows on the sheet only. A stroke beside, above or below a sheet, moved there or
     * written on another device, is kept in the page but not drawn over the strips.
     */
    @Test(timeout = 60_000)
    fun aStrokeOffTheSheet_isNotDrawnOverTheStrips() = runBlocking {
        val sheet = A6_SHEET
        val pageId = views.seedPage(sheet)
        views.data.db.strokeDao().create(
            listOf(
                testStroke(pageId, x = 100f, y = 100f),
                testStroke(pageId, x = sheet.width + 50f, y = 100f),
                testStroke(pageId, x = 100f, y = sheet.height + 50f),
                testStroke(pageId, x = 100f, y = -50f),
            ),
        )
        // Wider and taller than the sheet, so there are strips on every side of it.
        val viewWidth = sheet.width * 2
        val viewHeight = sheet.height + 150
        val page = views.open(pageId, viewWidth, viewHeight)
        onMain { page.drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight)) }

        // At zoom 1 the sheet is centred at its own size.
        val left = (viewWidth - sheet.width) / 2
        val right = left + sheet.width
        val top = (viewHeight - sheet.height) / 2
        val bottom = top + sheet.height
        assertTrue("the stroke on the sheet is drawn", inkIn(page, Rect(left, top, right, bottom)))
        assertFalse("the one beside it is not", inkIn(page, Rect(right + 3, 0, viewWidth, viewHeight)))
        assertFalse("the one above it is not", inkIn(page, Rect(0, 0, viewWidth, top - 3)))
        assertFalse("the one below it is not", inkIn(page, Rect(0, bottom + 3, viewWidth, viewHeight)))
        assertTrue("the sheet's left edge shows", edgeAt(page, left, (top + bottom) / 2))
    }

    @Test(timeout = 60_000)
    fun aStrokeBelowAnEndlessSheetsHeight_isOnTheSheet_pastAPageBreak() = runBlocking {
        val sheet = ENDLESS_A6
        val pageId = views.seedPage(sheet)
        views.data.db.strokeDao().create(listOf(testStroke(pageId, x = 100f, y = sheet.height + 50f)))
        val viewWidth = sheet.width * 2
        val viewHeight = sheet.height + 150
        val page = views.open(pageId, viewWidth, viewHeight)
        onMain { page.drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight)) }

        val left = (viewWidth - sheet.width) / 2
        val right = left + sheet.width
        assertTrue("the stroke below the height is drawn", inkIn(page, Rect(left, sheet.height + 3, right, viewHeight)))
        val breakRow = pixels(page, Rect(left + 200, sheet.height, right - 5, sheet.height + 1))
        // The line is dashed: most of the row, not all, is red.
        val red = breakRow.count { Color.red(it) > 200 && Color.green(it) < 100 }
        assertTrue("a page break crosses the sheet at its height ($red of ${breakRow.size} red)", red > breakRow.size / 2)
    }

    /**
     * Writing beside the sheet, a stroke beside, above or below it is drawn over the strips, and the
     * strips keep their dots: the page's background stays on the sheet.
     */
    @Test(timeout = 60_000)
    fun writingBesideTheSheet_aStrokeOffTheSheet_isDrawnOverTheStrips() = runBlocking {
        val sheet = A6_SHEET
        val pageId = views.seedPage(sheet)
        views.data.db.strokeDao().create(
            listOf(
                testStroke(pageId, x = sheet.width + 50f, y = 100f),
                testStroke(pageId, x = 100f, y = sheet.height + 50f),
                testStroke(pageId, x = 100f, y = -50f),
            ),
        )
        val viewWidth = sheet.width * 2
        val viewHeight = sheet.height + 150
        writingBesideTheSheet {
            val page = views.open(pageId, viewWidth, viewHeight)
            onMain { page.drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight)) }

            val left = (viewWidth - sheet.width) / 2
            val right = left + sheet.width
            val top = (viewHeight - sheet.height) / 2
            val bottom = top + sheet.height
            assertTrue("the stroke beside it is drawn", inkIn(page, Rect(right + 3, 0, viewWidth, viewHeight)))
            assertTrue("the one above it", inkIn(page, Rect(0, 0, viewWidth, top - 3)))
            assertTrue("the one below it", inkIn(page, Rect(0, bottom + 3, viewWidth, viewHeight)))
            assertTrue("the strip left of the sheet keeps its dots", dotsIn(page, Rect(0, 0, left - 3, viewHeight)))
            assertTrue("the sheet's left edge shows", edgeAt(page, left, (top + bottom) / 2))
        }
    }

    /**
     * Writing beside the sheet, a redraw of a part of the sheet leaves the ink on the strip next to
     * it: the sheet's edge line is drawn within the redrawn part only, not over a stroke across it.
     */
    @Test(timeout = 60_000)
    fun writingBesideTheSheet_aRedrawOnTheSheet_keepsTheInkAcrossItsEdge() = runBlocking {
        val sheet = A6_SHEET
        val pageId = views.seedPage(sheet)
        // From 20 pixels left of the sheet to 20 pixels on it.
        views.data.db.strokeDao().create(listOf(testStroke(pageId, x = -20f, y = 100f)))
        val viewWidth = sheet.width * 2
        val viewHeight = sheet.height + 150
        writingBesideTheSheet {
            val page = views.open(pageId, viewWidth, viewHeight)
            onMain { page.drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight)) }
            val left = (viewWidth - sheet.width) / 2
            val top = (viewHeight - sheet.height) / 2
            val edge = Rect(left - 2, top, left, top + sheet.height)
            val before = pixels(page, edge)
            assertTrue("the stroke covers the edge line", before.any { it != MARGIN_COLOR })

            onMain { page.drawAreaScreenCoordinates(Rect(left, top, left + 30, top + sheet.height)) }

            assertArrayEquals("the edge beside the redrawn part", before, pixels(page, edge))
        }
    }

    /** Writing beside the sheet, the pen works on the whole view, strips included. */
    @Test(timeout = 60_000)
    fun writingBesideTheSheet_thePenWorksOnTheWholeView() = runBlocking {
        val viewWidth = A6_SHEET.width * 2
        val viewHeight = A6_SHEET.height + 150
        val page = open(A6_SHEET, viewWidth, viewHeight)
        assertEquals(page.sheetArea, page.penArea)
        writingBesideTheSheet {
            assertEquals(IntRect(0, 0, viewWidth, viewHeight), page.penArea)
        }
    }

    /**
     * Turning to a page with another sheet, or none, at an equal viewport moves the sheet's area all
     * the same: the pen follows it, so it must not stay held to the old sheet.
     */
    @Test(timeout = 60_000)
    fun thePenArea_followsAPageTurn_atAnEqualViewport() = runBlocking<Unit> {
        // A short sheet panned to (0, 0), then an infinite page, which opens at (0, 0) too.
        val viewWidth = A6_SHEET.width * 2
        val viewHeight = A6_SHEET.height + 150
        val page = open(A6_SHEET, viewWidth, viewHeight)
        val watcher = CoroutineScope(Dispatchers.Default)
        val area = page.penAreas.stateIn(watcher, SharingStarted.Eagerly, null)
        try {
            onMain { page.moveViewBy(page.currentPageId, -page.scroll) }
            assertEquals(PageViewport(), page.viewport.value)
            views.show(page, views.seedPage(null))
            assertEquals(PageViewport(), page.viewport.value)
            withTimeout(2_000) { area.first { it == IntRect(0, 0, viewWidth, viewHeight) } }
        } finally {
            watcher.cancel()
        }
    }

    /**
     * The strips are fixed to the screen: after a scroll or a pinch, which move the screen bitmap,
     * they look as a full redraw at the same viewport draws them.
     */
    @Test(timeout = 60_000)
    fun theStrips_stayPut_throughAScrollAndAPinch() = runBlocking {
        val viewWidth = A6_SHEET.width * 2
        val page = open(A6_SHEET, viewWidth, 700)
        assertScrollAndPinchLookAsARedraw(page, viewWidth, 700)
    }

    /**
     * Writing beside the sheet, a stroke on a strip moves with the page through a scroll and a pinch,
     * while the dots stay put: the screen looks as a full redraw at the same viewport draws it.
     */
    @Test(timeout = 60_000)
    fun writingBesideTheSheet_theStripsAndTheirStrokes_lookRight_afterAScrollAndAPinch() = runBlocking {
        val viewWidth = A6_SHEET.width * 2
        val pageId = views.seedPage(A6_SHEET)
        // In the strip left of the sheet, which at zoom 1 is half the sheet wide.
        views.data.db.strokeDao().create(listOf(testStroke(pageId, x = -150f, y = 200f)))
        withSettings({ it.copy(writeBesideSheet = true) }) {
            val page = views.open(pageId, viewWidth, 700)
            onMain { page.drawAreaScreenCoordinates(Rect(0, 0, viewWidth, 700)) }
            assertTrue("the stroke shows on the strip", inkIn(page, Rect(0, 0, page.sheetArea.left - 3, 700)))
            assertScrollAndPinchLookAsARedraw(page, viewWidth, 700)
        }
    }

    /** After a scroll, then a pinch, the screen off the sheet looks as a full redraw at that viewport draws it. */
    private suspend fun assertScrollAndPinchLookAsARedraw(page: PageView, viewWidth: Int, viewHeight: Int) {
        val steps = listOf<suspend () -> Unit>(
            { page.moveViewBy(page.currentPageId, Offset(0f, 4f)) },
            { page.pinchAndSettle(page.currentPageId, 0.75f, Offset(viewWidth / 2f, viewHeight / 2f)) },
        )
        for (step in steps) {
            onMain { step() }
            val moved = offSheet(page)
            onMain { page.drawAreaScreenCoordinates(Rect(0, 0, viewWidth, viewHeight)) }
            assertArrayEquals("at zoom ${page.zoom}", offSheet(page), moved)
        }
    }

    private suspend fun writingBesideTheSheet(block: suspend () -> Unit) =
        withSettings({ it.copy(writeBesideSheet = true) }, block)

    private suspend fun withSettings(change: (AppSettings) -> AppSettings, block: suspend () -> Unit) {
        val previous = GlobalAppSettings.current
        GlobalAppSettings.updateInMemory(change)
        try {
            block()
        } finally {
            GlobalAppSettings.updateInMemory { previous }
        }
    }

    /** Whether [page]'s screen shows the sheet's edge line, two pixels wide, just left of x [sheetLeft] at [y]. */
    private fun edgeAt(page: PageView, sheetLeft: Int, y: Int): Boolean =
        listOf(sheetLeft - 2, sheetLeft - 1).all { page.windowedBitmap.getPixel(it, y) == MARGIN_COLOR }

    /**
     * Whether [page]'s screen shows the strips' grey dots in [area]: a pixel of an even grey in the
     * range an anti-aliased dot (120 at its darkest) has.
     */
    private fun dotsIn(page: PageView, area: Rect): Boolean {
        val bitmap = page.windowedBitmap
        val row = IntArray(area.width())
        return (area.top until area.bottom).any { y ->
            bitmap.getPixels(row, 0, row.size, area.left, y, row.size, 1)
            row.any { Color.red(it) in 80..200 && Color.red(it) == Color.blue(it) }
        }
    }

    private companion object {
        val ENDLESS_A5 = A5_SHEET.copy(layout = SheetLayout.ENDLESS)
        val ENDLESS_A6 = A6_SHEET.copy(layout = SheetLayout.ENDLESS)
    }

    /** The pixels of [page]'s screen off the sheet: its left strip and the strips above and below, short of the edge lines. */
    private fun offSheet(page: PageView): IntArray {
        val area = page.sheetArea
        val bitmap = page.windowedBitmap
        val regions = listOf(
            Rect(0, 0, area.left - 2, bitmap.height),
            Rect(area.left, 0, area.right, area.top - 2),
            Rect(area.left, area.bottom + 2, area.right, bitmap.height),
        ).filter { it.width() > 0 && it.height() > 0 }
        return regions.flatMap { r ->
            IntArray(r.width() * r.height()).also { bitmap.getPixels(it, 0, r.width(), r.left, r.top, r.width(), r.height()) }.toList()
        }.toIntArray()
    }

    /** [page]'s screen in [area], row by row. */
    private fun pixels(page: PageView, area: Rect): IntArray = IntArray(area.width() * area.height()).also {
        page.windowedBitmap.getPixels(it, 0, area.width(), area.left, area.top, area.width(), area.height())
    }

    /** Whether [page]'s screen has dark ink (not the strips' grey dots) in [area]. */
    private fun inkIn(page: PageView, area: Rect): Boolean {
        val bitmap = page.windowedBitmap
        val row = IntArray(area.width())
        return (area.top until area.bottom).any { y ->
            bitmap.getPixels(row, 0, row.size, area.left, y, row.size, 1)
            row.any { Color.red(it) < 60 && Color.green(it) < 60 && Color.blue(it) < 60 }
        }
    }
}
