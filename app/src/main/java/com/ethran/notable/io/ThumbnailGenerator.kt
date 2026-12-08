package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.di.ApplicationScope
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.editor.utils.THUMBNAIL_WIDTH
import com.ethran.notable.editor.utils.writePagePicture
import com.ethran.notable.editor.utils.writeThumbnail
import com.ethran.notable.screenShortSide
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

    /** The page changed while it was rendered: the render was dropped, render it again. */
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
 * edit time in the snapshot rendered, with one version of its background file ([PictureKey],
 * [thumbnailFile]), so it is current exactly when the page still has that key. Called by
 * [ThumbnailBackfillQueue] only, one page at a time.
 *
 * What to show for a page is [thumbnail]: the newest file on disk until the page has been checked,
 * then the one of the key the check confirmed.
 */
@Singleton
class ThumbnailGenerator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageContentRenderer: PageContentRenderer,
    private val pageRepository: PageRepository,
    private val bookRepository: BookRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
    @param:ApplicationScope applicationScope: CoroutineScope,
) {
    private val log = ShipBook.getLogger("ThumbnailGenerator")
    private val filesDir: File get() = context.filesDir

    // What to show, per page asked about. Pages are few enough to keep for the process's life.
    private val shown = ConcurrentHashMap<String, MutableStateFlow<Thumbnail?>>()
    private val versions = AtomicLong()

    // Held while a thumbnail is put in place and shown, and while a broken one is discarded, so a
    // discard can't delete a repair that has just replaced the broken file.
    private val publishing = Any()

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
     * Makes sure [pageId] has a thumbnail of its committed content, and with [withPicture] its
     * picture at the screen's width too ([pagePictureFile]), rendering them if not. Both come from
     * one render: at the screen's width if the picture is wanted, else at the thumbnail's. Throws if
     * rendering or writing fails; what is shown doesn't change then.
     *
     * They are put in place only if the page still has their key once they are written: a render
     * the page or its background file changed under is dropped (a later one shows the change), and
     * never replaces what is shown or deletes another key's file.
     */
    suspend fun ensureThumbnail(pageId: String, withPicture: Boolean = false): ThumbnailResult = withContext(ioDispatcher) {
        val page = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        val currentKey = pictureKeyOf(page, bookRepository)
        val current = thumbnailFile(filesDir, pageId, currentKey)
            ?: return@withContext ThumbnailResult.PAGE_GONE.also { log.w("Page id $pageId names no folder") }
        val pictureCurrent = !withPicture || pagePictureFile(filesDir, pageId, currentKey)?.exists() == true
        if (current.exists() && pictureCurrent) {
            synchronized(publishing) {
                if (stateOf(pageId).value?.file != current) {
                    // A process that died mid-write can leave other keys or partial writes behind.
                    deleteThumbnailsExcept(filesDir, pageId, currentKey)
                    show(pageId, current)
                }
            }
            return@withContext ThumbnailResult.CURRENT
        }

        // One snapshot gives both the pixels and the revision they show. The background file is
        // stamped before it is read, so a change during the render shows below.
        val data = pageContentRenderer.loadPageContent(pageId) ?: return@withContext gone(pageId)
        val key = pictureKeyOf(data.page, bookRepository)
        val file = thumbnailFile(filesDir, pageId, key) ?: return@withContext ThumbnailResult.PAGE_GONE
        val picture = if (withPicture) pagePictureFile(filesDir, pageId, key) else null
        val width = if (withPicture) screenShortSide else THUMBNAIL_WIDTH
        val bitmap = pageContentRenderer.renderPageBitmap(data, RenderTarget.Thumbnail(width))
        val written = try {
            (picture == null || writePagePicture(bitmap, stagingFile(picture))) && writeThumbnail(bitmap, stagingFile(file))
        } finally {
            bitmap.recycle()
        }
        if (!written) {
            // A page deleted meanwhile takes its files, the write in progress included.
            if (pageRepository.getById(pageId) == null) return@withContext gone(pageId)
            picture?.let { stagingFile(it).delete() }
            error("Writing the thumbnail of page $pageId failed")
        }

        val now = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        if (pictureKeyOf(now, bookRepository) != key) {
            stagingFile(file).delete()
            picture?.let { stagingFile(it).delete() }
            return@withContext ThumbnailResult.SUPERSEDED
        }
        // In place, pruned and shown at once with respect to [discard].
        synchronized(publishing) {
            if (picture != null) check(publish(picture)) { "Publishing the picture of page $pageId failed" }
            check(publish(file)) { "Publishing the thumbnail of page $pageId failed" }
            // Without a picture rendered too, one of an older key goes: it would never be shown.
            deletePagePicturesExcept(filesDir, pageId, key)
            deleteThumbnailsExcept(filesDir, pageId, key)
            show(pageId, file)
        }
        // A page deleted meanwhile has its files removed after its record. Checked after the file
        // is in place, so whichever comes second removes it. A page changed since the check above
        // is rendered again.
        val after = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        if (pictureKeyOf(after, bookRepository) != key) return@withContext ThumbnailResult.SUPERSEDED
        log.d("Thumbnail${if (picture != null) " and picture" else ""} of page $pageId written at ${key.stem}")
        ThumbnailResult.PUBLISHED
    }

    /**
     * Deletes the file of [failed], a thumbnail of [pageId] that could not be decoded, so it is
     * rendered again; unless something else is shown by now, such as its repair at the same path.
     */
    fun discard(pageId: String, failed: Thumbnail) {
        ensureNotMainThread("ThumbnailGenerator.discard")
        synchronized(publishing) {
            if (stateOf(pageId).value != failed) return
            failed.file.delete()
            show(pageId, null)
        }
    }

    private fun gone(pageId: String): ThumbnailResult {
        deleteThumbnails(filesDir, pageId)
        deletePagePictures(filesDir, pageId)
        show(pageId, null)
        return ThumbnailResult.PAGE_GONE
    }
}
