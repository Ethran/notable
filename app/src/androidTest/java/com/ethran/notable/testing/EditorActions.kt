package com.ethran.notable.testing

import android.graphics.Rect
import androidx.compose.ui.geometry.Offset
import com.ethran.notable.editor.PageMove
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.SelectionAction
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.utils.Eraser
import com.ethran.notable.utils.AppResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds

/** Before any action but those for what is selected, that is put down. */
internal val PUT_DOWN = EditorAction("put down", onSelection = true) {
    val count = notebook.contentCountPutDown()
    tower.dropSelection()
    promise("no ink is lost or doubled") { contentCount() == count }
}

/**
 * What a hand, a sync or the system does to an open editor. **A new tool or gesture needs an entry here and no more:**
 * `RandomEditingTest` tries it together with all others, on single pages and on strips of pages, one after another and all
 * at once, and checks what has to hold whatever was done ([RandomEditing]).
 *
 * An entry goes through the same doors as the app. It changes ink in [Turn.edit], or in [Turn.onSelection] what is selected.
 */
internal val EDITOR_ACTIONS: List<EditorAction> = listOf(
    EditorAction("write", share = 6) {
        val pen = notebook.strokesIn(listOf(from, to))
        // Not to the pixel: a page is drawn on whole ones, so ink can be half of one beside the pen.
        if (edit { write(from, to) }) promise("ink where the pen was") { pen.all { it[it.size / 2].run { isInkAt(x, y) } } }
    },
    EditorAction("erase", share = 2) { edit { erase(from, to) } },
    EditorAction("erase with the lasso") { edit { eraseIn(around) } },
    EditorAction("trim") { edit { erase(from, to, from.first to to.second, eraser = Eraser.TRIM) } },

    EditorAction("select and drag", share = 4, selects = true) {
        edit { if (select(around).isNotEmpty()) moveSelection(random.nextInt(-80, 80), random.nextInt(-300, 300) * random.nextInt(1, 6)) }
    },
    EditorAction("duplicate", onSelection = true) {
        val before = notebook.contentCountPutDown()
        val copies = notebook.selection.selection?.content?.ids?.size ?: 0
        if (onSelection(SelectionAction.Duplicate)) promise("there is one more of each") { contentCountPutDown() == before + copies }
    },
    EditorAction("resize", onSelection = true) { val _ = onSelection(SelectionAction.Resize(listOf(-20, 30).random(random))) },
    EditorAction("copy", onSelection = true) { val _ = onSelection(SelectionAction.Copy) },
    EditorAction("cut", onSelection = true) { val _ = onSelection(SelectionAction.Cut) },
    EditorAction("delete", onSelection = true) { val _ = onSelection(SelectionAction.Delete) },
    PUT_DOWN,
    EditorAction("paste", share = 2, selects = true) { edit { tower.selection.paste() } },

    EditorAction("undo", share = 2, isHistory = true) { tower.undo() },
    EditorAction("redo", isHistory = true) { tower.redo() },

    EditorAction("scroll", share = 6) {
        notebook.drag(y = (to.second - from.second) * 3, x = to.first - from.first, steps = random.nextInt(1, 6))
    },
    EditorAction("zoom", share = 2) {
        val token = tower.beginTransform()
        repeat(3) {
            tower.requestTransform(token, Offset(3.3f, -8.7f), .8f + random.nextFloat() * .45f, from.run { Offset(first.toFloat(), second.toFloat()) })
            delay(8.milliseconds)
        }
        tower.settleTransform(token)
    },
    EditorAction("reset the zoom") { tower.resetZoomAndScroll() },
    EditorAction("turn to a page", share = 2) { notebook.model.changePage(page) },
    EditorAction("turn back") { notebook.model.goToPreviousPage() },
    EditorAction("pick a page in QuickNav") { CanvasEventBus.changePage.emit(PageRequest.to(page, PageMove.PICK)) },
    EditorAction("return in QuickNav") { CanvasEventBus.changePage.emit(PageRequest.to(page, PageMove.RETURN)) },
    EditorAction("preview a page", share = 2) { page.let { withContext(Dispatchers.IO) { notebook.view.firstBitmap(it) } } },

    EditorAction("turn the device") { SIZES.random(random).let { [width, height] -> notebook.editor.resize(width, height) } },
    EditorAction("run short of memory", share = 2) { notebook.dropFromMemory(page) },
    EditorAction("save") { assertTrue("saved", notebook.data.pageSaver.saveAll() is AppResult.Success) },
    EditorAction("bring other pages", share = 5, changesPages = true) {
        val kind = random.nextInt(5)
        val at = random.nextFloat()
        notebook.changePages {
            when {
                kind < 2 && size > 3 -> removeAt((at * size).toInt())
                kind < 4 -> add((at * (size + 1)).toInt(), "new-${random.nextInt()}")
                else -> removeAt(size - 1).let { last -> add((at * (size + 1)).toInt(), last) }
            }
        }
    },
)

