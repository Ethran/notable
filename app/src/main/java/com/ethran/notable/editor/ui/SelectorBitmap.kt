package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.R
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.editor.SelectionAction
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.drawing.StrokeScaleBounds
import com.ethran.notable.editor.drawing.strokeScaleBounds
import com.ethran.notable.editor.ui.toolbar.ToolbarButton
import com.ethran.notable.editor.utils.SELECTION_MARGIN
import com.ethran.notable.editor.utils.sizeAt
import compose.icons.FeatherIcons
import compose.icons.feathericons.Clipboard
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Scissors
import compose.icons.feathericons.Share2
import kotlin.math.abs
import kotlin.math.roundToInt

// Matches the lasso's firmware dashed line.
val strokeStyle = Stroke(
    width = 2f,
    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f)
)

// The box's corner handles: the square drawn is also the area that takes the touch, so a press
// anywhere else on the box moves it.
private val HANDLE_SIZE = 14.dp

// How far a handle drag may scale the selection.
private const val MIN_SCALE = 0.1f
private const val MAX_SCALE = 10f
private const val MIN_SCALE_CHANGE = 0.01f

private enum class Corner(val right: Boolean, val bottom: Boolean) {
    TopLeft(false, false), TopRight(true, false), BottomLeft(false, true), BottomRight(true, true)
}

private fun IntRect.corner(corner: Corner) = Offset(
    (if (corner.right) right else left).toFloat(),
    (if (corner.bottom) bottom else top).toFloat(),
)

private fun Modifier.centredOn(point: Offset, side: Dp) = this
    .offset { (point - Offset(side.toPx() / 2, side.toPx() / 2)).round() }
    .size(side)

/** The open selection, if any, over its page, with its buttons. */
@Composable
fun SelectedBitmap(controller: SelectionController) {
    val selection = controller.state.selection ?: return
    val page = controller.page
    // Read whenever the view moves: the selection lies on the page, and scrolls and zooms with it.
    val viewport by page.viewport.collectAsStateWithLifecycle()
    val onPage = selection.movedBounds
    val onScreen = viewport.toScreen(onPage)
    // Not onScreen's size: that is rounded with its place, so it would change by a pixel during a drag.
    val box = IntRect(IntOffset(onScreen.left, onScreen.top), onPage.sizeAt(viewport.zoom))
    val scaleBounds = remember(selection.strokes, selection.scaleAnchor) {
        if (selection.isScalable) {
            strokeScaleBounds(
                strokes = selection.strokes,
                anchorX = selection.scaleAnchor.x,
                anchorY = selection.scaleAnchor.y,
                margin = SELECTION_MARGIN,
            )
        } else {
            null
        }
    }
    val dispX = selection.displacement.x.toFloat()
    val dispY = selection.displacement.y.toFloat()
    val scrollX = viewport.scroll.x
    val scrollY = viewport.scroll.y
    val zoom = viewport.zoom
    val anchorScreenX = (selection.scaleAnchor.x + dispX - scrollX) * zoom
    val anchorScreenY = (selection.scaleAnchor.y + dispY - scrollY) * zoom
    var isScaling by remember(selection) { mutableStateOf(false) }
    val scaleFactor = remember(selection) { mutableFloatStateOf(1f) }

    Box(Modifier.fillMaxSize()) {
        SelectionBox(
            box = box,
            view = IntRect(0, 0, page.viewWidth, page.viewHeight),
            picture = selection.picture.asImageBitmap(),
            scaleBounds = scaleBounds,
            scaleFactorProvider = { scaleFactor.floatValue },
            anchorScreenX = anchorScreenX,
            anchorScreenY = anchorScreenY,
            dispX = dispX,
            dispY = dispY,
            scrollX = scrollX,
            scrollY = scrollY,
            zoom = zoom,
            onAction = controller::onAction,
        )
        if (scaleBounds != null) {
            SelectionHandles(
                box = box,
                scaleBounds = scaleBounds,
                scaleFactorProvider = { scaleFactor.floatValue },
                anchorScreenX = anchorScreenX,
                anchorScreenY = anchorScreenY,
                dispX = dispX,
                dispY = dispY,
                scrollX = scrollX,
                scrollY = scrollY,
                zoom = zoom,
                onScalingChange = { isScaling = it },
                onFactorChange = { scaleFactor.floatValue = it },
                onScale = { controller.onAction(SelectionAction.Scale(it)) },
            )
        }
        if (!isScaling) {
            SelectionButtons(box = box, isResizable = selection.isResizable, onAction = controller::onAction)
        }
    }
}

/**
 * The selection's [picture] in [box], dashed around the edge. A drag moves it and a double tap makes a copy. A tap puts
 * it down only if [box] fills the [view], which leaves no room for a tap beside it. Both are in screen pixels.
 */
