package com.ethran.notable.editor.ui.toolbar.model

import androidx.compose.ui.graphics.Color
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.editor.state.Shape
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.editor.utils.LassoMode

/**
 * Declarative description of an element's popup submenu. The generic element renderer
 * (ToolbarElementView, build-order step 3) interprets these; specs hold data only.
 */
sealed interface SubmenuSpec

/** Size/color picker for stroke-producing tools, rendered by the existing StrokeMenu. */
data class StrokeSubmenuSpec(
    val sizeOptions: List<Pair<String, Float>>,
    val colorOptions: List<Color>,
) : SubmenuSpec

/** Picker listing the shapes a [ShapeElement] can draw. */
data class ShapePickerSpec(
    val shapes: List<Shape>,
) : SubmenuSpec

/** Eraser type selection plus the scribble-to-erase toggle. */
data class EraserSubmenuSpec(
    val erasers: List<Eraser>,
) : SubmenuSpec

/** Lasso selection behaviour. */
data class LassoSubmenuSpec(
    val modes: List<LassoMode>,
) : SubmenuSpec

/** Sheet-fit picker: the [FitMode]s to offer, in enum order. */
data class FitModeSubmenuSpec(
    val modes: List<FitMode>,
) : SubmenuSpec
