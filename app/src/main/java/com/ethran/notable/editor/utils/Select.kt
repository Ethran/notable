package com.ethran.notable.editor.utils

import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.data.model.SimplePointF
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.drawImage
import com.ethran.notable.editor.drawing.StrokeRenderers
import com.ethran.notable.editor.state.PlacementMode
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.ui.convertDpToPixel
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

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
        it.points.any { point ->
            region.contains(
                point.x.toInt(),
                (point.y - bounds.top).toInt()
            )
        }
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


// allows selection of all images and strokes in given rectangle
fun selectImagesAndStrokes(
    scope: CoroutineScope,
    page: PageView,
    viewModel: EditorViewModel,
    imagesToSelect: List<Image>,
    strokesToSelect: List<Stroke>
) {
    log.v("selectImagesAndStrokes: images=${imagesToSelect.size}, strokes=${strokesToSelect.size}")
    //handle selection:
    val pageBounds = Rect()

    if (imagesToSelect.isNotEmpty())
        pageBounds.union(imageBoundsInt(imagesToSelect))
    if (strokesToSelect.isNotEmpty())
        pageBounds.union(strokeBounds(strokesToSelect))

    // padding inside the dashed selection square
    // - if there are strokes selected, add some padding;
    // - for image-only selections, use a tight fit.
    val padding = if (strokesToSelect.isNotEmpty()) 30 else 0

    pageBounds.inset(-padding, -padding)

    // create bitmap and draw images and strokes
    val viewport = page.viewport.value
    val selectedBitmap = viewport.toScreen(pageBounds).let { boundsScreen ->
        createBitmap(boundsScreen.width(), boundsScreen.height())
    }
    val selectedCanvas = Canvas(selectedBitmap)
    selectedCanvas.scale(viewport.zoom, viewport.zoom)

    imagesToSelect.forEach {
        drawImage(
            page.context,
            selectedCanvas,
            it,
            -pageBounds.takeTopLeftCornel().toOffset()
        )
    }
    strokesToSelect.forEach {
        StrokeRenderers.current.drawStroke(
            selectedCanvas,
            it,
            -pageBounds.takeTopLeftCornel().toOffset()
        )
    }
    val startOffset = IntOffset(pageBounds.left, pageBounds.top) - viewport.scroll.toIntOffset()

    viewModel.selectionState.selectedImages = imagesToSelect
    viewModel.selectionState.selectedStrokes = strokesToSelect
    // Pre-edit originals for the undo baseline (see SelectionState.initialSelected*). Captured
    // before any resize mutates selectedImages/Strokes, so undo of a resize restores the size.
    viewModel.selectionState.initialSelectedImages = imagesToSelect
    viewModel.selectionState.initialSelectedStrokes = strokesToSelect
    viewModel.selectionState.selectedBitmap = selectedBitmap
    viewModel.selectionState.selectionRect = pageBounds
    viewModel.selectionState.liftedZone = Rect(pageBounds)
    viewModel.selectionState.selectionStartOffset = startOffset
    viewModel.selectionState.selectionDisplaceOffset = IntOffset(0, 0)
    viewModel.selectionState.placementMode = PlacementMode.Move
    viewModel.selectionState.holdRefresh()
    page.drawAreaPageCoordinates(
        pageBounds,
        ignoredImageIds = imagesToSelect.map { it.id },
        ignoredStrokeIds = strokesToSelect.map { it.id })

    scope.launch {
        CanvasEventBus.refreshUi.emit(Unit)
    }
}


/**
 * Selects a single image (and deselects all strokes) on the page.
 */
fun selectImage(
    scope: CoroutineScope,
    page: PageView,
    viewModel: EditorViewModel,
    imageToSelect: Image
) {
    selectImagesAndStrokes(
        scope = scope,
        page = page,
        viewModel = viewModel,
        imagesToSelect = listOf(imageToSelect),
        strokesToSelect = emptyList()
    )
}


