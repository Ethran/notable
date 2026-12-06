package com.ethran.notable.editor.utils

import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import androidx.compose.ui.unit.IntOffset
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
import com.ethran.notable.ui.SnackConf
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

//TODO: clean up this code, there is a lot of duplication


enum class SelectPointPosition {
    LEFT,
    RIGHT,
    CENTER
}

/** Which strokes the lasso selects: any it touches, or only those mostly inside it. */
enum class LassoMode { TOUCH, INSIDE }

private val log = ShipBook.getLogger("Select")

private const val LASSO_SELECT_THRESHOLD = 0.5f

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

/** Strokes with at least [LASSO_SELECT_THRESHOLD] of their length inside [lasso]. */
fun selectStrokesInLasso(strokes: List<Stroke>, lasso: List<SimplePointF>): List<Stroke> {
    val bounds = calculateBoundingBox(lasso) { Pair(it.x, it.y) }
    val index = Lasso(lasso)
    return strokes.filter {
        RectF.intersects(strokeBounds(it), bounds) &&
                insideFraction(splitByLasso(it.points, index)) >= LASSO_SELECT_THRESHOLD
    }
}

/**
 * Selects the strokes mostly below [line] and the images wholly below it, [line]'s ends carried
 * sideways across the page. Page coordinates. Returns whether anything was selected.
 */
fun selectBelow(
    scope: CoroutineScope, page: PageView, viewModel: EditorViewModel, line: List<SimplePointF>
): Boolean {
    if (line.size < 2) return false
    val content = Rect()
    if (page.strokes.isNotEmpty()) content.union(strokeBounds(page.strokes))
    if (page.images.isNotEmpty()) content.union(imageBoundsInt(page.images))
    val area = areaBelow(line, content.left.toFloat(), content.right.toFloat(), content.bottom.toFloat())
    val strokes = selectStrokesInLasso(page.strokes, area)
    val index = Lasso(area)
    val images = page.images.filter { image ->
        imagePoints(image).all { index.encloses(it.x.toFloat(), it.y.toFloat()) }
    }
    if (strokes.isEmpty() && images.isEmpty()) return false
    selectImagesAndStrokes(scope, page, viewModel, images, strokes)
    return true
}

/** The area under [line], its ends carried sideways past [left] and [right], down past [bottom]. */
internal fun areaBelow(
    line: List<SimplePointF>, left: Float, right: Float, bottom: Float
): List<SimplePointF> {
    val path = if (line.first().x <= line.last().x) line else line.reversed()
    val l = min(left, path.minOf { it.x }) - 1f
    val r = max(right, path.maxOf { it.x }) + 1f
    val b = max(bottom, path.maxOf { it.y }) + 1f
    return listOf(SimplePointF(l, path.first().y)) + path +
            listOf(SimplePointF(r, path.last().y), SimplePointF(r, b), SimplePointF(l, b))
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


/**
 * The part of [bounds] to draw in the selection's preview: what can come into view by moving it a
 * screen or less from [visible], or else its first screens. A long page would not fit a bitmap.
 */
private fun previewBounds(bounds: Rect, visible: Rect): Rect {
    val near = Rect(
        max(bounds.left, visible.left - visible.width()),
        max(bounds.top, visible.top - visible.height()),
        min(bounds.right, visible.right + visible.width()),
        min(bounds.bottom, visible.bottom + visible.height()),
    )
    if (near.width() > 0 && near.height() > 0) return near
    return Rect(
        bounds.left,
        bounds.top,
        min(bounds.right, bounds.left + 3 * visible.width()),
        min(bounds.bottom, bounds.top + 3 * visible.height()),
    )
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
    val visible = viewport.toPage(Rect(0, 0, page.viewWidth, page.viewHeight))
    val previewBounds = previewBounds(pageBounds, visible)
    val selectedBitmap = viewport.toScreen(previewBounds).let { boundsScreen ->
        createBitmap(boundsScreen.width(), boundsScreen.height())
    }
    val selectedCanvas = Canvas(selectedBitmap)
    selectedCanvas.scale(viewport.zoom, viewport.zoom)

    imagesToSelect.forEach {
        drawImage(
            page.context,
            selectedCanvas,
            it,
            -previewBounds.takeTopLeftCornel().toOffset()
        )
    }
    strokesToSelect.forEach {
        StrokeRenderers.current.drawStroke(
            selectedCanvas,
            it,
            -previewBounds.takeTopLeftCornel().toOffset()
        )
    }
    val startOffset = IntOffset(previewBounds.left, previewBounds.top) - viewport.scroll.toIntOffset()

    viewModel.selectionState.selectedImages = imagesToSelect
    viewModel.selectionState.selectedStrokes = strokesToSelect
    // Pre-edit originals for the undo baseline (see SelectionState.initialSelected*). Captured
    // before any resize mutates selectedImages/Strokes, so undo of a resize restores the size.
    viewModel.selectionState.initialSelectedImages = imagesToSelect
    viewModel.selectionState.initialSelectedStrokes = strokesToSelect
    viewModel.selectionState.selectedBitmap = selectedBitmap
    viewModel.selectionState.selectionRect = pageBounds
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
            if (completePoints[0].y > state.firstPageCut!![0].y) state.secondPageCut =
                completePoints
            else {
                state.secondPageCut = state.firstPageCut
                state.firstPageCut = completePoints
            }
            // let's get stroke selection from that
            val (_, after) = divideStrokesFromCut(page.strokes, state.firstPageCut!!)
            val (middle, _) = divideStrokesFromCut(after, state.secondPageCut!!)
            state.selectedStrokes = middle
        }
    } else {
        // lasso selection

        // recreate the lasso selection
        val selectionPath = pointsToPath(points)
        selectionPath.close()

        // get the selected strokes and images
        val selectedStrokes = when (viewModel.toolbarState.value.lassoMode) {
            LassoMode.TOUCH -> selectStrokesFromPath(page.strokes, selectionPath)
            LassoMode.INSIDE -> selectStrokesInLasso(page.strokes, points)
        }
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
    val strokesToSelect =
        page.pageDataManager.getStrokesInRectangle(inPageCoordinates, page.currentPageId)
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