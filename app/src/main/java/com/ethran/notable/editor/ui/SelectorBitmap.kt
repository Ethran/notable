package com.ethran.notable.editor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.R
import com.ethran.notable.data.datastore.AppSettings
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.editor.SelectionAction
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.ui.toolbar.ToolbarButton
import com.ethran.notable.editor.ui.toolbar.model.ToolbarPen
import com.ethran.notable.editor.utils.sizeAt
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
 * Lays the first child of [content] out centred above [box] (screen pixels), or below it without room above, kept
 * on the part of the screen the toolbar does not cover. Over the box only if neither fits. A second child goes on
 * the first one's side away from the box, or on the near side without room there. The first stays where it is:
 * buttons that open a row must not move from under the finger.
 */
@Composable
private fun PlaceAround(box: IntRect, isToolbarOpen: Boolean, content: @Composable () -> Unit) {
    val toolbarAtTop = GlobalAppSettings.current.toolbarPosition == AppSettings.Position.Top
    Layout(content, Modifier.fillMaxSize()) { measurables, constraints ->
        val tip = measurables.first().measure(Constraints())
        val row = measurables.getOrNull(1)?.measure(Constraints())
        val bar = if (isToolbarOpen) (BUTTON_SIZE + 2).dp.roundToPx() else 0
        val top = if (toolbarAtTop) bar else 0
        val bottom = constraints.maxHeight - if (toolbarAtTop) 0 else bar
        val gap = TOOLTIP_GAP.roundToPx()
        val above = box.top - gap - tip.height
        val below = box.bottom + gap
        val y = (if (above < top && below + tip.height <= bottom) below else above)
            .coerceIn(top, max(top, bottom - tip.height))
        fun x(width: Int) = (box.center.x - width / 2).coerceIn(0, max(0, constraints.maxWidth - width))
        layout(constraints.maxWidth, constraints.maxHeight) {
            tip.place(x(tip.width), y)
            if (row == null) return@layout
            val isAbove = y < box.top
            val far = if (isAbove) y - row.height else y + tip.height
            val near = if (isAbove) y + tip.height else y - row.height
            row.place(x(row.width), if (far in top..bottom - row.height) far else near)
        }
    }
}

/** The open selection, if any, over its page, with its buttons where the toolbar does not cover them. */
@Composable
fun SelectedBitmap(controller: SelectionController, isToolbarOpen: Boolean) {
    val selection = controller.state.selection ?: return
    val page = controller.page
    // Read whenever the view moves: the selection lies on the page, and scrolls and zooms with it.
    val viewport by page.viewport.collectAsStateWithLifecycle()
    val onPage = selection.movedBounds
    val onScreen = viewport.toScreen(onPage)
    // Not onScreen's size: that is rounded with its place, so it would change by a pixel during a drag.
    val box = IntRect(IntOffset(onScreen.left, onScreen.top), onPage.sizeAt(viewport.zoom))

    Box(Modifier.fillMaxSize()) {
        SelectionBox(
            box = box,
            view = IntRect(0, 0, page.viewWidth, page.viewHeight),
            picture = selection.picture.asImageBitmap(),
            onAction = controller::onAction,
        )
        val hasStrokes = selection.strokes.isNotEmpty()
        var showColours by remember { mutableStateOf(false) }
        PlaceAround(box, isToolbarOpen) {
            SelectionButtons(
                isResizable = selection.isResizable,
                hasStrokes = hasStrokes,
                showColours = showColours,
                onToggleColours = { showColours = !showColours },
                onAction = controller::onAction,
            )
            if (showColours && hasStrokes) {
                ColourRow(current = selection.strokes.map { it.color }.distinct().singleOrNull()) { color ->
                    controller.onAction(SelectionAction.Recolour(color))
                    showColours = false
                }
            }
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
                drawRect(Color.Black, corner.toOffset(), box.size.toSize(), style = strokeStyle)
                drawImage(picture, dstOffset = corner, dstSize = box.size)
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

@Composable
private fun SelectionButtons(
    isResizable: Boolean,
    hasStrokes: Boolean,
    showColours: Boolean,
    onToggleColours: () -> Unit,
    onAction: (SelectionAction) -> Unit,
) {
    Row(
        modifier = Modifier
            .background(Color.White.copy(alpha = 0.8f))
            .padding(4.dp)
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
        if (hasStrokes) {
            ToolbarButton(
                vectorIcon = FeatherIcons.Droplet,
                isSelected = showColours,
                onSelect = onToggleColours,
                modifier = size
            )
        }
    }
}

/** The colours to give the selected strokes; [current] is framed, null if they have several. */
@Composable
private fun ColourRow(current: Int?, onPick: (Int) -> Unit) {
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
                    .clickable { onPick(color) }
            )
        }
    }
}