/**
 * @property share How often it is done, next to the others.
 * @property selects Something is selected after it, if there was anything.
 * @property onSelection It goes on with what is selected ([PUT_DOWN]).
 * @property isHistory It goes back or forth itself, so undo isn't the way back from it.
 * @property changesPages It is for a notebook whose pages come and go.
 */
internal class EditorAction(
    val name: String, val share: Int = 1, val selects: Boolean = false, val onSelection: Boolean = false,
    val isHistory: Boolean = false, val changesPages: Boolean = false, val act: suspend Turn.() -> Unit,
)

/** One time that [action] is done. All that is random about it comes from its [seed]: it is the same whatever was done before. */
internal class Turn(val action: EditorAction, seed: Int) {
    lateinit var editing: RandomEditing
    val notebook get() = editing.notebook
    val tower get() = notebook.tower

    val random = Random(seed)
    val from: Place = random.nextInt(VIEW_WIDTH) to random.nextInt(VIEW_HEIGHT)
    val to: Place = from.first + random.nextInt(-250, 250) to from.second + random.nextInt(-400, 400)
    val around = from.let { [x, y] -> random.nextInt(60, 250).let { Rect(x - it, y - it, x + it, y + it) } }
    private val pageAt = random.nextFloat()
    private val penDownMs = random.nextLong(30)

    /** One of the pages there are by now. */
    val page: String get() = notebook.pages.let { it[(pageAt * it.size).toInt()] }

    /** What the action itself promises. It can be told only if nothing else is going on. */
    var promises = emptyList<Pair<String, suspend TestNotebook.() -> Boolean>>()
        private set

    fun promise(what: String, isKept: suspend TestNotebook.() -> Boolean) { promises += what to isKept }

    /** Before it is done once more. */
    fun forget() { promises = emptyList() }

    /**
     * The pen goes down now and up a little later, and then makes [change]: if what it began on is still shown, and takes
     * ink. Returns whether it did.
     */
    suspend fun edit(change: TestNotebook.() -> Unit): Boolean {
        val showing = notebook.view.currentShowing
        if (!editing.takesInk()) return false
        delay(penDownMs.milliseconds)
        if (showing != notebook.view.currentShowing || !editing.takesInk()) return false
        editing.countEdit()
        notebook.change()
        return true
    }

    /** Does [what] to what is selected, if anything is. Returns whether it did. */
    fun onSelection(what: SelectionAction): Boolean {
        if (notebook.selection.selection == null || !editing.hasUndoLeft()) return false
        editing.countEdit()
        tower.selection.onAction(what)
        return true
    }

    override fun toString() = "${action.name} (from $from to $to, page ${(pageAt * 100).toInt()}% down)"
}

private val SIZES = listOf(VIEW_WIDTH to VIEW_HEIGHT, VIEW_HEIGHT to VIEW_WIDTH, 640 to 900)
