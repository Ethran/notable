package com.ethran.notable.editor.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.graphics.toComposeIntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.drawing.inkBounds
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.convertDpToPixel
import io.shipbook.shipbooksdk.ShipBook
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

//TODO: clean up this code, there is a lot of duplication


enum class SelectPointPosition {
    LEFT,
    RIGHT,
    CENTER
}

/** Which strokes the lasso selects: any it touches, or only those mostly inside it. */
enum class LassoMode { TOUCH, INSIDE }

private val log = ShipBook.getLogger("Select")

// A selection smaller than this on both sides (a hold without a real drag) picks strokes by their
// bounding box, so pressing on a word or inside a circle selects it.
private val SELECT_BY_BOUNDS_MAX_SIZE = 20.dp

// A line that begins and ends this near to the two sides of a page, on the screen, is a page cut.
private const val CUT_MARGIN_PX = 50f

fun selectStrokesFromPath(strokes: List<Stroke>, path: Path): List<Stroke> {
    val bounds = RectF()
    path.computeBounds(bounds, true)

    //region is only 16 bit, so we need to move our region
    val translatedPath = Path(path)
    translatedPath.offset(0f, -bounds.top)
    val region = pathToRegion(translatedPath)

    return strokes.filter {
        strokeBounds(it).intersect(bounds)
    }.filter {
        it.points.anyCoordinateMatches { x, y -> region.contains(x.toInt(), (y - bounds.top).toInt()) }
    }
}

fun selectImagesFromPath(images: List<Image>, path: Path): List<Image> {
    val bounds = RectF()
    path.computeBounds(bounds, true)

    //region is only 16 bit, so we need to move our region
    val translatedPath = Path(path)
    translatedPath.offset(0f, -bounds.top)
    val region = pathToRegion(translatedPath)

    return images.filter {
        imageBounds(it).intersect(bounds)
    }.filter {
        // include image if all its corners are within region
        imagePoints(it).all { point -> region.contains(point.x, (point.y - bounds.top).toInt()) }
    }
}


/** Page bounds of a selection of [content], all of one page: tight around images, with room around strokes. */
fun selectionBounds(content: PageContent): Rect {
    val [strokes, images] = content
    val bounds = Rect()
    if (images.isNotEmpty()) bounds.union(imageBoundsInt(images))
    if (strokes.isNotEmpty()) {
        bounds.union(inkBounds(strokes))
        bounds.inset(-30, -30)
    }
    return bounds
}

/** How large this rectangle of the page is on a screen that shows the page at [zoom]. */
fun Rect.sizeAt(zoom: Float) = IntSize(ceil(width() * zoom).toInt(), ceil(height() * zoom).toInt())

/** The most pixels a selection's picture has: 76 MiB. Android refuses to draw a bitmap over 100 MiB. */
private const val MAX_PICTURE_PIXELS = 20_000_000f

/** The scale of a selection's picture: [zoom], or less where it would have more than [MAX_PICTURE_PIXELS]. */
fun pictureScale(pageBounds: Rect, zoom: Float): Float =
    min(zoom, sqrt(MAX_PICTURE_PIXELS / pageBounds.width() / pageBounds.height()))

/** The selection's picture: [content] drawn over [pageBounds], at [pictureScale]. Images that aren't read yet are left out. */
fun selectionBitmap(page: PageView, pageBounds: Rect, content: PageContent): Bitmap {
    val scale = pictureScale(pageBounds, page.zoom)
    val size = pageBounds.sizeAt(scale)
    val bitmap = createBitmap(size.width, size.height)
    val canvas = Canvas(bitmap)
    canvas.scale(scale, scale)
    page.contentPainter.recordMissing(content.strokes)
    page.contentPainter.draw(canvas, content, pageBounds.takeTopLeftCornel().toOffset())
    return bitmap
}

/**
 * Selects with the lasso [track], as drawn on the screen: strokes by [lassoMode], images with all corners inside. In a
 * strip it selects on every page with ink there. A line from one side of a page to the other is a page cut instead:
 * the first one stays open, and a second one selects the strokes of its page between them.
 */
