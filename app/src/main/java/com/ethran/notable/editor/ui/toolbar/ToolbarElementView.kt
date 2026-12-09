package com.ethran.notable.editor.ui.toolbar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import com.ethran.notable.R
import com.ethran.notable.data.datastore.BUTTON_SIZE
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.ToolbarAction
import com.ethran.notable.editor.ToolbarUiState
import com.ethran.notable.editor.state.Mode
import com.ethran.notable.editor.state.Shape
import com.ethran.notable.editor.ui.toolbar.model.ActionElement
import com.ethran.notable.editor.ui.toolbar.model.CustomElement
import com.ethran.notable.editor.ui.toolbar.model.CustomKind
import com.ethran.notable.editor.ui.toolbar.model.DividerElement
import com.ethran.notable.editor.ui.toolbar.model.EraserSubmenuSpec
import com.ethran.notable.editor.ui.toolbar.model.FitModeElement
import com.ethran.notable.editor.ui.toolbar.model.FitModeSubmenuSpec
import com.ethran.notable.editor.ui.toolbar.model.IconRef
import com.ethran.notable.editor.ui.toolbar.model.ModeElement
import com.ethran.notable.editor.ui.toolbar.model.PenElement
import com.ethran.notable.editor.ui.toolbar.model.ShapeElement
import com.ethran.notable.editor.ui.toolbar.model.ShapePickerSpec
import com.ethran.notable.editor.ui.toolbar.model.ToolbarElement
import com.ethran.notable.editor.ui.toolbar.model.ToolbarElements
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.ui.components.OnOffSwitch
import com.ethran.notable.ui.components.ScaledPopup
import com.ethran.notable.ui.noRippleClickable
import compose.icons.FeatherIcons
import compose.icons.feathericons.Maximize
import compose.icons.feathericons.Minimize

/**
 * The single generic renderer for toolbar elements: draws the button (via [ToolbarButton]),
 * handles selected state, and opens the element's declared submenu. Stateless except
 * transient popup-open state; all real mutation flows through [ToolbarAction].
 *
 * [onPickImage] exists because the image picker's activity-result launcher is Compose
 * infrastructure owned by ToolbarContent, not something a [ToolbarAction] can express.
 */
@Composable
fun ToolbarElementView(
    element: ToolbarElement,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
    onPickImage: () -> Unit,
) {
    when (element) {
        is DividerElement -> ToolbarVerticalDivider()

        is PenElement -> PenElementView(element, uiState, onAction)

        is ShapeElement -> ShapeElementView(element, uiState, onAction)

        is ModeElement -> ModeElementView(element, uiState, onAction)

        is FitModeElement -> FitModeElementView(element, uiState, onAction)

        is ActionElement ->
            ToolbarButton(
                isSelected = element.isSelected(uiState),
                onSelect = { onAction(element.action) },
                iconId = (element.icon as? IconRef.Drawable)?.resId,
                vectorIcon = (element.icon as? IconRef.Vector)?.imageVector,
                contentDescription = element.contentDescription,
            )

        is CustomElement -> when (element.kind) {
            CustomKind.IMAGE_PICKER ->
                ToolbarButton(
                    iconId = (element.icon as? IconRef.Drawable)?.resId,
                    vectorIcon = (element.icon as? IconRef.Vector)?.imageVector,
                    contentDescription = element.contentDescription,
                    onSelect = onPickImage,
                )

            CustomKind.PAGE_NAV ->
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .height(35.dp)
                        .padding(horizontal = 10.dp)
                ) {
                    Text(
                        text = uiState.pageNumberInfo,
                        fontWeight = FontWeight.Light,
                        modifier = Modifier.noRippleClickable { onAction(ToolbarAction.NavigateToPages) },
                        textAlign = TextAlign.Center
                    )
                }

            CustomKind.MENU ->
                Column {
                    ToolbarButton(
                        onSelect = { onAction(ToolbarAction.ToggleMenu) },
                        iconId = (element.icon as? IconRef.Drawable)?.resId,
                        contentDescription = element.contentDescription,
                    )
                    if (uiState.isMenuOpen) {
                        ToolbarMenu(
                            uiState = uiState,
                            onAction = onAction
                        )
                    }
                }
        }
    }
}

