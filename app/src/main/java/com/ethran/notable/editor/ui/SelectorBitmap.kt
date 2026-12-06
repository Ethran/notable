package com.ethran.notable.editor.ui

import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.round
import com.ethran.notable.R
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.EditorControlTower
import com.ethran.notable.editor.ui.toolbar.ToolbarButton
import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import com.ethran.notable.editor.utils.SELECTION_MARGIN
import com.ethran.notable.io.shareBitmap
import com.ethran.notable.ui.noRippleClickable
import compose.icons.FeatherIcons
import compose.icons.feathericons.Clipboard
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Droplet
import compose.icons.feathericons.Scissors
import compose.icons.feathericons.Share2
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// Matches the lasso's firmware dashed line.
val strokeStyle = Stroke(
    width = 3f,
    pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 9f), 0f)
)

private val TOOLTIP_GAP = 8.dp

// The box's corner handles: the square drawn is also the area that takes the touch, so a press
// anywhere else on the box moves it.
private val HANDLE_SIZE = 14.dp

// How far a handle drag may scale the selection, and the largest preview side it may reach (px).
private const val MIN_SCALE = 0.1f
private const val MAX_SCALE = 10f
private const val MAX_PREVIEW_SIDE = 4096f

private enum class Corner(val right: Boolean, val bottom: Boolean) {
    TopLeft(false, false), TopRight(true, false), BottomLeft(false, true), BottomRight(true, true)
}

private fun IntRect.corner(corner: Corner) = Offset(
    (if (corner.right) right else left).toFloat(),
    (if (corner.bottom) bottom else top).toFloat(),
)

private fun IntRect.centre() = Offset(center.x.toFloat(), center.y.toFloat())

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

/**
 * Lays [content] out centred above [box] (screen pixels), or below it without room above, kept on
 * the part of the screen the toolbar does not cover. Over the box only if neither fits.
 */
@Composable
private fun PlaceAround(
    box: IntRect,
    isToolbarOpen: Boolean,
    gapDp: Dp = TOOLTIP_GAP,
    content: @Composable () -> Unit,
) {
    val toolbarAtTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
    Layout(content, Modifier.fillMaxSize()) { measurables, constraints ->
        val tip = measurables.single().measure(Constraints())
        val bar = if (isToolbarOpen) (BUTTON_SIZE + 2).dp.roundToPx() else 0
        val top = if (toolbarAtTop) bar else 0
        val bottom = constraints.maxHeight - if (toolbarAtTop) 0 else bar
        val x = box.center.x - tip.width / 2
        val gap = gapDp.roundToPx()
        val above = box.top - gap - tip.height
        val below = box.bottom + gap
        val y = if (above < top && below + tip.height <= bottom) below else above
        layout(constraints.maxWidth, constraints.maxHeight) {
            tip.place(
                x.coerceIn(0, max(0, constraints.maxWidth - tip.width)),
                y.coerceIn(top, max(top, bottom - tip.height)),
            )
        }
    }
}

