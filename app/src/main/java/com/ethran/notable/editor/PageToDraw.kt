package com.ethran.notable.editor

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAndroidRect
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.notebook.StripToDraw
import com.ethran.notable.editor.utils.offsetImage

/** A [page] whose ink is drawn at [viewport], in a view of [viewSize]. */
internal class DrawnPage(val page: OpenPage, val viewport: PageViewport, viewSize: IntSize) {
    /** The part of the page that the view shows, in page coordinates. */
    val areaInView: Rect = viewport.toPage(Rect(0, 0, viewSize.width, viewSize.height))

    /** Whether the page's background shows. Of a page next to a strip's view at most ink does, which runs over from it. */
    val isSheetInView: Boolean get() = page.sheet?.let { Rect.intersects(areaInView, it.area.toAndroidRect()) } != false
}

/** The [images] of every page here, in the coordinates of one that the view shows at [viewport]. */
internal inline fun List<DrawnPage>.imagesSeenFrom(viewport: PageViewport, images: (DrawnPage) -> List<Image>): List<Image> = flatMap {
    val offset = viewport.scroll - it.viewport.scroll
    if (offset == Offset.Zero) images(it) else images(it).map { image -> offsetImage(image, offset) }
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