@Composable
private fun PenElementView(
    element: PenElement,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
) {
    val isSelected = element.isSelected(uiState)
    val penSetting =
        uiState.penSettings[element.presetId] ?: element.setting.copy()

    Box {
        ToolbarButton(
            isSelected = isSelected,
            // The ViewModel decides from its current state: select the pen, or toggle its menu.
            onSelect = { onAction(ToolbarAction.PenButtonTapped(element.presetId)) },
            penColor = Color(penSetting.color),
            iconId = (element.icon as? IconRef.Drawable)?.resId,
            vectorIcon = (element.icon as? IconRef.Vector)?.imageVector,
            contentDescription = element.contentDescription,
        )

        if (uiState.penMenuPresetId == element.presetId) {
            StrokeMenu(
                value = penSetting,
                onChange = { onAction(ToolbarAction.ChangePenSetting(element.presetId, it)) },
                onClose = { onAction(ToolbarAction.ClosePenMenu) },
                sizeOptions = element.submenu.sizeOptions,
                colorOptions = element.submenu.colorOptions,
            )
        }
    }
}

@Composable
private fun ModeElementView(
    element: ModeElement,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
) {
    val isSelected = element.isSelected(uiState)
    val submenu = element.submenu

    // The eraser button reflects the active eraser type, not its static spec icon.
    val iconId =
        if (submenu is EraserSubmenuSpec) eraserIcon(uiState.eraser)
        else (element.icon as? IconRef.Drawable)?.resId

    Box {
        ToolbarButton(
            isSelected = isSelected,
            onSelect = {
                if (isSelected && submenu is EraserSubmenuSpec)
                    onAction(ToolbarAction.ToggleEraserMenu(!uiState.isEraserMenuOpen))
                else if (!isSelected)
                    onAction(ToolbarAction.ChangeMode(element.mode))
            },
            iconId = iconId,
            vectorIcon = (element.icon as? IconRef.Vector)?.imageVector,
            contentDescription = element.contentDescription,
        )

        if (submenu is EraserSubmenuSpec && uiState.isEraserMenuOpen) {
            EraserSubmenu(
                spec = submenu,
                uiState = uiState,
                onAction = onAction,
            )
        }
    }
}

private fun eraserIcon(eraser: Eraser): Int =
    when (eraser) {
        Eraser.PEN -> R.drawable.eraser
        Eraser.SELECT -> R.drawable.eraser_select
    }

/**
 * The shape button: a popup listing the shapes; picking one draws it. It shows the shape in use,
 * or the general shapes icon while another tool is.
 */
@Composable
private fun ShapeElementView(
    element: ShapeElement,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
) {
    val isSelected = element.isSelected(uiState)
    Box {
        ToolbarButton(
            isSelected = isSelected,
            onSelect = { onAction(ToolbarAction.ToggleShapeMenu(!uiState.isShapeMenuOpen)) },
            iconId = if (isSelected) ToolbarElements.shapeIcon(uiState.shape).resId
            else (element.icon as? IconRef.Drawable)?.resId,
            vectorIcon = (element.icon as? IconRef.Vector)?.imageVector,
            contentDescription = element.contentDescription,
        )

        if (uiState.isShapeMenuOpen) {
            ShapeSubmenu(
                spec = element.submenu,
                uiState = uiState,
                onAction = onAction,
            )
        }
    }
}

private fun shapeLabel(shape: Shape): Int =
    when (shape) {
        Shape.CIRCLE -> R.string.toolbar_shape_circle
        Shape.RECTANGLE -> R.string.toolbar_shape_rectangle
    }

/** The shape popup: one button per shape, the one being drawn highlighted. */
@Composable
private fun ShapeSubmenu(
    spec: ShapePickerSpec,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
) {
    ToolbarSubmenuPopup(
        title = stringResource(R.string.toolbar_shape),
        onDismiss = { onAction(ToolbarAction.ToggleShapeMenu(false)) },
    ) {
        // TODO: use SubmenuIconRow (toolbar/ToolbarSubmenu.kt) once PR #421 lands in main
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max)
                .border(1.dp, Color.Black),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            spec.shapes.forEach { shape ->
                ToolbarButton(
                    iconId = ToolbarElements.shapeIcon(shape).resId,
                    isSelected = uiState.mode == Mode.Shape && uiState.shape == shape,
                    onSelect = { onAction(ToolbarAction.ChooseShape(shape)) },
                    contentDescription = stringResource(shapeLabel(shape)),
                    modifier = Modifier.height(BUTTON_SIZE.dp)
                )
            }
        }
    }
}