@Composable
fun SelectedBitmap(
    context: Context,
    controlTower: EditorControlTower,
    isToolbarOpen: Boolean,
) {
    val selectionState = controlTower.getSnapshotOfSelectionState()
    if (selectionState.selectedBitmap == null) return

    var selectionDisplaceOffset =
        controlTower.page.applyZoom(selectionState.selectionDisplaceOffset ?: return)
    if (selectionState.selectionRect == null) return
    val selectionStartOffset =
        controlTower.page.applyZoom(selectionState.selectionStartOffset ?: IntOffset(0, 0))
    var handleDrag by remember { mutableStateOf<HandleDrag?>(null) }
    // The margin around the strokes inside the box, on screen: it does not scale with them.
    val margin = controlTower.page.applyZoom(IntOffset(SELECTION_MARGIN, 0)).x.toFloat()
    // The selection's box is its page bounds. The bitmap may hold only a crop of it (a selection
    // bigger than the preview), so the box is placed within the bitmap, not taken from it.
    val rect = selectionState.selectionRect!!
    val cropped = selectionState.selectionPreview != null
    val preview = selectionState.selectionPreview ?: rect
    val boxInBitmap =
        controlTower.page.applyZoom(IntOffset(rect.left - preview.left, rect.top - preview.top))
    val boxSize = controlTower.page.applyZoom(IntOffset(rect.width(), rect.height()))
        .let { IntSize(it.x, it.y) }

    Box(
        Modifier
            .fillMaxSize()
            .noRippleClickable {
                controlTower.applySelectionDisplace()
                selectionState.reset()
            }) {
        Image(
            bitmap = selectionState.selectedBitmap!!.asImageBitmap(),
            contentDescription = "Selection bitmap",
            modifier = Modifier
                .offset { selectionStartOffset + selectionDisplaceOffset }
                // While a handle is dragged, preview the scale; letting go redraws the strokes.
                // Only the picture is scaled: the dashed border is drawn at the scaled size with
                // the same stroke, so a bigger box gets more dashes, not bigger ones.
                .drawWithContent {
                    val drag = handleDrag
                    val factor = drag?.factor ?: 1f
                    val pivot = Offset(
                        boxInBitmap.x + boxSize.width / 2f, boxInBitmap.y + boxSize.height / 2f
                    )
                    withTransform({ scale(factor, factor, pivot) }) {
                        this@drawWithContent.drawContent()
                    }
                    // The box the strokes will have once scaled: so it does not change on release.
                    val half = Offset(
                        scaledHalf(boxSize.width / 2f, factor, margin),
                        scaledHalf(boxSize.height / 2f, factor, margin),
                    )
                    drawRect(
                        color = Color.Black,
                        topLeft = pivot - half,
                        size = Size(half.x * 2, half.y * 2),
                        style = strokeStyle
                    )
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        selectionState.selectionDisplaceOffset =
                            controlTower.page.removeZoom(
                                selectionDisplaceOffset + dragAmount.round()
                            )
                        selectionDisplaceOffset =
                            controlTower.page.applyZoom(
                                selectionState.selectionDisplaceOffset ?: return@detectDragGestures
                            )
                    }
                }
                .combinedClickable(
                    indication = null, interactionSource = remember { MutableInteractionSource() },
                    onClick = {},
                    onDoubleClick = { controlTower.duplicateSelection() }
                )
        )

        val hasStrokes = !selectionState.selectedStrokes.isNullOrEmpty()
        var showColours by remember { mutableStateOf(false) }
        val toolbarPadding = 4
        val box = IntRect(selectionStartOffset + selectionDisplaceOffset + boxInBitmap, boxSize)
        val scalable = selectionState.isScalable()

        if (scalable) {
            // The touch areas stay at the box's corners for the whole drag (a moving target would
            // turn the finger's motion into its own); the squares drawn follow the preview.
            val shown = handleDrag?.let { box.scaled(it.factor, margin) } ?: box
            Corner.entries.forEach { corner ->
                Box(
                    Modifier
                        .centredOn(box.corner(corner), HANDLE_SIZE)
                        .pointerInput(corner, box) {
                            val anchor = box.centre()
                            val innerX = (box.width / 2f - margin).coerceAtLeast(0f)
                            val innerY = (box.height / 2f - margin).coerceAtLeast(0f)
                            val innerSquared = innerX * innerX + innerY * innerY
                            val signX = if (corner.right) 1f else -1f
                            val signY = if (corner.bottom) 1f else -1f
                            // A bitmap that holds the whole selection must stay a size it can be.
                            val maxFactor = if (cropped) MAX_SCALE else min(
                                MAX_SCALE,
                                (MAX_PREVIEW_SIDE - 2 * margin) / (2 * max(max(innerX, innerY), 1f)),
                            ).coerceAtLeast(1f)
                            var pointer = Offset.Zero
                            detectDragGestures(
                                onDragStart = {
                                    pointer = box.corner(corner)
                                    handleDrag = HandleDrag(corner, 1f)
                                },
                                onDragEnd = {
                                    val factor = handleDrag?.factor
                                    handleDrag = null
                                    if (factor != null && abs(factor - 1f) > 0.01f)
                                        controlTower.scaleSelection(factor)
                                },
                                onDragCancel = { handleDrag = null },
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
                                val factor = (reachX * innerX + reachY * innerY) / innerSquared
                                handleDrag = HandleDrag(corner, factor.coerceIn(MIN_SCALE, maxFactor))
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

        if (handleDrag == null) PlaceAround(
            box,
            isToolbarOpen,
            // Clear of the handles.
            if (scalable) TOOLTIP_GAP + HANDLE_SIZE / 2 else TOOLTIP_GAP,
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .background(Color.White.copy(alpha = 0.8f))
                        .padding(toolbarPadding.dp)
                        .height(BUTTON_SIZE.dp)
                ) {
                    ToolbarButton(
                        vectorIcon = FeatherIcons.Share2,
                        isSelected = false,
                        onSelect = {
                            shareBitmap(context, controlTower.getSelectedBitmap())
                        },
                        modifier = Modifier.height(BUTTON_SIZE.dp)
                    )
                    ToolbarButton(
                        iconId = R.drawable.delete,
                        isSelected = false,
                        onSelect = {
                            controlTower.deleteSelection()
                        },
                        modifier = Modifier.height(BUTTON_SIZE.dp)
                    )
                    if (selectionState.isResizable()) {
                        ToolbarButton(
                            iconId = R.drawable.plus,
                            isSelected = false,
                            onSelect = { controlTower.changeSizeOfSelection(10) },
                            modifier = Modifier.height(BUTTON_SIZE.dp)
                        )
                        ToolbarButton(
                            iconId = R.drawable.minus,
                            isSelected = false,
                            onSelect = { controlTower.changeSizeOfSelection(-10) },
                            modifier = Modifier.height(BUTTON_SIZE.dp)
                        )
                    }
                    ToolbarButton(
                        vectorIcon = FeatherIcons.Scissors,
                        isSelected = false,
                        onSelect = { controlTower.cutSelectionToClipboard(context) },
                        modifier = Modifier.height(BUTTON_SIZE.dp)
                    )
                    ToolbarButton(
                        vectorIcon = FeatherIcons.Clipboard,
                        isSelected = false,
                        onSelect = { controlTower.copySelectionToClipboard(context) },
                        modifier = Modifier.height(BUTTON_SIZE.dp)
                    )
                    ToolbarButton(
                        vectorIcon = FeatherIcons.Copy,
                        isSelected = false,
                        onSelect = { controlTower.duplicateSelection() },
                        modifier = Modifier.height(BUTTON_SIZE.dp)
                    )
                    if (hasStrokes) {
                        ToolbarButton(
                            vectorIcon = FeatherIcons.Droplet,
                            isSelected = showColours,
                            onSelect = { showColours = !showColours },
                            modifier = Modifier.height(BUTTON_SIZE.dp)
                        )
                    }
                }
                if (showColours && hasStrokes) {
                    val current = selectionState.selectedStrokes?.map { it.color }?.distinct()?.singleOrNull()
                    Row(
                        Modifier
                            .background(Color.White)
                            .border(1.dp, Color.Black)
                    ) {
                        ToolbarPen.DEFAULT_COLOR_OPTIONS.forEach { color ->
                            Box(
                                Modifier
                                    .size(40.dp)
                                    .background(Color(color))
                                    .border(3.dp, if (color == current) Color.Black else Color.Transparent)
                                    .clickable {
                                        controlTower.recolourSelection(color)
                                        showColours = false
                                    }
                            )
                        }
                    }
                }
            }
        }

    }
}