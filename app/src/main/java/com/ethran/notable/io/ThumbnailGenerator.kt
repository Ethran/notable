package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.editor.utils.THUMBNAIL_WIDTH
import com.ethran.notable.editor.utils.writeThumbnail
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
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

    private val _thumbnailUpdated = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /** Ids of pages whose thumbnail was written or deleted. */
    val thumbnailUpdated = _thumbnailUpdated.asSharedFlow()

    init {
        applicationScope.launch(ioDispatcher) { deleteLegacyThumbnails(filesDir) }
    }

    /** The newest thumbnail of [pageId], current or not. */
    fun latest(pageId: String): File? = latestThumbnail(filesDir, pageId)?.first

    /**
     * Makes sure [pageId] has a thumbnail of its committed content, rendering one if not. Throws if
     * rendering or writing fails; nothing is announced then.
     */
    suspend fun ensureThumbnail(pageId: String): ThumbnailResult = withContext(ioDispatcher) {
        val page = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        if (thumbnailFile(filesDir, pageId, page.updatedAt.time).exists()) return@withContext ThumbnailResult.CURRENT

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
        deleteThumbnailsBefore(filesDir, pageId, revision)
        _thumbnailUpdated.tryEmit(pageId)
        log.d("Thumbnail of page $pageId written at revision $revision")
        if (now.updatedAt.time == revision) ThumbnailResult.PUBLISHED else ThumbnailResult.SUPERSEDED
    }

    /** Deletes [file], a thumbnail that could not be decoded, so the next ensure renders it again. */
    fun discard(pageId: String, file: File) {
        if (file.delete()) _thumbnailUpdated.tryEmit(pageId)
    }

    private fun gone(pageId: String): ThumbnailResult {
        deleteThumbnails(filesDir, pageId)
        _thumbnailUpdated.tryEmit(pageId)
        return ThumbnailResult.PAGE_GONE
    }
}
