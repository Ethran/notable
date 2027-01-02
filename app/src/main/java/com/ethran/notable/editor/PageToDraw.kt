package com.ethran.notable.editor

import android.graphics.Rect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.editor.notebook.StripToDraw

/** A [page] whose ink is drawn at [viewport], in a view of [viewSize]. */
internal class DrawnPage(val page: OpenPage, val viewport: PageViewport, viewSize: IntSize) {
    /** The part of the page that the view shows, in page coordinates. */
    val areaInView: Rect = viewport.toPage(Rect(0, 0, viewSize.width, viewSize.height))
}

/**
 * What a draw of [page] at [viewport] goes by, and what is prepared for it, in a view of [viewSize]. Taken on the main
 * thread in one go, so that work on another thread keeps to it when the view turns to another page meanwhile.
 */
internal class PageToDraw(
    val page: OpenPage,
    val viewport: PageViewport,
    val viewSize: IntSize,
    /** The notebook's strip around [page], the one in focus; null for a page by itself. */
    val strip: StripToDraw?,
    /** Whether the page's content shows on the strips around its sheet too. A notebook's strip always shows it. */
    val drawBesideSheet: Boolean,
    /** The ids of the ink an open selection has lifted off the page: the page is drawn without it. */
    val liftedIds: Set<String>,
) {
    /** The part of [page] that the view shows, in its coordinates. */
    val areaInView: Rect get() = viewport.toPage(Rect(0, 0, viewSize.width, viewSize.height))

    /** The pages whose ink is drawn. */
    val pages: List<DrawnPage> = strip?.loadedPages ?: listOf(DrawnPage(page, viewport, viewSize))
}