@Composable
private fun SelectionBox(
    box: IntRect,
    view: IntRect,
    picture: ImageBitmap,
    scaleBounds: StrokeScaleBounds?,
    scaleFactorProvider: () -> Float,
    anchorScreenX: Float,
    anchorScreenY: Float,
    dispX: Float,
    dispY: Float,
    scrollX: Float,
    scrollY: Float,
    zoom: Float,
    onAction: (SelectionAction) -> Unit,
) {
    // Only the part on the screen is laid out: Compose can't lay out a box as large as a zoomed page.
    val visible = box.intersect(view)
    if (visible.isEmpty) return
    val density = LocalDensity.current
    val visibleSize = with(density) { DpSize(visible.width.toDp(), visible.height.toDp()) }
    // The view without a button's width at each edge, where the toolbar may be.
    val middle = view.deflate(with(density) { BUTTON_SIZE.dp.roundToPx() })
    val fillsView = box.intersect(middle) == middle

    Spacer(
        modifier = Modifier
            .offset { visible.topLeft }
            .size(visibleSize)
            .semantics { contentDescription = "Selection bitmap" }
            .drawBehind {
                val factor = scaleFactorProvider()
                val corner = box.topLeft - visible.topLeft
                if (factor == 1f || scaleBounds == null) {
                    drawRect(Color.Gray, corner.toOffset(), box.size.toSize(), style = strokeStyle)
                    drawImage(picture, dstOffset = corner, dstSize = box.size)
                } else {
                    // While a handle is dragged, preview the scale; letting go redraws the strokes.
                    // Only the picture is scaled: the dashed border keeps its stroke at the scaled size.
                    val pivotX = anchorScreenX - visible.left
                    val pivotY = anchorScreenY - visible.top
                    withTransform({ scale(factor, factor, Offset(pivotX, pivotY)) }) {
                        drawImage(picture, dstOffset = corner, dstSize = box.size)
                    }
                    // Pen-aware scaled bounds so textured-pen borders match the committed box on release.
                    val pLeft = (scaleBounds.leftAt(factor) + dispX - scrollX) * zoom - visible.left
                    val pTop = (scaleBounds.topAt(factor) + dispY - scrollY) * zoom - visible.top
                    val pRight = (scaleBounds.rightAt(factor) + dispX - scrollX) * zoom - visible.left
                    val pBottom = (scaleBounds.bottomAt(factor) + dispY - scrollY) * zoom - visible.top
                    drawRect(
                        Color.Gray,
                        topLeft = Offset(pLeft, pTop),
                        size = Size(pRight - pLeft, pBottom - pTop),
                        style = strokeStyle,
                    )
                }
            }
            .pointerInput(onAction) {
                detectDragGestures(onDragStart = { onAction(SelectionAction.StartDrag) }) { change, dragAmount ->
                    change.consume()
                    onAction(SelectionAction.Drag(dragAmount))
                }
            }
            .combinedClickable(
                indication = null, interactionSource = remember { MutableInteractionSource() },
                onClick = { if (fillsView) onAction(SelectionAction.PutDown) },
                onDoubleClick = { onAction(SelectionAction.Duplicate) }
            )
    )
}

