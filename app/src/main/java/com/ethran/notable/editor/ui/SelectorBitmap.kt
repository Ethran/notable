package com.ethran.notable.editor.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toOffset
import androidx.compose.ui.unit.toSize
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.ethran.notable.R
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.editor.SelectionAction
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.ui.toolbar.ToolbarButton
import com.ethran.notable.editor.utils.sizeAt
import compose.icons.FeatherIcons
import compose.icons.feathericons.Clipboard
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Scissors
import compose.icons.feathericons.Share2

// Matches the lasso's firmware dashed line.
val strokeStyle = Stroke(
    width = 2f,
    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 10f), 0f)
)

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

    Box(Modifier.fillMaxSize()) {
        SelectionBox(
            box = box,
            view = IntRect(0, 0, page.viewWidth, page.viewHeight),
            picture = selection.picture.asImageBitmap(),
            onAction = controller::onAction,
        )
        SelectionButtons(box = box, isResizable = selection.isResizable, onAction = controller::onAction)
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
                drawRect(Color.Gray, corner.toOffset(), box.size.toSize(), style = strokeStyle)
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
