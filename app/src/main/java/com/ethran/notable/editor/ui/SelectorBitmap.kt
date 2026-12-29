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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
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
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.R
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.editor.SelectionAction
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.ui.toolbar.ToolbarButton
import com.ethran.notable.editor.utils.SELECTION_MARGIN
import com.ethran.notable.editor.utils.sizeAt
import compose.icons.FeatherIcons
import compose.icons.feathericons.Clipboard
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Scissors
import compose.icons.feathericons.Share2
import kotlin.math.abs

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

private fun IntRect.centre() = Offset((left + right) / 2f, (top + bottom) / 2f)

/**
 * A half side of the box once what it holds is scaled by [factor]: only the part inside the
 * [margin] scales, since the margin around the strokes keeps its size.
 */
private fun scaledHalf(half: Float, factor: Float, margin: Float) =
    (half - margin).coerceAtLeast(0f) * factor + margin

private fun IntRect.scaled(factor: Float, margin: Float): IntRect {
    val centre = centre()
    val halfWidth = scaledHalf(width / 2f, factor, margin)
    val halfHeight = scaledHalf(height / 2f, factor, margin)
    return Rect(
        centre.x - halfWidth, centre.y - halfHeight, centre.x + halfWidth, centre.y + halfHeight
    ).roundToIntRect()
}

private fun Modifier.centredOn(point: Offset, side: Dp) = this
    .offset { (point - Offset(side.toPx() / 2, side.toPx() / 2)).round() }
    .size(side)

private data class HandleDrag(val corner: Corner, val factor: Float)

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
    // The margin around the strokes inside the box, on screen: it does not scale with them.
    val margin = SELECTION_MARGIN * viewport.zoom
    var handleDrag by remember { mutableStateOf<HandleDrag?>(null) }

    Box(Modifier.fillMaxSize()) {
        SelectionBox(
            box = box,
            view = IntRect(0, 0, page.viewWidth, page.viewHeight),
            picture = selection.picture.asImageBitmap(),
            scaleFactor = handleDrag?.factor ?: 1f,
            margin = margin,
            onAction = controller::onAction,
        )
        if (selection.isScalable) {
            SelectionHandles(
                box = box,
                margin = margin,
                shown = handleDrag?.let { box.scaled(it.factor, margin) } ?: box,
                onDragChange = { handleDrag = it },
                onScale = { controller.onAction(SelectionAction.Scale(it)) },
            )
        }
        if (handleDrag == null) {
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
    scaleFactor: Float,
    margin: Float,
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
                val corner = box.topLeft - visible.topLeft
                if (scaleFactor == 1f) {
                    drawRect(Color.Gray, corner.toOffset(), box.size.toSize(), style = strokeStyle)
                    drawImage(picture, dstOffset = corner, dstSize = box.size)
                } else {
                    // While a handle is dragged, preview the scale; letting go redraws the strokes.
                    // Only the picture is scaled: the dashed border keeps its stroke at the scaled size.
                    val pivot = box.centre() - visible.topLeft.toOffset()
                    withTransform({ scale(scaleFactor, scaleFactor, pivot) }) {
                        drawImage(picture, dstOffset = corner, dstSize = box.size)
                    }
                    // The box the strokes will have once scaled, so it does not change size on release.
                    val half = Offset(
                        scaledHalf(box.width / 2f, scaleFactor, margin),
                        scaledHalf(box.height / 2f, scaleFactor, margin),
                    )
                    drawRect(
                        Color.Gray,
                        topLeft = pivot - half,
                        size = Size(half.x * 2, half.y * 2),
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

/** Corner handles that drag-scale a stroke selection about [box]'s centre. */
@Composable
private fun SelectionHandles(
    box: IntRect,
    margin: Float,
    shown: IntRect,
    onDragChange: (HandleDrag?) -> Unit,
    onScale: (Float) -> Unit,
) {
    // The touch areas stay at the box's corners for the whole drag (a moving target would
    // turn the finger's motion into its own); the squares drawn follow the preview.
    Corner.entries.forEach { corner ->
        Box(
            Modifier
                .centredOn(box.corner(corner), HANDLE_SIZE)
                .pointerInput(corner, box, margin) {
                    val anchor = box.centre()
                    val innerX = (box.width / 2f - margin).coerceAtLeast(0f)
                    val innerY = (box.height / 2f - margin).coerceAtLeast(0f)
                    val innerSquared = innerX * innerX + innerY * innerY
                    val signX = if (corner.right) 1f else -1f
                    val signY = if (corner.bottom) 1f else -1f
                    var pointer = Offset.Zero
                    var lastFactor = 1f
                    detectDragGestures(
                        onDragStart = {
                            pointer = box.corner(corner)
                            lastFactor = 1f
                            onDragChange(HandleDrag(corner, 1f))
                        },
                        onDragEnd = {
                            onDragChange(null)
                            if (abs(lastFactor - 1f) > MIN_SCALE_CHANGE) onScale(lastFactor)
                        },
                        onDragCancel = { onDragChange(null) },
                    ) { change, dragAmount ->
                        change.consume()
                        pointer += dragAmount
                        // The finger's reach along the strokes' centre-to-corner diagonal:
                        // one scale for both axes, so the strokes keep their shape, and the
                        // box's corner (the strokes' corner plus the margin) stays under the
                        // finger.
                        if (innerSquared < 1f) return@detectDragGestures
                        val along = pointer - anchor
                        val reachX = signX * along.x - margin
                        val reachY = signY * along.y - margin
                        val factor = ((reachX * innerX + reachY * innerY) / innerSquared)
                            .coerceIn(MIN_SCALE, MAX_SCALE)
                        lastFactor = factor
                        onDragChange(HandleDrag(corner, factor))
                    }
                }
        )
        Box(
            Modifier
                .centredOn(shown.corner(corner), HANDLE_SIZE)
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