/** Corner handles that drag-scale a stroke selection about its preserved scale anchor. */
@Composable
private fun SelectionHandles(
    box: IntRect,
    scaleBounds: StrokeScaleBounds,
    scaleFactorProvider: () -> Float,
    anchorScreenX: Float,
    anchorScreenY: Float,
    dispX: Float,
    dispY: Float,
    scrollX: Float,
    scrollY: Float,
    zoom: Float,
    onScalingChange: (Boolean) -> Unit,
    onFactorChange: (Float) -> Unit,
    onScale: (Float) -> Unit,
) {
    // The touch areas stay at the box's corners for the whole drag (a moving target would
    // turn the finger's motion into its own); the squares drawn follow the preview.
    Corner.entries.forEach { corner ->
        Box(
            Modifier
                .centredOn(box.corner(corner), HANDLE_SIZE)
                .pointerInput(corner, box, scaleBounds, anchorScreenX, anchorScreenY, zoom) {
                    val cornerX = if (corner.right) box.right.toFloat() else box.left.toFloat()
                    val cornerY = if (corner.bottom) box.bottom.toFloat() else box.top.toFloat()
                    // Linear rate of corner displacement per unit of scale factor, in screen pixels.
                    val linX = (
                        if (corner.right) scaleBounds.rightAt(2f) - scaleBounds.rightAt(1f)
                        else scaleBounds.leftAt(2f) - scaleBounds.leftAt(1f)
                    ) * zoom
                    val linY = (
                        if (corner.bottom) scaleBounds.bottomAt(2f) - scaleBounds.bottomAt(1f)
                        else scaleBounds.topAt(2f) - scaleBounds.topAt(1f)
                    ) * zoom
                    val linSquared = linX * linX + linY * linY
                    // Constant offset (selection margin + non-scaling textured shade) in screen pixels.
                    val constX = (cornerX - anchorScreenX) - linX
                    val constY = (cornerY - anchorScreenY) - linY
                    var pointerX = 0f
                    var pointerY = 0f
                    var lastFactor = 1f
                    detectDragGestures(
                        onDragStart = {
                            pointerX = cornerX
                            pointerY = cornerY
                            lastFactor = 1f
                            onScalingChange(true)
                            onFactorChange(1f)
                        },
                        onDragEnd = {
                            onScalingChange(false)
                            onFactorChange(1f)
                            if (abs(lastFactor - 1f) > MIN_SCALE_CHANGE) onScale(lastFactor)
                        },
                        onDragCancel = {
                            onScalingChange(false)
                            onFactorChange(1f)
                        },
                    ) { change, dragAmount ->
                        change.consume()
                        pointerX += dragAmount.x
                        pointerY += dragAmount.y
                        // Project reach along the corner's linear scaling direction so the
                        // box's corner (including fixed margin and shade) stays under the finger.
                        if (linSquared < 1f) return@detectDragGestures
                        val reachX = (pointerX - anchorScreenX) - constX
                        val reachY = (pointerY - anchorScreenY) - constY
                        val factor = ((reachX * linX + reachY * linY) / linSquared)
                            .coerceIn(MIN_SCALE, MAX_SCALE)
                        lastFactor = factor
                        onFactorChange(factor)
                    }
                }
        )
        Box(
            Modifier
                .offset {
                    val factor = scaleFactorProvider()
                    val half = HANDLE_SIZE.toPx() / 2f
                    val x = if (factor == 1f) {
                        if (corner.right) box.right.toFloat() else box.left.toFloat()
                    } else {
                        val pageX = if (corner.right) scaleBounds.rightAt(factor) else scaleBounds.leftAt(factor)
                        (pageX + dispX - scrollX) * zoom
                    }
                    val y = if (factor == 1f) {
                        if (corner.bottom) box.bottom.toFloat() else box.top.toFloat()
                    } else {
                        val pageY = if (corner.bottom) scaleBounds.bottomAt(factor) else scaleBounds.topAt(factor)
                        (pageY + dispY - scrollY) * zoom
                    }
                    IntOffset((x - half).roundToInt(), (y - half).roundToInt())
                }
                .size(HANDLE_SIZE)
                .background(Color.Black)
                .border(2.dp, Color.White)
        )
    }
}

/** The buttons over the selection shown in [box] (screen pixels). */
@Composable
private fun SelectionButtons(box: IntRect, isResizable: Boolean, onAction: (SelectionAction) -> Unit) {
    val buttonCount = if (isResizable) 7 else 5
    val toolbarPadding = 4

    // TODO: I think the toolbar is still not in the center.
    val x = box.width / 2 - buttonCount * (BUTTON_SIZE + 5 * toolbarPadding)
    Row(
        modifier = Modifier
            .offset { box.topLeft + IntOffset(x, -100) }
            .background(Color.White.copy(alpha = 0.8f))
            .padding(toolbarPadding.dp)
            .height(BUTTON_SIZE.dp)
    ) {
        val size = Modifier.height(BUTTON_SIZE.dp)
        ToolbarButton(
            vectorIcon = FeatherIcons.Share2,
            isSelected = false,
            onSelect = { onAction(SelectionAction.Share) },
            modifier = size
        )
        ToolbarButton(
            iconId = R.drawable.delete,
            isSelected = false,
            onSelect = { onAction(SelectionAction.Delete) },
            modifier = size
        )
        if (isResizable) {
            ToolbarButton(
                iconId = R.drawable.plus,
                isSelected = false,
                onSelect = { onAction(SelectionAction.Resize(percent = 10)) },
                modifier = size
            )
            ToolbarButton(
                iconId = R.drawable.minus,
                isSelected = false,
                onSelect = { onAction(SelectionAction.Resize(percent = -10)) },
                modifier = size
            )
        }
        ToolbarButton(
            vectorIcon = FeatherIcons.Scissors,
            isSelected = false,
            onSelect = { onAction(SelectionAction.Cut) },
            modifier = size
        )
        ToolbarButton(
            vectorIcon = FeatherIcons.Clipboard,
            isSelected = false,
            onSelect = { onAction(SelectionAction.Copy) },
            modifier = size
        )
        ToolbarButton(
            vectorIcon = FeatherIcons.Copy,
            isSelected = false,
            onSelect = { onAction(SelectionAction.Duplicate) },
            modifier = size
        )
    }
}
