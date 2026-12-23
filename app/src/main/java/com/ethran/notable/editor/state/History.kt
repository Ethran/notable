package com.ethran.notable.editor.state

import android.graphics.Rect
import android.os.SystemClock
import com.ethran.notable.R
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.utils.imageBoundsInt
import com.ethran.notable.editor.utils.strokeBounds
import com.ethran.notable.utils.logCallStack
import dagger.assisted.Assisted
import dagger.assisted.AssistedFactory
import dagger.assisted.AssistedInject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val MAX_UNDO_STEPS: Int = 20 // Maximum number of operations stored in the undo/redo history.
private const val MAX_PAGES_WITH_HISTORY: Int = 3
// Strokes drawn less than this apart are undone together.
private const val GROUP_DRAWN_STROKES_MS: Long = 150

sealed class Operation {
    data class DeleteStroke(val strokeIds: List<String>) : Operation()
    data class AddStroke(val strokes: List<Stroke>) : Operation()

    /** Removes [removedIds] and adds [added] in one edit, so no save holds only half of it. */
    data class ReplaceStrokes(val removedIds: List<String>, val added: List<Stroke>) : Operation()
    data class AddImage(val images: List<Image>) : Operation()
    data class DeleteImage(val imageIds: List<String>) : Operation()

    // In-place update of existing entities (same ids): move, resize, recolour, … Its inverse is
    // another Update carrying the previous values, so undo/redo never delete-then-reinsert the same
    // id (which raced to a UNIQUE(Image.id) crash).
    data class UpdateStroke(val strokes: List<Stroke>) : Operation()
    data class UpdateImage(val images: List<Image>) : Operation()
}

typealias OperationBlock = List<Operation>

enum class UndoRedoType {
    Undo,
    Redo
}

/** One undo or redo step. [number] orders the steps of all pages as the edits were made; undone and redone, a step keeps it. */
private class Step(val number: Long, val operations: OperationBlock)

private class PageHistory {
    val undoList = mutableListOf<Step>()
    val redoList = mutableListOf<Step>()
}

/**
 * Undo and redo for the page shown, or, in a notebook's strip, for all of its pages in the order
 * the edits were made. Each page has a history of its own, so undo never applies one page's
 * operations to another. Only the [MAX_PAGES_WITH_HISTORY] pages most recently edited or undone on
 * keep theirs.
 */
