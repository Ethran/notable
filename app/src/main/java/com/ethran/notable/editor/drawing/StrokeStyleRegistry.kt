package com.ethran.notable.editor.drawing

import com.ethran.notable.editor.utils.Pen

/**
 * Which Onyx pen mechanism renders a stroke, plus the per-pen parameters that mechanism
 * takes. This is the data the renderer's old `when(stroke.pen)` hardcoded; the renderer
 * is now a thin executor of these values. Wrapper mechanics that never vary per pen
 * (erase flags, matrix plumbing) stay in the executor.
 */
sealed interface OnyxStrokeStyle {
    /** Plain canvas path (drawBallPenStroke) — no pressure, no texture. */
    data object BallPen : OnyxStrokeStyle

    /** NeoFountainPenV2Wrapper — pressure-sensitive width. */
    data object Fountain : OnyxStrokeStyle

    /** NeoBrushPenWrapper. */
    data object Brush : OnyxStrokeStyle

    /** Flat band darkening what is under it (drawMarkerStroke). */
    data object Marker : OnyxStrokeStyle

    /** Stamps a texture with many small bitmaps. All the other pens draw shapes. */
    sealed interface Textured : OnyxStrokeStyle

    /** NeoCharcoalPenWrapper — textured pencil (charcoal V1). */
    data class Charcoal(val tiltEnabled: Boolean) : Textured

    /** NeoCharcoalPenV2Wrapper — charcoal V2 texture. */
    data class CharcoalV2(val tiltEnabled: Boolean) : Textured

    /** NeoSquarePen — chisel/calligraphy nib at a fixed angle (degrees). */
    data class Calligraphy(val angle: Float) : OnyxStrokeStyle
}

/**
 * How a persisted stroke becomes pixels, per rendering backend. Currently carries only the Onyx
 * style; the app-backend side (perfect-freehand `OutlineOptions` presets) has no field yet.
 *
 * @property worthRecording Whether running the pen takes so much longer than drawing a
 *   [StrokeRecording] that a view keeps one of each stroke ([StrokeRecorder]). Such a pen must be
 *   safe to run on several threads, and draw a stroke the same wherever it lies; only the grains of
 *   a texture may fall differently.
 */
data class StrokeStyle(
    val onyx: OnyxStrokeStyle,
    val worthRecording: Boolean = false,
)

/**
 * Pen -> StrokeStyle, keyed by the `stroke.pen` persisted in the DB. Serves the
 * renderers (page load, scroll, undo — no toolbar exists in those code paths); the
 * toolbar references pens by the same enum but never reads this registry.
 *
 * Adding a stroke-producing pen = one entry here (plus its toolbar element); the
 * renderers need no edits. [StrokeStyleRegistryTest] fails if an entry is missing.
 */
object StrokeStyleRegistry {

    private val styles: Map<Pen, StrokeStyle> = mapOf(
        Pen.BALLPEN to StrokeStyle(OnyxStrokeStyle.BallPen),
        Pen.REDBALLPEN to StrokeStyle(OnyxStrokeStyle.BallPen),
        Pen.GREENBALLPEN to StrokeStyle(OnyxStrokeStyle.BallPen),
        Pen.BLUEBALLPEN to StrokeStyle(OnyxStrokeStyle.BallPen),
        Pen.FOUNTAIN to StrokeStyle(OnyxStrokeStyle.Fountain, worthRecording = true),
        // Slow too, but a recording of it takes nearly as long to draw.
        Pen.BRUSH to StrokeStyle(OnyxStrokeStyle.Brush),
        Pen.MARKER to StrokeStyle(OnyxStrokeStyle.Marker),
        Pen.PENCIL to StrokeStyle(OnyxStrokeStyle.Charcoal(tiltEnabled = true), worthRecording = true),
        Pen.CHARCOAL to StrokeStyle(OnyxStrokeStyle.CharcoalV2(tiltEnabled = true), worthRecording = true),
        Pen.CALLIGRAPHY to StrokeStyle(OnyxStrokeStyle.Calligraphy(angle = 45f), worthRecording = true),
        // Pen.DASHED intentionally absent: erase-indicator only, never persisted as ink.
    )

    /** Null for pens that produce no persisted ink (DASHED). */
    fun forPen(pen: Pen): StrokeStyle? = styles[pen]
}
