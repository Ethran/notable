package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.getBackgroundType
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.editor.utils.storedPictureWidth
import com.ethran.notable.editor.utils.writeThumbnail
import com.ethran.notable.screenShortSide
import com.ethran.notable.utils.ensureNotMainThread
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
 * Renders page thumbnails of the saved pages. Each shows the page as committed at one revision, its
 * edit time, with one version of its background file ([PictureKey], [thumbnailFile]), so it is
 * current exactly when the page still has that key. Called by [ThumbnailBackfillQueue] only, one
 * page at a time.
 *
 * A page is drawn from the strokes and images [PageDataManager] holds when they are its saved
 * content at that revision, as for a page just left in the editor; otherwise, as after a sync,
 * from the database.
 *
 * A thumbnail is rendered at half the screen's width: sharper than a card needs, and a soft but
 * readable first paint for a page the editor jumps to. Pages visited nearby get it at the screen's
 * full width, for a sharp first paint; a full one is never replaced by a half one of the same key.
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
    private val pageDataManager: PageDataManager,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val log = ShipBook.getLogger("ThumbnailGenerator")
    private val filesDir: File get() = context.filesDir

    // What to show, per page asked about. Pages are few enough to keep for the process's life.
    private val shown = ConcurrentHashMap<String, MutableStateFlow<Thumbnail?>>()
    private val versions = AtomicLong()

    // Held while a thumbnail is put in place and shown, and while a broken one is discarded, so a
    // discard can't delete a repair that has just replaced the broken file.
    private val publishing = Any()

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
     * Makes sure [pageId] has a thumbnail of its committed content, at the screen's width if
     * [fullWidth], rendering it if not. Throws if rendering or writing fails; what is shown doesn't
     * change then.
     *
     * It is put in place only if the page still has its key once it is written: a render the page
     * or its background file changed under is dropped (a later one shows the change), and never
     * replaces what is shown or deletes another key's file.
     */
    suspend fun ensureThumbnail(pageId: String, fullWidth: Boolean = false): ThumbnailResult = withContext(ioDispatcher) {
        val page = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        val currentKey = pictureKeyOf(page, bookRepository)
        val current = thumbnailFile(filesDir, pageId, currentKey)
            ?: return@withContext ThumbnailResult.PAGE_GONE.also { log.w("Page id $pageId names no folder") }
        if (current.exists() && (!fullWidth || isFullWidth(current))) {
            synchronized(publishing) {
                if (stateOf(pageId).value?.file != current) {
                    // A process that died mid-write can leave other keys or partial writes behind.
                    deleteThumbnailsExcept(filesDir, pageId, currentKey)
                    show(pageId, current)
                }
            }
            return@withContext ThumbnailResult.CURRENT
        }

        // One snapshot gives both the pixels and the revision they show: the page's content in
        // memory if that is its saved content at the revision of [page], or else the database's.
        // The background file is stamped before it is read, so a change during the render shows below.
        val inMemory = pageDataManager.savedContent(page)
        val fromMemory = inMemory != null
        val data = inMemory ?: pageContentRenderer.loadPageContent(pageId) ?: return@withContext gone(pageId)
        // The key and the render read the page's place in its notebook once, so a reorder there and
        // back during the render can't give a picture of another PDF page under the key checked.
        val notebookIndex = notebookIndexOf(data.page, bookRepository)
        val key = pictureKeyAt(data.page, notebookIndex)
        val file = thumbnailFile(filesDir, pageId, key) ?: return@withContext ThumbnailResult.PAGE_GONE
        // The page may be back at a key whose full-width file is in place: never replaced by a half.
        val full = fullWidth || (file.exists() && isFullWidth(file))
        val width = if (full) screenShortSide else screenShortSide / 2
        val background = data.page.getBackgroundType().resolveForExport(notebookIndex)
        val bitmap = pageContentRenderer.renderPageBitmap(data, RenderTarget.Thumbnail(width, key.top), background)
        val written = try {
            writeThumbnail(bitmap, stagingFile(file))
        } finally {
            bitmap.recycle()
        }
        if (!written) {
            // A page deleted meanwhile takes its files, the write in progress included.
            if (pageRepository.getById(pageId) == null) return@withContext gone(pageId)
            error("Writing the thumbnail of page $pageId failed")
        }

        val now = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        if (pictureKeyOf(now, bookRepository) != key) {
            stagingFile(file).delete()
            return@withContext ThumbnailResult.SUPERSEDED
        }
        // In place, pruned and shown at once with respect to [discard].
        synchronized(publishing) {
            check(publish(file)) { "Publishing the thumbnail of page $pageId failed" }
            deleteThumbnailsExcept(filesDir, pageId, key)
            show(pageId, file)
        }
        // A page deleted meanwhile has its files removed after its record. Checked after the file
        // is in place, so whichever comes second removes it. A page changed since the check above
        // is rendered again.
        val after = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        if (pictureKeyOf(after, bookRepository) != key) return@withContext ThumbnailResult.SUPERSEDED
        log.d("Thumbnail of page $pageId written at ${key.stem}, $width px wide, from ${if (fromMemory) "memory" else "the database"}")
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

    /**
     * Deletes [file], a thumbnail of [pageId] that could not be decoded, so it is rendered again;
     * unless it was replaced since it was read, at [modified] (its date then), as by its repair.
     */
    fun discardBroken(pageId: String, file: File, modified: Long) {
        ensureNotMainThread("ThumbnailGenerator.discardBroken")
        synchronized(publishing) {
            if (file.lastModified() != modified) return
            file.delete()
            if (stateOf(pageId).value?.file == file) show(pageId, null)
        }
    }

    // At the screen's width; an unreadable file is rendered again.
    private fun isFullWidth(file: File): Boolean = (storedPictureWidth(file) ?: 0) >= screenShortSide

    private fun gone(pageId: String): ThumbnailResult {
        deleteThumbnails(filesDir, pageId)
        show(pageId, null)
        return ThumbnailResult.PAGE_GONE
    }
}
