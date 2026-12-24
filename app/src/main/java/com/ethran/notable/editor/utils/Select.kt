package com.ethran.notable.editor.utils

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.drawing.drawImage
import com.ethran.notable.editor.drawing.inkBounds
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.convertDpToPixel
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.ceil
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


/** Page bounds of a selection: tight around images, with room around strokes. */
fun selectionBounds(images: List<Image>, strokes: List<Stroke>): Rect {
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

/** The selection's picture: [images] and [strokes] drawn over [pageBounds], at [pictureScale]. */
fun selectionBitmap(page: PageView, pageBounds: Rect, images: List<Image>, strokes: List<Stroke>): Bitmap {
    val scale = pictureScale(pageBounds, page.zoom)
    val size = pageBounds.sizeAt(scale)
    val bitmap = createBitmap(size.width, size.height)
    val canvas = Canvas(bitmap)
    canvas.scale(scale, scale)
    val origin = -pageBounds.takeTopLeftCornel().toOffset()
    images.forEach { drawImage(page.context, canvas, it, origin) }
    page.strokeRecorder.drawStrokes(canvas, strokes, origin)
    return bitmap
}

/**
 * Selects with the lasso [points] (page coordinates): strokes by [lassoMode], images with all corners inside. A line
 * from one side of the page to the other is a page cut instead: the first one stays open, and a second one selects the
 * strokes between them.
 */
fun handleSelect(
    page: PageView,
    selection: SelectionController,
    lassoMode: LassoMode,
    points: List<SimplePointF>
) {
    val state = selection.state

    val firstPointPosition =
        if (points.first().x < 50) SelectPointPosition.LEFT else if (points.first().x > page.viewWidth - 50) SelectPointPosition.RIGHT else SelectPointPosition.CENTER
    val lastPointPosition =
        if (points.last().x < 50) SelectPointPosition.LEFT else if (points.last().x > page.viewWidth - 50) SelectPointPosition.RIGHT else SelectPointPosition.CENTER

    if (firstPointPosition != SelectPointPosition.CENTER && lastPointPosition != SelectPointPosition.CENTER && firstPointPosition != lastPointPosition) {
        // Page cut situation
        val correctedPoints =
            if (firstPointPosition === SelectPointPosition.LEFT) points else points.reversed()
        // lets make this end to end
        val completePoints =
            listOf(SimplePointF(0f, correctedPoints.first().y)) + correctedPoints + listOf(
                SimplePointF(page.viewWidth.toFloat(), correctedPoints.last().y)
            )
        if (state.firstPageCut == null) {
            // this is the first page cut
            state.firstPageCut = completePoints
            log.i("Registered first cut")
        } else {
            // this is the second page cut, we can also select the strokes
            // first lets have the cuts in the right order
            val firstCut: List<SimplePointF>
            val secondCut: List<SimplePointF>
            if (completePoints[0].y > state.firstPageCut!![0].y) {
                firstCut = state.firstPageCut!!
                secondCut = completePoints
            } else {
                firstCut = completePoints
                secondCut = state.firstPageCut!!
            }
            val _ = selectBetweenPageCuts(page.coroutineScope, page, selection, firstCut, secondCut)
        }
    } else {
        // lasso selection

        // recreate the lasso selection
        val selectionPath = pointsToPath(points)
        selectionPath.close()

        // get the selected strokes and images
        val selectedStrokes = selectStrokesInLasso(page.strokes, points, lassoMode)
        val selectedImages = selectImagesFromPath(page.images, selectionPath)

        if (selectedStrokes.isEmpty() && selectedImages.isEmpty()) return

        selection.select(selectedImages, selectedStrokes)
    }
}

/**
 * Selects every stroke between [firstCut] and [secondCut], loading all tiles first so strokes
 * between two cuts scrolled far apart are included.
 */
internal fun selectBetweenPageCuts(
    scope: CoroutineScope,
    page: PageView,
    selection: SelectionController,
    firstCut: List<SimplePointF>,
    secondCut: List<SimplePointF>,
): Job {
    val state = selection.state
    state.firstPageCut = firstCut
    state.secondPageCut = secondCut
    val pageId = page.currentPageId
    return scope.launch(Dispatchers.Main) {
        val middle = page.pageDataManager.withWholePage(pageId) {
            if (page.currentPageId != pageId) return@withWholePage null
            val (_, after) = divideStrokesFromCut(page.strokes, firstCut)
            val (between, _) = divideStrokesFromCut(after, secondCut)
            between
        } ?: return@launch
        if (state.firstPageCut === firstCut && state.secondPageCut === secondCut && middle.isNotEmpty()) {
            selection.select(images = emptyList(), strokes = middle)
        }
    }
}


/** Selects what is in [rectToSelect], a rectangle on the screen. Says so if there is nothing. */
fun selectContentInRectangle(
    page: PageView,
    selection: SelectionController,
    viewModel: EditorViewModel,
    rectToSelect: Rect
) {
    val viewport = page.viewport.value
    val inPageCoordinates = toPageCoordinates(rectToSelect, viewport.zoom, viewport.scroll)

    val imagesToSelect =
        page.pageDataManager.getImagesInRectangle(inPageCoordinates, page.currentPageId)
    val byBounds = maxOf(rectToSelect.width(), rectToSelect.height()) <
        convertDpToPixel(SELECT_BY_BOUNDS_MAX_SIZE, page.context)
    val strokesToSelect =
        page.pageDataManager.getStrokesInRectangle(inPageCoordinates, page.currentPageId, byBounds)
    if (imagesToSelect != null && strokesToSelect != null) {
        if (imagesToSelect.isNotEmpty() || strokesToSelect.isNotEmpty()) {
            selection.select(imagesToSelect, strokesToSelect)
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