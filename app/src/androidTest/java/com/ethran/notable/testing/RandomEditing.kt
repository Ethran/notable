package com.ethran.notable.testing

import com.ethran.notable.data.PageContent
import com.ethran.notable.editor.state.ClipboardStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import org.junit.Assert.assertTrue
import java.util.concurrent.ThreadLocalRandom
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

// For each page or strip fewer than can be undone, as some edits are two steps.
private const val MAX_EDITS = 25

// A view keeps the undo steps of three pages, or strips.
private const val EDITED_PAGES = 3

/**
 * Does [turns] of [EDITOR_ACTIONS] in an open [notebook] and checks the rules of the editor. They say what is right for
 * whoever writes, not how the app does it, so a change inside the app doesn't break them:
 *
 * 1. The screen shows what a new drawing of it shows.
 * 2. All ink is saved, and is there once.
 * 3. Undo takes every change back, and redo makes it again.
 * 4. Once nothing goes on any more, the page takes the pen, and page commands go to one that is on the screen.
 *
 * At its end [inNotebook] adds that no page is held for ever.
 */
internal class RandomEditing(val notebook: TestNotebook, private val turns: List<Turn>) {
    private val edits = HashMap<String, Int>()
    private val done = mutableListOf<String>()
    private val view get() = notebook.view

    init {
        for (turn in turns) {
            turn.editing = this
            turn.forget()
        }
        // Not what another test copied.
        ClipboardStore.set(PageContent(listOf(notebook.stroke(notebook.pages.first(), 100 to 100, 300 to 200, id = "copied"))))
    }

    // The edge of a photo or of the paper may be off by a pixel or two.
    private suspend fun checkPicture(moment: String) = notebook.checkPicture(moment, ignoredLinePx = 2)

    private fun describe() = "after:\n" + done.joinToString("\n").ifEmpty { "nothing" } + "\n${notebook.describeView()}"

    fun hasUndoLeft(): Boolean = edits.getOrDefault(view.undoScope, 0) < MAX_EDITS
    fun countEdit() {
        edits.merge(view.undoScope, 1, Int::plus)
    }

    fun takesInk(): Boolean = view.pageReady && notebook.selection.selection == null && hasUndoLeft() &&
        (view.showsStrip || view.currentPageId in notebook.pages.take(EDITED_PAGES))

    /** One after another, each with a look at the rules. */
    suspend fun oneAfterAnother() {
        var content = notebook.allContent()
        suspend fun step(turn: Turn) {
            done += "$turn"
            turn.act()
            for ([what, isKept] in turn.promises) assertTrue("$what, ${describe()}", notebook.isKept())
            rest()
            checkPicture(describe())
            // Until it is put down, what is selected is on no page.
            if (notebook.selection.selection != null) return
            val before = content
            content = notebook.allContent()
            if (content == before || turn.action.isHistory) return
            var steps = 0
            while (notebook.allContent() != before && steps++ < 3) moveBy { notebook.tower.undo() }
            assertSameContent("undo takes it back, ${describe()}", before, notebook.allContent())
            checkPicture("undone, ${describe()}")
            repeat(steps) { moveBy { notebook.tower.redo() } }
            assertSameContent("redo makes it again, ${describe()}", content, notebook.allContent())
            checkPicture("redone, ${describe()}")
        }
        fun isSelecting() = notebook.selection.selection != null
        for (turn in turns) {
            if (isSelecting() && !turn.action.onSelection) step(putDown())
            if (isSelecting() || !turn.action.onSelection) step(turn)
        }
        if (isSelecting()) step(putDown())
        checkSaved("at the end")
    }

    private fun putDown() = Turn(PUT_DOWN, seed = 0).also { it.editing = this }

    private suspend fun Turn.act() = action.act(this)

    private suspend fun moveBy(step: () -> Unit) {
        step()
        rest()
    }

