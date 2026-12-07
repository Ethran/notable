package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.editor.utils.THUMBNAIL_WIDTH
import com.ethran.notable.editor.utils.writeThumbnail
import com.ethran.notable.utils.ensureNotMainThread
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** What [ThumbnailGenerator.ensureThumbnail] found or did. */
enum class ThumbnailResult {
    /** The thumbnail already showed the page as it is. */
    CURRENT,

    /** A thumbnail of the page as it is was written. */
    PUBLISHED,

    /** A thumbnail was written, but the page changed while it was rendered: render it again. */
    SUPERSEDED,

    /** The page doesn't exist (any more); its files are gone. */
    PAGE_GONE,
}

/**
 * A thumbnail to show: [file], told apart from an earlier showing of the same path by [version],
 * which a file rendered again at the same path (a repair) gets anew.
 */
data class Thumbnail(val file: File, val version: Long)

@EntryPoint
@InstallIn(SingletonComponent::class)
interface ThumbnailGeneratorEntryPoint {
    fun thumbnailGenerator(): ThumbnailGenerator
    fun thumbnailQueue(): ThumbnailBackfillQueue
}

/**
 * Renders page thumbnails from the database. Each shows the page as committed at one revision, its
 * edit time in the snapshot rendered ([thumbnailFile]), so it is current exactly when the page
 * still has that revision. Called by [ThumbnailBackfillQueue] only, one page at a time.
 *
 * What to show for a page is [thumbnail]: the newest file on disk until the page has been checked,
 * then the one of the revision the check confirmed.
 */
@Singleton
class ThumbnailGenerator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageContentRenderer: PageContentRenderer,
    private val pageRepository: PageRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationScope applicationScope: CoroutineScope,
) {
    private val log = ShipBook.getLogger("ThumbnailGenerator")
    private val filesDir: File get() = context.filesDir

    // What to show, per page asked about. Pages are few enough to keep for the process's life.
    private val shown = ConcurrentHashMap<String, MutableStateFlow<Thumbnail?>>()
    private val versions = AtomicLong()

    init {
        applicationScope.launch(ioDispatcher) { deleteLegacyThumbnails(filesDir) }
    }

    /** The thumbnail to show for [pageId]; null while it has none. Reads the disk the first time. */
    fun thumbnail(pageId: String): StateFlow<Thumbnail?> {
        ensureNotMainThread("ThumbnailGenerator.thumbnail")
        return stateOf(pageId)
    }

    private fun stateOf(pageId: String): MutableStateFlow<Thumbnail?> =
        shown.computeIfAbsent(pageId) { id ->
            MutableStateFlow(latestThumbnail(filesDir, id)?.let { Thumbnail(it, versions.incrementAndGet()) })
        }

    private fun show(pageId: String, file: File?) {
        stateOf(pageId).value = file?.let { Thumbnail(it, versions.incrementAndGet()) }
    }

    /**
     * Makes sure [pageId] has a thumbnail of its committed content, rendering one if not. Throws if
     * rendering or writing fails; what is shown doesn't change then.
     */
    suspend fun ensureThumbnail(pageId: String): ThumbnailResult = withContext(ioDispatcher) {
        val page = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        val current = thumbnailFile(filesDir, pageId, page.updatedAt.time)
        if (current.exists()) {
            if (stateOf(pageId).value?.file != current) show(pageId, current)
            return@withContext ThumbnailResult.CURRENT
        }

        // One snapshot gives both the pixels and the revision they show.
        val data = pageContentRenderer.loadPageContent(pageId) ?: return@withContext gone(pageId)
        val revision = data.page.updatedAt.time
        val file = thumbnailFile(filesDir, pageId, revision)
        val bitmap = pageContentRenderer.renderPageBitmap(data, RenderTarget.Thumbnail(THUMBNAIL_WIDTH))
        val written = try {
            writeThumbnail(bitmap, file)
        } finally {
            bitmap.recycle()
        }
        check(written) { "Writing the thumbnail of page $pageId failed" }

        // A page deleted meanwhile has its files removed after its record. Checked after the file
        // is in place, so whichever comes second removes it.
        val now = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        deleteThumbnailsExcept(filesDir, pageId, revision)
        show(pageId, file)
        log.d("Thumbnail of page $pageId written at revision $revision")
        if (now.updatedAt.time == revision) ThumbnailResult.PUBLISHED else ThumbnailResult.SUPERSEDED
    }

    /** Deletes [file], a thumbnail of [pageId] that could not be decoded, so it is rendered again. */
    fun discard(pageId: String, file: File) {
        ensureNotMainThread("ThumbnailGenerator.discard")
        file.delete()
        if (stateOf(pageId).value?.file == file) show(pageId, null)
    }

    private fun gone(pageId: String): ThumbnailResult {
        deleteThumbnails(filesDir, pageId)
        show(pageId, null)
        return ThumbnailResult.PAGE_GONE
    }
}