class History @AssistedInject constructor(
    @Assisted private val pageView: PageView,
    private val appEventBus: AppEventBus
) {
    private val pageModel = pageView

    // In access order, so the eldest entry is the page least recently used.
    private val pageHistories =
        object : LinkedHashMap<String, PageHistory>(MAX_PAGES_WITH_HISTORY + 1, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PageHistory>) =
                size > MAX_PAGES_WITH_HISTORY
        }

    // The step of the strokes drawn last, and when the latest of them was drawn.
    private var drawingStep: Operation.DeleteStroke? = null
    private var lastDrawnAt = 0L

    private var lastStepNumber = 0L

    // The time a stroke is drawn at; tests replace it.
    internal var clock: () -> Long = SystemClock::uptimeMillis

    // In a strip a step may wait for its page to load, and the next one waits for it.
    private val movingInStrip = Mutex()

    private suspend fun moveHistory(type: UndoRedoType) {
        if (!pageView.showsStrip) return moveShownPage(type)
        movingInStrip.withLock {
            val pageId = pageToMove(type)
            if (pageId == null) moveShownPage(type) else pageView.withFocusOn(pageId) { moveShownPage(type) }
        }
    }

    private suspend fun moveShownPage(type: UndoRedoType) {
        // A step reads and writes the page's strokes, so it waits until they are loaded.
        if (!pageView.isPageDataLoaded) return
        val zoneAffected = undoRedo(type = type)
        if (zoneAffected != null) {
            // In a strip the step may have changed a page the user has scrolled away from.
            if (!pageView.reveal(zoneAffected)) pageModel.drawAreaPageCoordinates(zoneAffected)
            //moved to refresh after drawing
            CanvasEventBus.refreshUi.emit(Unit)
        } else {
            val message = when (type) {
                UndoRedoType.Undo -> pageView.context.getString(R.string.no_undo_to_perform)
                UndoRedoType.Redo -> pageView.context.getString(R.string.no_redo_to_perform)
            }
            appEventBus.emit(AppEvent.ActionHint(message, 3000))
        }
    }

    suspend fun undo() = moveHistory(UndoRedoType.Undo)

    suspend fun redo() = moveHistory(UndoRedoType.Redo)

    /**
     * The page of the strip shown that the next undo or redo is for: that of the edit made last, or
     * of the one undone last. Null if there is none.
     */
    private fun pageToMove(type: UndoRedoType): String? {
        val pages = pageHistories.entries.filter { pageView.shows(it.key) }
        return when (type) {
            UndoRedoType.Undo -> pages.filter { it.value.undoList.isNotEmpty() }
                .maxByOrNull { it.value.undoList.last().number }
            // Steps are undone from the newest back, so the one undone last is the oldest.
            UndoRedoType.Redo -> pages.filter { it.value.redoList.isNotEmpty() }
                .minByOrNull { it.value.redoList.last().number }
        }?.key
    }

    private fun treatOperation(operation: Operation): Pair<Operation, Rect> {
        when (operation) {
            is Operation.AddStroke -> {
                pageModel.addStrokes(operation.strokes)
                return Operation.DeleteStroke(strokeIds = operation.strokes.map { it.id }) to strokeBounds(
                    operation.strokes
                )
            }

            is Operation.DeleteStroke -> {
                val strokes = pageModel.getStrokes(operation.strokeIds).filterNotNull()
                pageModel.removeStrokes(operation.strokeIds)
                return Operation.AddStroke(strokes = strokes) to strokeBounds(strokes)
            }

            is Operation.ReplaceStrokes -> {
                val removed = pageModel.getStrokes(operation.removedIds).filterNotNull()
                pageModel.replaceStrokes(operation.removedIds, operation.added)
                return Operation.ReplaceStrokes(operation.added.map { it.id }, removed) to
                        strokeBounds(removed + operation.added)
            }

            is Operation.AddImage -> {
                pageModel.addImage(operation.images)
                return Operation.DeleteImage(imageIds = operation.images.map { it.id }) to imageBoundsInt(
                    operation.images
                )
            }

            is Operation.DeleteImage -> {
                val images = pageModel.getImages(operation.imageIds).filterNotNull()
                pageModel.removeImages(operation.imageIds)
                return Operation.AddImage(images = images) to imageBoundsInt(images)
            }

            is Operation.UpdateStroke -> {
                // Snapshot current values first — that's the inverse. Then apply the new values.
                val previous = pageModel.getStrokes(operation.strokes.map { it.id }).filterNotNull()
                pageModel.updateStrokes(operation.strokes)
                return Operation.UpdateStroke(strokes = previous) to
                        strokeBounds(operation.strokes + previous)
            }

            is Operation.UpdateImage -> {
                val previous = pageModel.getImages(operation.images.map { it.id }).filterNotNull()
                pageModel.updateImages(operation.images)
                return Operation.UpdateImage(images = previous) to
                        imageBoundsInt(operation.images + previous)
            }
        }
    }

    private fun undoRedo(type: UndoRedoType): Rect? {
        val history = pageHistories[pageView.currentPageId] ?: return null
        val originList =
            if (type == UndoRedoType.Undo) history.undoList else history.redoList
        val targetList =
            if (type == UndoRedoType.Undo) history.redoList else history.undoList

        if (originList.isEmpty()) return null

        val step = originList.removeAt(originList.lastIndex)
        val revertOperations = mutableListOf<Operation>()
        val zoneAffected = Rect()
        for (operation in step.operations) {
            val (cancelOperation, thisZoneAffected) = treatOperation(operation = operation)
            revertOperations.add(cancelOperation)
            zoneAffected.union(thisZoneAffected)
        }
        targetList.add(Step(step.number, revertOperations.reversed()))

        // update the affected zone
        return zoneAffected
    }

    /**
     * Records drawing [stroke] on its page. It joins the step of the strokes drawn just before it,
     * if that step is still the last one, so a word written quickly is undone at once.
     */
    fun addDrawnStroke(stroke: Stroke) {
        val now = clock()
        val undoList = pageHistories[stroke.pageId]?.undoList
        val open = drawingStep
        val last = undoList?.lastOrNull()
        drawingStep = if (
            last != null && open != null && last.operations.singleOrNull() === open &&
            now - lastDrawnAt < GROUP_DRAWN_STROKES_MS
        ) {
            Operation.DeleteStroke(open.strokeIds + stroke.id)
                .also { undoList[undoList.lastIndex] = Step(last.number, listOf(it)) }
        } else {
            Operation.DeleteStroke(listOf(stroke.id))
                .also { addOperationsToHistory(stroke.pageId, listOf(it)) }
        }
        lastDrawnAt = now
    }

    /** Records [operations], made on [pageId], in that page's history. */
    fun addOperationsToHistory(pageId: String, operations: OperationBlock) {
        if (operations.isEmpty()) {
            logCallStack("History: No operations to add to history")
            return
        }
        val history = pageHistories.getOrPut(pageId) { PageHistory() }
        history.undoList.add(Step(++lastStepNumber, operations))
        if (history.undoList.size > MAX_UNDO_STEPS) history.undoList.removeAt(0)
        // A strip has one line of edits, so what was undone on its other pages can't come back either.
        if (pageView.showsStrip) pageHistories.values.forEach { it.redoList.clear() }
        else history.redoList.clear()
    }

    @AssistedFactory
    interface Factory {
        fun create(pageView: PageView): History
    }
}