fun handleSelect(
    page: PageView,
    selection: SelectionController,
    lassoMode: LassoMode,
    track: List<SimplePointF>
) {
    val state = selection.state
    val pages = page.shownPages
    // The second cut goes with the first, which is one of the page under it.
    val cutPage = state.cutPageId?.let { pages[it] } ?: pages.pageAt(trackBounds(track).center.y.toFloat())
    val points = cutPage.toPage(track)

    // The sides of the page, or of the view where the page goes on past it.
    val inView = cutPage.viewport.toPage(Rect(0, 0, page.viewWidth, page.viewHeight))
    val left = if (cutPage.sheet != null) max(0, inView.left) else inView.left
    val right = cutPage.sheet?.let { min(it.width, inView.right) } ?: inView.right
    val margin = CUT_MARGIN_PX / cutPage.viewport.zoom
    fun positionOf(point: SimplePointF) = when {
        point.x < left + margin -> SelectPointPosition.LEFT
        point.x > right - margin -> SelectPointPosition.RIGHT
        else -> SelectPointPosition.CENTER
    }
    val firstPointPosition = positionOf(points.first())
    val lastPointPosition = positionOf(points.last())

    if (firstPointPosition != SelectPointPosition.CENTER && lastPointPosition != SelectPointPosition.CENTER && firstPointPosition != lastPointPosition) {
        // Page cut situation
        val correctedPoints =
            if (firstPointPosition === SelectPointPosition.LEFT) points else points.reversed()
        // lets make this end to end, over what is out of view too
        val completePoints =
            listOf(SimplePointF(min(0, left).toFloat(), correctedPoints.first().y)) + correctedPoints + listOf(
                SimplePointF(max(right, cutPage.sheet?.width ?: 0).toFloat(), correctedPoints.last().y)
            )
        if (state.firstPageCut == null) {
            // this is the first page cut
            state.cutPageId = cutPage.pageId
            state.firstPageCut = completePoints
            log.i("Registered first cut")
        } else {
            // this is the second page cut, we can also select the strokes
            // first lets have the cuts in the right order
            if (completePoints[0].y > state.firstPageCut!![0].y) state.secondPageCut =
                completePoints
            else {
                state.secondPageCut = state.firstPageCut
                state.firstPageCut = completePoints
            }
            // let's get stroke selection from that
            val [_, after] = divideStrokesFromCut(page.pageDataManager.getStrokes(cutPage.pageId), state.firstPageCut!!)
            val [middle, _] = divideStrokesFromCut(after, state.secondPageCut!!)
            if (middle.isNotEmpty()) selection.select(PageContent(middle))
        }
    } else {
        val selected = contentInLasso(page, track, lassoMode)
        if (!selected.isEmpty) selection.select(selected)
    }
}

/** What is in the lasso [track], drawn on the screen, of every page with ink there. */
private fun contentInLasso(page: PageView, track: List<SimplePointF>, lassoMode: LassoMode): PageContent =
    page.shownPages.pagesToCheck(trackBounds(track)).map { shown ->
        val lasso = shown.toPage(track)
        val path = pointsToPath(lasso).apply { close() }
        PageContent(
            selectStrokesInLasso(page.pageDataManager.getStrokes(shown.pageId), lasso, lassoMode),
            selectImagesFromPath(page.pageDataManager.getImages(shown.pageId), path),
        )
    }.reduce(PageContent::plus)


/** Selects what is in [rectToSelect] of the screen, on every page with ink there. Says so if there is nothing. */
fun selectContentInRectangle(
    page: PageView,
    selection: SelectionController,
    viewModel: EditorViewModel,
    rectToSelect: Rect
) {
    val byBounds = maxOf(rectToSelect.width(), rectToSelect.height()) <
        convertDpToPixel(SELECT_BY_BOUNDS_MAX_SIZE, page.context)
    // Null for a page that isn't loaded.
    val found = page.shownPages.pagesToCheck(rectToSelect.toComposeIntRect()).mapNotNull { [pageId, viewport] ->
        val onPage = toPageCoordinates(rectToSelect, viewport.zoom, viewport.scroll)
        val images = page.pageDataManager.getImagesInRectangle(onPage, pageId)
        val strokes = page.pageDataManager.getStrokesInRectangle(onPage, pageId, byBounds)
        if (images == null || strokes == null) null else PageContent(strokes, images)
    }
    if (found.isNotEmpty()) {
        val selected = found.reduce(PageContent::plus)
        if (!selected.isEmpty) {
            selection.select(selected)
        } else {
            viewModel.snackDispatcher.showOrUpdateSnack(
                SnackConf(
                    text = "There isn't anything.",
                    duration = 3000,
                )
            )
        }
    } else {
        viewModel.snackDispatcher.showOrUpdateSnack( // Show or update!!
            SnackConf(
                text = "Page is empty!",
                duration = 3000,
            )
        )
    }
}