/** Written by GPT:
 * Handles selection of strokes and areas on a page, enabling either lasso selection or
 * page-cut-based selection for further manipulation or operations.
 *
 * This function performs the following steps:
 *
 * 1. **Page Cut Selection**:
 *    - Identifies if the selection points cross the left or right edge of the page (`Page cut` case).
 *    - Determines the direction of the cut and creates a complete selection area spanning the page.
 *    - For the first page cut, it registers the cut coordinates.
 *    - For the second page cut, it orders the cuts, divides the strokes into sections based on these cuts,
 *      and assigns the strokes in the middle section to `selectedStrokes`.
 *
 * 2. **Lasso Selection**:
 *    - For non-page-cut cases, it performs lasso selection using the provided points.
 *    - Creates a `Path` from the selection points and identifies strokes within this lasso area.
 *    - Computes the bounding box (`pageBounds`) for the selected strokes and expands it with padding.
 *    - Maps the page-relative bounds to the canvas coordinate space.
 *    - Renders the selected strokes onto a new bitmap using the calculated bounds.
 *    - Updates the editor's selection state with:
 *      - The selected strokes.
 *      - The created bitmap and its position on the canvas.
 *      - The selection rectangle and displacement offset.
 *      - Enabling the "Move" placement mode for manipulation.
 *    - Optionally, redraws the affected area without the selected strokes.
 *
 * 3. **UI Refresh**:
 *    - Notifies the UI to refresh and disables the drawing mode.
 *
 * @param scope The `CoroutineScope` used to perform asynchronous operations, such as UI refresh.
 * @param page The `PageView` object representing the current page, including its strokes and dimensions.
 * @param points A list of `SimplePointF` objects defining the user's selection path in page coordinates.
 * points is in page coordinates
 */
fun handleSelect(
    scope: CoroutineScope,
    page: PageView,
    viewModel: EditorViewModel,
    points: List<SimplePointF>
) {
    val state = viewModel.selectionState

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
            selectBetweenPageCuts(scope, page, state, firstCut, secondCut)
        }
    } else {
        // lasso selection

        // recreate the lasso selection
        val selectionPath = pointsToPath(points)
        selectionPath.close()

        // get the selected strokes and images
        val selectedStrokes = selectStrokesInLasso(page.strokes, points, viewModel.toolbarState.value.lassoMode)
        val selectedImages = selectImagesFromPath(page.images, selectionPath)

        if (selectedStrokes.isEmpty() && selectedImages.isEmpty()) return

        selectImagesAndStrokes(
            scope = scope,
            page = page,
            viewModel = viewModel,
            imagesToSelect = selectedImages,
            strokesToSelect = selectedStrokes
        )

        // TODO collocate with control tower ?
    }
}

/**
 * Selects every stroke between [firstCut] and [secondCut], loading all tiles first so strokes
 * between two cuts scrolled far apart are included.
 */
internal fun selectBetweenPageCuts(
    scope: CoroutineScope,
    page: PageView,
    state: SelectionState,
    firstCut: List<SimplePointF>,
    secondCut: List<SimplePointF>,
): Job {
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
        if (state.firstPageCut === firstCut && state.secondPageCut === secondCut) {
            state.selectedStrokes = middle
        }
    }
}


/**
 * handles selection, and decide if we should exit the animation mode
 */
fun selectContentInRectangle(
    page: PageView,
    coroutineScope: CoroutineScope,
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
            selectImagesAndStrokes(
                scope = coroutineScope,
                page = page,
                viewModel = viewModel,
                imagesToSelect = imagesToSelect,
                strokesToSelect = strokesToSelect
            )
        } else {
            viewModel.selectionState.releaseRefresh()
            viewModel.snackDispatcher.showOrUpdateSnack(
                SnackConf(
                    text = "There isn't anything.",
                    duration = 3000,
                )
            )
        }
    } else {
        viewModel.selectionState.releaseRefresh()
        viewModel.snackDispatcher.showOrUpdateSnack( // Show or update!!
            SnackConf(
                text = "Page is empty!",
                duration = 3000,
            )
        )
    }
}