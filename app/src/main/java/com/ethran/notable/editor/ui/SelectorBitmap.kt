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
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.Alignment
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.round
import com.ethran.notable.R
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.EditorControlTower
import com.ethran.notable.editor.ui.toolbar.ToolbarButton
import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import com.ethran.notable.io.shareBitmap
import compose.icons.FeatherIcons
import compose.icons.feathericons.Clipboard
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Droplet
import compose.icons.feathericons.Scissors
import compose.icons.feathericons.Share2
import kotlin.math.max

// Matches the lasso's firmware dashed line.
val strokeStyle = Stroke(
    width = 3f,
    pathEffect = PathEffect.dashPathEffect(floatArrayOf(9f, 9f), 0f)
)

private val TOOLTIP_GAP = 8.dp

/**
 * Lays [content] out centred above [box] (screen pixels), or below it without room above, kept on
 * the part of the screen the toolbar does not cover. Over the box only if neither fits.
 */
@Composable
private fun PlaceAround(box: IntRect, isToolbarOpen: Boolean, content: @Composable () -> Unit) {
    val toolbarAtTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
    Layout(content, Modifier.fillMaxSize()) { measurables, constraints ->
        val tip = measurables.single().measure(Constraints())
        val bar = if (isToolbarOpen) (BUTTON_SIZE + 2).dp.roundToPx() else 0
        val top = if (toolbarAtTop) bar else 0
        val bottom = constraints.maxHeight - if (toolbarAtTop) 0 else bar
        val x = box.center.x - tip.width / 2
        val gap = TOOLTIP_GAP.roundToPx()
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
    // At its pixel size: taller than the screen, Image would shrink it to fit.
    val bitmapSize = with(LocalDensity.current) {
        val bitmap = selectionState.selectedBitmap!!
        DpSize(bitmap.width.toDp(), bitmap.height.toDp())
    }


    Box(Modifier.fillMaxSize()) {
        Image(
            bitmap = selectionState.selectedBitmap!!.asImageBitmap(),
            contentDescription = "Selection bitmap",
            modifier = Modifier
                .offset { selectionStartOffset + selectionDisplaceOffset }
                .wrapContentSize(Alignment.TopStart, unbounded = true)
                .requiredSize(bitmapSize)
                .drawBehind {
                    drawRect(
                        color = Color.Black,
                        topLeft = Offset(0f, 0f),
                        size = size,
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
        val box = IntRect(
            selectionStartOffset + selectionDisplaceOffset,
            IntSize(selectionState.selectedBitmap!!.width, selectionState.selectedBitmap!!.height)
        )

        PlaceAround(box, isToolbarOpen) {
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
                            controlTower.selectionImage()?.let { shareBitmap(context, it) }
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