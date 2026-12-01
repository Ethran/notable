package com.ethran.notable.editor.canvas.rectify

/**
 * Mutes an axis guide the user keeps pulling away from, so an angle close to it can be drawn: once
 * the shown line has left a guide [escapesToMute] times, that guide alone stops snapping for
 * [cooldownMs]. All state belongs to one gesture; [reset] starts the next.
 *
 * Guides are named as [snapGuide] names them.
 */
internal class SnapCooldown(
    private val now: () -> Long,
    private val cooldownMs: Long,
    private val escapesToMute: Int,
) {
    /** The guide the line on the panel sits on; null: none. */
    private var shownGuide: Int? = null

    /** The guide the pen is in reach of, muted or not; null: none. */
    private var penGuide: Int? = null

    /** How often the line has left each guide since it last was muted. */
    private val escapes = mutableMapOf<Int, Int>()

    /** Muted guides, and when the cooldown of each ends. */
    private val mutedUntil = mutableMapOf<Int, Long>()

    fun reset() {
        shownGuide = null
        penGuide = null
        escapes.clear()
        mutedUntil.clear()
    }

    fun isMuted(guide: Int): Boolean = guide in mutedUntil

    /**
     * The pen moved to where [guide] is in reach. A guide whose cooldown is over snaps again, except
     * while the pen stays in its reach: the line would jump with the pen at rest.
     */
    fun onPenMove(guide: Int?) {
        val time = now()
        val stayedOn = guide.takeIf { it == penGuide }
        mutedUntil.entries.removeAll { (muted, until) -> time >= until && muted != stayedOn }
        penGuide = guide
    }

    /** The panel shows the line snapped to [guide]. Only a snap that was shown can be rejected. */
    fun onShown(guide: Int?) {
        val left = shownGuide
        shownGuide = guide
        if (left == null || left == guide) return

        val count = (escapes[left] ?: 0) + 1
        if (count < escapesToMute) {
            escapes[left] = count
        } else {
            escapes.remove(left)
            mutedUntil[left] = now() + cooldownMs
        }
    }
}