    /** Without waiting for anything, while pages load slowly. What lands where depends on the timing, so the end is checked. */
    suspend fun allAtOnce(pauses: Random, pagesChange: Boolean) {
        val start = notebook.allContent()
        coroutineScope {
            for (turn in turns) {
                launch(Dispatchers.Main) {
                    done += "$turn"
                    turn.act()
                }
                delay(pauses.nextLong(if (pauses.nextInt(6) == 0) 150 else 14).milliseconds)
            }
        }
        notebook.tower.dropSelection()
        if (pagesChange) notebook.awaitPagesThereAre()
        checkAll("at the end")
        // What is undone by now is made again, so that [end] is the end of the line.
        goThroughAll { notebook.tower.redo() }
        checkAll("all redone")
        val end = notebook.allContent()
        goThroughAll { notebook.tower.undo() }
        checkAll("all undone")
        // Steps on a page that was deleted are gone with it.
        if (pagesChange) return
        assertSameContent("undone, all is as at the start, ${describe()}", start, notebook.allContent())
        goThroughAll { notebook.tower.redo() }
        assertSameContent("redone, all is as at the end, ${describe()}", end, notebook.allContent())
    }

    /** Undoes or redoes until there is nothing left, on every page that has steps of its own. */
    private suspend fun goThroughAll(step: () -> Unit) {
        for (page in if (view.showsStrip) listOf(view.currentPageId) else notebook.pages.take(EDITED_PAGES)) {
            if (page != view.currentPageId) notebook.turnTo(page)
            val isAtItsEnd = (0..4).any {
                val before = notebook.allContent()
                repeat(MAX_EDITS) { step() }
                rest()
                notebook.allContent() == before
            }
            assertTrue("undo and redo come to an end on $page, ${describe()}", isAtItsEnd)
        }
    }

    private suspend fun checkAll(moment: String) {
        rest()
        for (page in if (view.showsStrip) listOf(view.currentPageId) else notebook.pages) {
            if (page != view.currentPageId) notebook.turnTo(page)
            checkPicture("$moment, ${describe()}")
        }
        checkSaved(moment)
    }

    private suspend fun checkSaved(moment: String) {
        assertSameContent("$moment: all is saved, ${describe()}", notebook.allContent(), notebook.pages.associateWith { notebook.editor.savedContent(it).asSeen() })
    }

    /** Waits until nothing goes on any more. */
    private suspend fun rest() {
        yield() // what was asked for has begun
        notebook.settle(describe())
        assertTrue("the page in focus is on the screen, ${describe()}", notebook.isFocusOnScreen())
    }
}

/** [count] actions, each as often as its share says. Something is mostly done to what is selected, before others put it down. */
internal fun randomTurns(seed: Int, count: Int, pagesChange: Boolean = false): List<Turn> {
    val random = Random(seed)
    val choice = EDITOR_ACTIONS.filter { pagesChange || !it.changesPages }.flatMap { action -> List(action.share) { action } }
    var last: EditorAction? = null
    return List(count) {
        val goesOn = last?.run { selects || onSelection && this != PUT_DOWN } == true && random.nextInt(3) > 0
        val action = (if (goesOn) EDITOR_ACTIONS.filter { it.onSelection } else choice).random(random)
        last = action
        Turn(action, seed = random.nextInt())
    }
}

/**
 * Does [run] with [turns]. If that fails, it is tried again without some of them for up to a minute, and fails with the
 * fewest found that still do, as those tell most.
 */
internal fun failWithFewest(turns: List<Turn>, run: (List<Turn>) -> Unit) {
    fun failureOf(some: List<Turn>) = runCatching { run(some) }.exceptionOrNull()
    var failure = failureOf(turns) ?: return
    val end = System.nanoTime() + 60_000_000_000
    var left = turns
    var size = (left.size + 1) / 2
    while (size > 0 && System.nanoTime() < end) {
        val parts = left.chunked(size)
        val fewer = parts.indices.asSequence().map { without -> parts.filterIndexed { i, _ -> i != without }.flatten() }
            .takeWhile { System.nanoTime() < end }
            .firstOrNull { some -> failureOf(some)?.also { failure = it } != null }
        if (fewer != null) left = fewer
        if (fewer == null || size > left.size) size /= 2
    }
    throw AssertionError("${left.size} of ${turns.size} actions are enough for this: ${failure.message}", failure)
}

/** Page loads take up to [upTo] ms from now on. */
internal fun TestNotebook.loadSlowly(upTo: Long) {
    data.beforePageRead = {
        val slow = ThreadLocalRandom.current()
        delay((if (slow.nextInt(3) == 0) slow.nextLong(upTo) else slow.nextLong(12)).milliseconds)
    }
}
