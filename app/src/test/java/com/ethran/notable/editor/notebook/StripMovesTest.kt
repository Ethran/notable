package com.ethran.notable.editor.notebook

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.FitMode
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.OpenPage
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageViewport
import org.junit.Assert.assertEquals
import org.junit.Test

class StripMovesTest {
    // 0..1000, 1040..2040 and so on, page 2 narrower and page 3 left at [saved]. A view as wide as a page, and as high.
    private fun strip(saved: Int = 0, ids: String = "012345") = NotebookStrip(
        "book", ids.map { "$it" },
        ids.mapIndexed { number, id ->
            val sheet = SheetSize(if (id == '2') 600 else 800, 1000)
            OpenPage("$id", Page(id = "$id", positionY = if (id == '3') saved else 0, sheet = sheet), number)
        },
    )
    private val size = IntSize(800, 1000)

    private fun NotebookStrip.goTo(
        pageId: String, move: PageMove, now: StripViewport? = null, before: StripViewport? = null,
        size: IntSize = this@StripMovesTest.size,
    ) = StripMoves(this, FitMode.FIT_TO_WIDTH, size).viewportFor(pageId, move, now, before)

    private fun NotebookStrip.view(pageId: String, x: Float, y: Float, zoom: Float) =
        StripViewport(layout, placedPage(pageId), PageViewport(Offset(x, y), zoom), size.width, size.height)

    private fun assertAt(pageId: String, x: Float, y: Float, zoom: Float, view: StripViewport) =
        assertEquals(pageId to PageViewport(Offset(x, y), zoom), view.focus.pageId to view.viewport)

    @Test
    fun `the strip opens where the page was left, unless the page is off the screen there`() {
        assertAt("3", 0f, -300f, 1f, strip(saved = -300).goTo("3", PageMove.TURN))
        // Left zoomed out, with the page near the bottom of the screen.
        assertAt("3", 0f, 0f, 1f, strip(saved = -2500).goTo("3", PageMove.TURN))
    }

    @Test
    fun `a page turn keeps the zoom and the place across the pages`() {
        // The narrower page starts 100 further in.
        assertAt("2", 150f, 0f, 2f, strip().run { goTo("2", PageMove.TURN, now = view("1", 250f, 700f, 2f)) })
    }

    @Test
    fun `a page picked shows fitted, from its top or, at the end, as far up as the strip goes`() {
        val now = strip().view("1", 250f, 700f, 2f)
        assertAt("3", 0f, 0f, 1f, strip().goTo("3", PageMove.PICK, now))
        // Two views of its height fit a screen half as wide, so the page before it shows as well.
        val last = strip().goTo("5", PageMove.PICK, now, size = IntSize(400, 1000))
        assertAt("5", 0f, -1000f, .5f, last)
        assertEquals(listOf("4", "5"), last.pagesBetween().map { it.pageId })
    }

    @Test
    fun `the view stays where it was when other pages go, and QuickNav's return brings it back`() {
        val was = strip().view("3", 30f, 700f, 2f)
        assertAt("3", 30f, 700f, 2f, strip(ids = "345").goTo("3", PageMove.STAY, now = was))
        assertAt("4", 30f, 0f, 2f, strip(ids = "01245").goTo("4", PageMove.STAY, now = was))

        val now = strip().view("5", 0f, 0f, 1f)
        assertAt("3", 30f, 700f, 2f, strip().goTo("3", PageMove.RETURN, now, before = was))
        // The tablet was turned since: a view of another size.
        assertAt("3", 0f, 0f, 1.25f, strip().goTo("3", PageMove.RETURN, now, before = was, size = IntSize(1000, 800)))
    }
}
