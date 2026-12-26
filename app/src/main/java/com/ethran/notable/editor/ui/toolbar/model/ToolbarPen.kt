package com.ethran.notable.editor.ui.toolbar.model

import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.editor.utils.PenSetting
import kotlinx.serialization.Serializable
import java.util.UUID
import android.graphics.Color as AndroidColor

/**
 * A user-created pen instance: a base [Pen] type plus its own color and size. The same
 * base type may appear multiple times (two ballpens in different colors), each as its own
 * toolbar button. The preset *is* the pen's setting — StrokeMenu edits write back to it,
 * persisted in `AppSettings.toolbarPens`.
 *
 * Presets are referenced from [ToolbarLayout] lists as `"PEN:<id>"` entries; all other
 * elements keep their [ToolbarElementId] names.
 */
@Serializable
data class ToolbarPen(
    /** Generated, stable, never reused. Layouts and the editor state reference it. */
    val id: String,
    /** Base type: which stroke style the pen produces. */
    val pen: Pen,
    val color: Int,
    val size: Float,
    /**
     * Which colors this pen's StrokeMenu offers, user-picked in the toolbar settings.
     * Null (also for pre-existing persisted presets) → [DEFAULT_COLOR_OPTIONS] and [color].
     */
    val colorOptions: List<Int>? = null,
    /** Which sizes this pen's StrokeMenu offers. Null → the base type's default set. */
    val sizeOptions: List<Float>? = null,
) {
    /** The preset's color/size as a fresh [PenSetting] (its fields are mutable). */
    fun setting(): PenSetting = PenSetting(size, color)

    /** How this preset is referenced from [ToolbarLayout] lists. */
    val layoutEntry: String get() = "$LAYOUT_PREFIX$id"

    /**
     * With the color the pen has, even if it isn't one of the defaults. The settings replace a color
     * that isn't offered, so changing only the sizes of a light grey marker turned it red.
     */
    fun effectiveColorOptions(): List<Int> =
        colorOptions ?: (DEFAULT_COLOR_OPTIONS + color).distinct()

    fun effectiveSizeOptions(): List<Float> =
        sizeOptions ?: if (pen == Pen.MARKER) DEFAULT_MARKER_SIZES else DEFAULT_STROKE_SIZES

    companion object {
        const val LAYOUT_PREFIX = "PEN:"

        /**
         * Of [COLOR_CANDIDATES], the nine that differ most from each other on a color BOOX (measured
         * on a Note Air 4C). Dark grey isn't one of them: a line in it looks black there.
         */
        val DEFAULT_COLOR_OPTIONS: List<Int> = listOf(
            AndroidColor.RED, AndroidColor.GREEN, AndroidColor.BLUE, AndroidColor.CYAN,
            AndroidColor.MAGENTA, AndroidColor.YELLOW,
            0xFF8B4513.toInt(), // brown
            AndroidColor.GRAY, AndroidColor.BLACK,
        )

        /** Everything the settings editor offers for inclusion in [colorOptions]. */
        val COLOR_CANDIDATES: List<Int> = DEFAULT_COLOR_OPTIONS + listOf(
            AndroidColor.DKGRAY,
            AndroidColor.LTGRAY,
            0xFFFFA500.toInt(), // orange
            0xFF800080.toInt(), // purple
        )

        /** Light grey, the default before, can hardly be seen as a highlighter on a color BOOX. */
        const val DEFAULT_MARKER_COLOR = AndroidColor.YELLOW

        val DEFAULT_STROKE_SIZES = listOf(3f, 5f, 10f, 20f)
        val DEFAULT_MARKER_SIZES = listOf(25f, 40f, 60f, 80f)

        /** Everything the settings editor offers for inclusion in [sizeOptions]. */
        val SIZE_CANDIDATES = listOf(1f, 2f, 3f, 5f, 8f, 10f, 15f, 20f, 25f, 30f, 40f, 60f, 80f)

        fun newId(): String = UUID.randomUUID().toString().take(8)

        /** Base types offered when creating a preset — legacy color variants and the
         * erase-indicator DASHED are not placeable. Pen.PENCIL is charcoal V1 ("Charcoal
         * (classic)"), kept for the historical default preset; new work should prefer
         * Pen.CHARCOAL (V2). */
        val BASE_TYPES = listOf(
            Pen.BALLPEN, Pen.FOUNTAIN, Pen.BRUSH, Pen.MARKER,
            Pen.CHARCOAL, Pen.PENCIL, Pen.CALLIGRAPHY,
        )

        /**
         * Reproduces the historical eight pen buttons. Seed ids are stable so
         * [ToolbarLayout.DEFAULT] can reference them by name. The old red/blue/green
         * pens were separate [Pen] values; as presets they are plain ballpens with a
         * color — new strokes persist `pen = BALLPEN` and render identically.
         */
        val DEFAULT_PENS = listOf(
            ToolbarPen("ball", Pen.BALLPEN, AndroidColor.BLACK, 5f),
            ToolbarPen("red", Pen.BALLPEN, AndroidColor.RED, 5f),
            ToolbarPen("blue", Pen.BALLPEN, AndroidColor.BLUE, 5f),
            ToolbarPen("green", Pen.BALLPEN, AndroidColor.GREEN, 5f),
            ToolbarPen("pencil", Pen.PENCIL, AndroidColor.BLACK, 5f),
            ToolbarPen("brush", Pen.BRUSH, AndroidColor.BLACK, 5f),
            ToolbarPen("fountain", Pen.FOUNTAIN, AndroidColor.BLACK, 5f),
            ToolbarPen("marker", Pen.MARKER, DEFAULT_MARKER_COLOR, 40f),
        )

        /**
         * Fallback pen settings keyed by preset id, derived from [DEFAULT_PENS] — the
         * single source of truth. EditorViewModel.DEFAULT_PEN_SETTINGS aliases this;
         * persisted user presets always win.
         */
        val defaultPenSettings: Map<String, PenSetting> =
            DEFAULT_PENS.associate { it.id to it.setting() }
    }
}
