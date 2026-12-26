package com.ethran.notable.editor.state

/**
 * Drawing mode for the editor.
 */
enum class Mode {
    Draw, Erase, Select, Line
}

/**
 * Shapes the SHAPE tool can draw. Only LINE exists today (backed by [Mode.Line]);
 * RECT/ELLIPSE/ARROW are future entries — the shape-picker submenu grows automatically.
 */
enum class Shape {
    LINE
}

/** What putting a selection down does. */
enum class PlacementMode {
    /** Moves what was selected on the page. */
    Move,

    /** Adds it to the page: a paste, a copy or a new photo. */
    Paste
}
