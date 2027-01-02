package com.ethran.notable.editor.state

import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.applyEdit
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.editor.utils.Pen
import org.junit.Assert.assertEquals
import org.junit.Ignore
import org.junit.Test
import kotlin.random.Random

private val noPoints = emptyList<StrokePoint>().toStrokePoints()

private fun stroke(id: String, pageId: String, top: Int = 0) = Stroke(
    id = id, size = 1f, pen = Pen.BALLPEN, top = top.toFloat(), bottom = top + 1f, left = 0f, right = 1f,
    points = noPoints, pageId = pageId,
)

/**
 * Pages edited, undone and redone with the app's own [applyEdit] and [UndoSteps]. After each step a page must have
 * the strokes it had in that state, which the test keeps as plain lists.
 */
class EditAndUndoTest {
    @Test(timeout = 5000)
    fun `random edits, undone and redone, give each page the strokes it had`() =
        repeat(200) { seed -> Session(seed, inOrder = false).run() }

    @Ignore("#470")
    @Test(timeout = 5000)
    fun `random edits, undone and redone, give each page the order it had`() =
        repeat(200) { seed -> Session(seed, inOrder = true).run() }

    @Ignore("#470")
    @Test
    fun `an erased stroke comes back under the one drawn over it`() {
        val page = EditedPage("A")
        val red = stroke("red", "A")
        page.applyEdit(PageEdit(added = PageContent(listOf(red))))
        page.applyEdit(PageEdit(added = PageContent(listOf(stroke("blue", "A")))))
        val erased = page.applyEdit(PageEdit(removed = PageContent(listOf(red))))
        page.applyEdit(erased.inverse)
        assertEquals(listOf("red", "blue"), page.strokes.map { it.id })
    }
}

/** A page's [strokes] as the app keeps them, next to the states that it should go through. */
private class EditedPage(val id: String) {
    var strokes = emptyList<Stroke>()
        private set

    private val states = mutableListOf(emptyList<Stroke>())
    private var now = 0
    val expected: List<Stroke> get() = states[now]

    /** As [com.ethran.notable.data.PageDataManager.applyEdit]. */
    fun applyEdit(edit: PageEdit): PageEdit {
        val applied = strokes.applyEdit(edit.removed.strokes, edit.added.strokes, complete = true, Stroke::id)
        strokes = applied.items
        return PageEdit(PageContent(applied.removed), PageContent(applied.added))
    }

    /** An edit should give the page [strokes]. Nothing can be redone after it, and 60 edits can be undone. */
    fun expect(strokes: List<Stroke>) {
        states.subList(now + 1, states.size).clear()
        states += strokes
        if (states.size > 61) states.removeAt(0)
        now = states.lastIndex
    }

    /** An undo ([by] = -1) or redo (1) should go to the state next to this one. Returns whether there is one. */
    fun expectMove(by: Int): Boolean {
        val exists = now + by in states.indices
        if (exists) now += by
        return exists
    }
}

/** One run of random edits on two pages. The same [seed] makes the same ones. */
private class Session(private val seed: Int, private val inOrder: Boolean) {
    private val random = Random(seed)
    private val steps = UndoSteps()
    private val pages = listOf(EditedPage("A"), EditedPage("B"))
    private val log = mutableListOf<String>()
    private var strokesMade = 0
    private var nowMs = 0L

    fun run() {
        repeat(60) { step(pages.random(random)) }
        for (page in pages) {
            while (undo(page)) Unit
            while (redo(page)) Unit
        }
    }

    private fun step(page: EditedPage) {
        val chosen = page.expected.map { it.id }.filter { random.nextInt(4) == 0 }.toSet()
        when (random.nextInt(12)) {
            0, 1, 2 -> undo(page)
            3, 4 -> redo(page)
            5 -> if (chosen.isNotEmpty()) move(page, chosen)
            6 -> if (chosen.isNotEmpty()) erase(page, chosen)
            7 -> if (chosen.isNotEmpty()) scribbleOver(page, chosen)
            8 -> if (chosen.isNotEmpty()) trim(page, chosen)
            9 -> if (chosen.isNotEmpty()) duplicate(page, chosen)
            else -> write(page)
        }
    }

