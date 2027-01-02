package com.ethran.notable.editor.notebook

import android.graphics.Bitmap
import com.ethran.notable.editor.DrawnPage
import com.ethran.notable.editor.OpenPage

/**
 * A notebook's [strip] as [view] shows it, to be drawn, with the pages in memory then ([loadedPageIds]) and the
 * previews of others. Part of a [PageToDraw][com.ethran.notable.editor.PageToDraw]: pages come and go while another thread draws.
 */
internal class StripToDraw(
    private val strip: NotebookStrip,
    val view: StripViewport,
    private val loadedPageIds: Set<String>,
    private val previews: Map<String, Bitmap>,
) {
    fun page(pageId: String): OpenPage = strip.page(pageId)

    /** Whether the page is in memory: only then are its ink and the file of its background drawn. */
    fun isLoaded(pageId: String): Boolean = pageId in loadedPageIds

    /** What is drawn in place of a page that isn't loaded, or null if there is nothing. */
    fun previewOf(pageId: String): Bitmap? = previews[pageId]

    /** The loaded pages, on the screen and next to it, from the top down. */
    val loadedPages: List<DrawnPage> = loadedPageIds.mapNotNull { view.layout[it] }.sortedBy { it.index }
        .map { DrawnPage(strip.page(it.pageId), view.viewportOf(it), view.size, view.isOnScreen(it)) }
}