/** The sheet-fit button: back to the fit, or, once there, a popup listing every [FitMode]. */
@Composable
private fun FitModeElementView(
    element: FitModeElement,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
) {
    val atFit = !uiState.isOffFit
    Box {
        ToolbarButton(
            isSelected = atFit,
            onSelect = {
                if (atFit) onAction(ToolbarAction.ToggleFitModeMenu(!uiState.isFitModeMenuOpen))
                else onAction(ToolbarAction.ResetView)
            },
            vectorIcon = fitModeIcon(uiState.fit),
            contentDescription = stringResource(R.string.toolbar_fit_mode),
        )

        if (uiState.isFitModeMenuOpen) {
            FitModeSubmenu(
                spec = element.submenu,
                uiState = uiState,
                onAction = onAction,
            )
        }
    }
}

private fun fitModeIcon(mode: FitMode): ImageVector =
    when (mode) {
        FitMode.FIT_TO_WIDTH -> FeatherIcons.Maximize
        FitMode.REAL -> FeatherIcons.Minimize
    }

private fun fitModeLabel(mode: FitMode): Int =
    when (mode) {
        FitMode.FIT_TO_WIDTH -> R.string.toolbar_fit_mode_fit_to_width
        FitMode.REAL -> R.string.toolbar_fit_mode_real
    }

/** The fit popup: one line per fit, its icon and its name, the one in force ticked. */
@Composable
private fun FitModeSubmenu(
    spec: FitModeSubmenuSpec,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
) {
    ToolbarSubmenuPopup(
        title = stringResource(R.string.toolbar_fit_mode),
        onDismiss = { onAction(ToolbarAction.ToggleFitModeMenu(false)) },
    ) {
        Column(modifier = Modifier.border(1.dp, Color.Black)) {
            spec.modes.forEach { mode ->
                val choose = { onAction(ToolbarAction.ChangeFit(mode)) }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = choose)
                        .padding(end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ToolbarButton(
                        vectorIcon = fitModeIcon(mode),
                        isSelected = uiState.fit == mode,
                        onSelect = choose,
                        contentDescription = stringResource(fitModeLabel(mode)),
                        modifier = Modifier.height(BUTTON_SIZE.dp)
                    )
                    BasicText(
                        text = stringResource(fitModeLabel(mode)),
                        modifier = Modifier.padding(start = 6.dp),
                        style = TextStyle(color = Color.Black, fontSize = 13.sp)
                    )
                }
            }
        }
    }
}

/** The eraser popup: eraser-type picker plus the global scribble-to-erase toggle. */
@Composable
private fun EraserSubmenu(
    spec: EraserSubmenuSpec,
    uiState: ToolbarUiState,
    onAction: (ToolbarAction) -> Unit,
) {
    ToolbarSubmenuPopup(
        title = stringResource(R.string.toolbar_eraser),
        onDismiss = { onAction(ToolbarAction.ToggleEraserMenu(false)) },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(IntrinsicSize.Max)
                .border(1.dp, Color.Black),
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            spec.erasers.forEach { eraser ->
                ToolbarButton(
                    iconId = eraserIcon(eraser),
                    isSelected = uiState.eraser == eraser,
                    onSelect = {
                        onAction(ToolbarAction.ChangeEraser(eraser))
                    },
                    modifier = Modifier.height(BUTTON_SIZE.dp)
                )
            }
        }

        Row(
            modifier = Modifier
                .padding(4.dp)
                .background(Color.White),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BasicText(
                text = stringResource(
                    R.string.toolbar_scribble_to_erase_two_lined_short
                ),
                modifier = Modifier.padding(end = 6.dp),
                style = TextStyle(
                    color = Color.Black,
                    fontSize = 13.sp
                )
            )

            val initialState =
                GlobalAppSettings.current.scribbleToEraseEnabled

            var isChecked by remember {
                mutableStateOf(initialState)
            }

            Spacer(modifier = Modifier.width(15.dp))

            OnOffSwitch(
                checked = isChecked,
                onCheckedChange = { checked ->
                    isChecked = checked
                    onAction(
                        ToolbarAction.ToggleScribbleToErase(checked)
                    )
                }
            )
        }
    }
}

/** A toolbar button's popup: below the button, boxed, with [title] above its [content]. */
@Composable
private fun ToolbarSubmenuPopup(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val density = LocalDensity.current
    ScaledPopup(
        offset = with(density) { IntOffset(0, 43.dp.roundToPx()) },
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
        alignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .width(IntrinsicSize.Max)
                .padding(bottom = (BUTTON_SIZE + 5).dp)
                .background(Color.White)
                .border(1.dp, Color.Black)
                .height(IntrinsicSize.Max)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Text(text = title, color = Color.Black, fontWeight = FontWeight.Bold)
            }
            content()
        }
    }
}

@Composable
internal fun ToolbarVerticalDivider() {
    Box(
        Modifier
            .fillMaxHeight()
            .width(0.5.dp)
            .background(Color.Black)
    )
}