    /** A word of one to three strokes, drawn quickly enough to be undone at once. */
    private fun write(page: EditedPage) {
        val word = List(random.nextInt(1, 4)) { newStroke(page) }
        nowMs += 1000
        for (stroke in word) {
            steps.addStroke(page.id, page.applyEdit(PageEdit(added = PageContent(listOf(stroke)))), nowMs)
            nowMs += 100
        }
        page.expect(page.expected + word)
        check(page, "write ${word.names()}")
    }

    private fun move(page: EditedPage, ids: Set<String>) {
        val by = random.nextInt(1, 50)
        fun Stroke.moved() = copy(top = top + by, bottom = bottom + by)
        val lifted = page.strokes.filter { it.id in ids }
        steps.add(page.id, page.applyEdit(PageEdit(PageContent(lifted), PageContent(lifted.map { it.moved() }))))
        page.expect(page.expected.map { if (it.id in ids) it.moved() else it })
        check(page, "move $ids by $by")
    }

    private fun erase(page: EditedPage, ids: Set<String>) {
        steps.add(page.id, page.applyEdit(PageEdit(removed = PageContent(page.strokes.filter { it.id in ids }))))
        page.expect(page.expected.filterNot { it.id in ids })
        check(page, "erase $ids")
    }

    /** As [History.commitScribble]: the first undo brings back what it erased, with the scribble on it. */
    private fun scribbleOver(page: EditedPage, ids: Set<String>) {
        val applied = page.applyEdit(PageEdit(removed = PageContent(page.strokes.filter { it.id in ids })))
        val scribble = newStroke(page)
        val drawn = PageContent(listOf(scribble))
        steps.add(page.id, PageEdit(added = drawn))
        steps.add(page.id, applied + PageEdit(removed = drawn))
        page.expect(page.expected + scribble)
        page.expect(page.expected.filterNot { it.id in ids || it == scribble })
        check(page, "scribble ${scribble.id} over $ids")
    }

    /** Leaves up to two pieces of each stroke, in its place. Their ids sort as they lie in it. */
    private fun trim(page: EditedPage, ids: Set<String>) {
        val pieces = ids.associateWith { id -> List(random.nextInt(3)) { stroke("$id.$it", page.id) } }
        val trimmed = page.strokes.filter { it.id in ids }
        steps.add(page.id, page.applyEdit(PageEdit(PageContent(trimmed), PageContent(trimmed.flatMap { pieces.getValue(it.id) }))))
        page.expect(page.expected.flatMap { pieces[it.id] ?: listOf(it) })
        check(page, "trim $ids to ${pieces.values.flatten().names()}")
    }

    private fun duplicate(page: EditedPage, ids: Set<String>) {
        val copies = List(ids.size) { newStroke(page) }
        steps.add(page.id, page.applyEdit(PageEdit(added = PageContent(copies))))
        page.expect(page.expected + copies)
        check(page, "duplicate $ids as ${copies.names()}")
    }

    private fun undo(page: EditedPage): Boolean {
        val exists = page.expectMove(by = -1)
        return (steps.undo(page.id, { true }, page::applyEdit) != null).also { check(page, "undo", exists, it) }
    }

    private fun redo(page: EditedPage): Boolean {
        val exists = page.expectMove(by = 1)
        return (steps.redo(page.id, { true }, page::applyEdit) != null).also { check(page, "redo", exists, it) }
    }

    private fun newStroke(page: EditedPage) = stroke("s${strokesMade++}", page.id, top = random.nextInt(100))

    /** Both pages must be as expected after [step]: also the one that it wasn't made on. */
    private fun check(page: EditedPage, step: String, expectedToMove: Boolean = true, moved: Boolean = true) {
        log += "${page.id}: $step"
        val report = (listOf("seed $seed, ${log.size} steps:") + log).joinToString("\n")
        assertEquals("anything to do? $report", expectedToMove, moved)
        for (each in pages) assertEquals("page ${each.id}, $report", describe(each.expected), describe(each.strokes))
    }

    private fun describe(strokes: List<Stroke>) = strokes.names().let { if (inOrder) it else it.sorted() }
    private fun List<Stroke>.names() = map { "${it.id}@${it.top.toInt()}..${it.bottom.toInt()}" }
}
