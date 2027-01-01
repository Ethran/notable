package com.ethran.notable.testing

import android.content.Context
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.PageRequest
import com.ethran.notable.editor.PageView
import com.ethran.notable.ui.SnackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.util.Date

/** An A6-proportioned sheet. */
internal val A6_SHEET = SheetSize(600, 849)

/** An A5-proportioned sheet. */
internal val A5_SHEET = SheetSize(840, 1188)

/**
 * [PageView]s over one [PageDataTestHarness], as the editor builds them, for pages with or without a
 * sheet. [close] closes every view and the data layer.
 */
internal class SheetPageViews(private val context: Context) : AutoCloseable {
    val data = PageDataTestHarness(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val leases = PageLeases(data.pageDataManager)
    private val views = mutableListOf<PageView>()

    /** A page with [sheet] (null: an infinite page), in no notebook; returns its id. */
    suspend fun seedPage(sheet: SheetSize?): String = Page(sheet = sheet).also { data.db.pageDao().create(it) }.id

    /** A notebook of empty pages with [sheets]; returns the ids of the pages. */
    suspend fun seedNotebook(vararg sheets: SheetSize): List<String> {
        val notebook = Notebook(title = "Sheets")
        data.db.notebookDao().create(notebook)
        val pageIds = sheets.map { sheet ->
            Page(notebookId = notebook.id, sheet = sheet).also { data.db.pageDao().create(it) }.id
        }
        data.db.notebookDao().setPageIds(notebook.id, pageIds, Date())
        return pageIds
    }

    /** A view [width] x [height] of [pageId], without the ink in [liftedIds], returned once it shows the page loaded. */
    fun open(
        pageId: String, width: Int, height: Int, onPageShown: (String) -> Unit = {}, onFocusMoved: (PageRequest) -> Unit = {},
        liftedIds: () -> Set<String> = { emptySet() },
    ): PageView {
        // On the main thread, as the app does: it starts to load at once, and may not be shown before it is complete.
        val view = runBlocking(Dispatchers.Main) { create(pageId, width, height, onPageShown, onFocusMoved, liftedIds) }
        awaitShown(view, pageId)
        return view
    }

    /** As [open], on the main thread, and returned before the page is shown. */
    fun create(
        pageId: String, width: Int, height: Int, onPageShown: (String) -> Unit, onFocusMoved: (PageRequest) -> Unit,
        liftedIds: () -> Set<String>,
    ): PageView {
        val view = PageView(
            context = context,
            coroutineScope = scope,
            pageDataManager = data.pageDataManager,
            pageLeases = leases,
            appRepository = data.appRepository,
            initialPageId = pageId,
            viewWidth = width,
            viewHeight = height,
            snackManager = SnackState(),
            onPageShown = onPageShown,
            onFocusMoved = onFocusMoved,
            liftedIds = liftedIds,
        )
        views += view
        return view
    }

    /** The editor has closed [view] itself. */
    fun closed(view: PageView) {
        views -= view
    }

    /** Pages [view] to [pageId] and waits until it shows it loaded. */
    fun show(view: PageView, pageId: String) {
        view.changePage(PageRequest.to(pageId))
        awaitShown(view, pageId)
    }

    private fun awaitShown(view: PageView, pageId: String) = check(
        waitForCondition(10_000) {
            view.currentPageId == pageId && view.isTransformationAllowed && view.isPageDataLoaded
        },
    ) { "The view never showed page $pageId" }

    override fun close() {
        for (view in views) view.disposeOldPage()
        scope.cancel()
        data.close()
    }
}

/** Runs [step] on the main thread, where the editor runs scroll, zoom and resize steps. */
internal suspend fun onMain(step: suspend () -> Unit) = withContext(Dispatchers.Main) { step() }
