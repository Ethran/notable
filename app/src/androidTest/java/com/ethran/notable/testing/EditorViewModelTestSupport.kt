package com.ethran.notable.testing

import android.content.Context
import android.graphics.Rect
import android.os.Looper
import androidx.compose.runtime.snapshots.Snapshot
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.PageSaver
import com.ethran.notable.data.datastore.EditorSettingCacheManager
import com.ethran.notable.data.db.AppDatabase
import com.ethran.notable.data.db.KvRepository
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.data.events.DefaultAppEventBus
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageLeases
import com.ethran.notable.editor.state.History
import com.ethran.notable.editor.state.Selection
import com.ethran.notable.editor.state.SelectionState
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.io.ExportEngine
import com.ethran.notable.io.PageContentRenderer
import com.ethran.notable.sync.SyncOrchestrator
import com.ethran.notable.ui.SnackDispatcher
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/** Builds a real [EditorViewModel] backed by an in-memory Room DB, mocking side-effecting deps. */
internal fun createEditorViewModelForTest(
    context: Context,
    db: AppDatabase,
    pageDataManager: PageDataManager = mockk(relaxed = true),
    pageLeases: PageLeases = PageLeases(pageDataManager),
    appRepository: AppRepository = createAppRepositoryForTest(context, db),
    snackDispatcher: SnackDispatcher = mockk(relaxed = true),
    pageSaver: PageSaver = mockk(relaxed = true),
): EditorViewModel {
    val editorSettingCacheManager = EditorSettingCacheManager(KvRepository(db.kvDao(), context))

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    // Asked as the editor closes, but no notebook here has a file to export to.
    val exportEngine = appRepository.run {
        ExportEngine(
            context, this, pageRepository, bookRepository, PageContentRenderer(context, pageRepository, this),
            DefaultAppEventBus(), pageSaver, Dispatchers.IO, appScope,
        )
    }
    val syncOrchestrator = mockk<SyncOrchestrator>(relaxed = true).also {
        coEvery { it.syncFromPageId(any()) } returns Unit
    }

    val historyFactory = mockk<History.Factory>().also {
        every { it.create(any()) } returns mockk(relaxed = true)
    }

    return EditorViewModel(
        context = context,
        appRepository = appRepository,
        editorSettingCacheManager = editorSettingCacheManager,
        exportEngine = exportEngine,
        pageDataManager = pageDataManager,
        pageLeases = pageLeases,
        pageSaver = pageSaver,
        thumbnailQueue = mockk(relaxed = true),
        syncOrchestrator = syncOrchestrator,
        snackDispatcher = snackDispatcher,
        historyFactory = historyFactory,
        appScope = appScope,
    )
}

internal fun dummyStroke(pageId: String): Stroke {
    val points = listOf(
        StrokePoint(x = 10f, y = 10f, pressure = 1000f),
        StrokePoint(x = 20f, y = 12f, pressure = 1000f),
        StrokePoint(x = 30f, y = 14f, pressure = 1000f),
    )
    return Stroke(
        id = UUID.randomUUID().toString(),
        size = 5f,
        pen = Pen.BALLPEN,
        top = 10f,
        bottom = 14f,
        left = 10f,
        right = 30f,
        points = points.toStrokePoints(),
        pageId = pageId,
    )
}

/** A selection of one stroke. */
internal fun dummySelection(pageId: String): Selection {
    val content = PageContent(listOf(dummyStroke(pageId)))
    val bounds = Rect(10, 10, 30, 14)
    return Selection(pageId, content, lifted = content, bounds, picture = createBitmap(20, 4), isPictureWhole = true)
}

/** Records every write to one of [SelectionState]'s snapshot delegates that happens off the main thread. */
internal class OffMainThreadWriteObserver(
    val queue: ConcurrentLinkedQueue<String>,
    private val onDispose: () -> Unit,
) {
    fun dispose() = onDispose()
}

internal fun observeOffMainThreadWrites(selectionState: SelectionState): OffMainThreadWriteObserver {
    val mainThread = Looper.getMainLooper().thread
    val watchedStates = selectionState.snapshotDelegateStatesForTest()
    val violations = ConcurrentLinkedQueue<String>()
    val handle = Snapshot.registerGlobalWriteObserver { stateObject ->
        if (stateObject in watchedStates && Thread.currentThread() != mainThread) {
            violations.add("write on ${Thread.currentThread().name}")
        }
    }
    return OffMainThreadWriteObserver(violations) { handle.dispose() }
}

/** Polls [condition] on the calling thread until true or [timeoutMs] elapses. */
internal fun waitForCondition(timeoutMs: Long, condition: () -> Boolean): Boolean {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < deadline) {
        if (condition()) return true
        Thread.sleep(20)
    }
    return condition()
}

internal fun SelectionState.snapshotDelegateStatesForTest(): Set<Any> {
    return setOf(
        delegate("firstPageCut\$delegate"),
        delegate("secondPageCut\$delegate"),
        delegate("selection\$delegate"),
    ).filterNotNull().toSet()
}

private fun SelectionState.delegate(fieldName: String): Any? {
    return try {
        val field = javaClass.getDeclaredField(fieldName).apply { isAccessible = true }
        field.get(this)
    } catch (e: Exception) {
        android.util.Log.e("EditorTest", "Could not find delegate field: $fieldName", e)
        null
    }
}
