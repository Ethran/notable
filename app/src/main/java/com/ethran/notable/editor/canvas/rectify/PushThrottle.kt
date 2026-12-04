package com.ethran.notable.editor.canvas.rectify

/**
 * When a line or shape that follows the pen is worth pushing again. Each push is one EPD
 * transaction, and pushing every pen move hangs the panel.
 *
 * Two speeds: a real move is shown quickly, a fine one is still shown, only less often. The fine
 * one is what makes a slow drag precise; its longer interval bounds what the tremor of a pen held
 * still can cost.
 */
data class PushThrottle(
    /** Movement since the last push that is shown at most every [intervalMs]. */
    val moveMm: Float = 0.5f,
    val intervalMs: Long = 50,
    /** Movement since the last push that is shown at most every [fineIntervalMs]. */
    val fineMoveMm: Float = 0.15f,
    val fineIntervalMs: Long = 150,
) {
    fun resolve(pxPerMm: Float) = PushThrottlePx(
        movePx = moveMm * pxPerMm,
        intervalMs = intervalMs,
        fineMovePx = fineMoveMm * pxPerMm,
        fineIntervalMs = fineIntervalMs,
    )
}

/** [PushThrottle] with distances in screen pixels. */
data class PushThrottlePx(
    val movePx: Float,
    val intervalMs: Long,
    val fineMovePx: Float,
    val fineIntervalMs: Long,
) {
    /** True when a push is worth it, [movedPx] and [elapsedMs] after the last one. */
    fun isDue(movedPx: Float, elapsedMs: Long): Boolean =
        (movedPx >= movePx && elapsedMs >= intervalMs) ||
            (movedPx >= fineMovePx && elapsedMs >= fineIntervalMs)
}
