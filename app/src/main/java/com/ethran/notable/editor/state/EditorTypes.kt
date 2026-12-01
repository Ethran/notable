package com.ethran.notable.editor.state

/**
 * Drawing mode for the editor.
 */
enum class Mode {
    Draw, Erase, Select, Shape
}

/**
 * Shapes the Shape tool ([Mode.Shape]) draws. Straight lines come from the pen-dwell rectify
 * gesture in Draw mode, so LINE is not listed here.
 */
enum class Shape {
    /** Pen down is the centre, the distance to the pen the radius. */
    CIRCLE,

    /** Pen down is one corner, the pen the opposite one. */
    RECTANGLE
}

/**
 * Placement mode for selection operations.
 * If state is Move then applySelectionDisplace() will delete original strokes and images.
 */
enum class PlacementMode {
    Move, Paste
}
