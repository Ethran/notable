package com.ethran.notable.editor.canvas

/** What a post of the canvas surface shows. [P] is the bitmap of a preview. */
sealed interface Picture<out P> {
    /** Another page, over the whole surface, while the user looks for one (QuickNav). */
    class Preview<P>(val bitmap: P) : Picture<P> {
        override fun toString() = "Preview"
    }

    /** The page as it is. */
    data object Page : Picture<Nothing>

    /** The page in black and white. Where it is grey or coloured, the screen stays as it was. */
    data object RoughPage : Picture<Nothing>

    /** The page in black and white, with the dots of one [step] of [GhostFade] on it. */
    data class DottedPage(val step: Int) : Picture<Nothing>
}
