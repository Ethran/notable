package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.di.IoDispatcher
import com.ethran.notable.editor.utils.storedThumbnailWidth
import com.ethran.notable.editor.utils.writeThumbnail
import com.ethran.notable.screenShortSide
import com.ethran.notable.utils.ensureNotMainThread
import dagger.hilt.android.qualifiers.ApplicationContext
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
 * A thumbnail to show: [file], told apart from an earlier showing of the same path by [version].
 */
data class Thumbnail(val file: File, val version: Long)

/**
 * Renders a page's thumbnail from the database, named by its [ThumbnailKey]: at half the screen's
 * width, or at its full width for the editor's first paint of pages visited and their neighbours.
 * Called only by [ThumbnailQueue], one page at a time. [thumbnail] is what to show: the newest file
 * on disk until the page is checked, then the current one.
 */
@Singleton
class ThumbnailGenerator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageContentRenderer: PageContentRenderer,
    private val pageRepository: PageRepository,
    private val bookRepository: BookRepository,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val log = ShipBook.getLogger("ThumbnailGenerator")
    private val cacheDir: File get() = context.cacheDir

    // What to show, per page asked about. Pages are few enough to keep for the process's life.
    private val shown = ConcurrentHashMap<String, MutableStateFlow<Thumbnail?>>()
    private val versions = AtomicLong()

    // Held while publishing and discarding, so a discard can't delete a fresh repair at the same path.
    private val publishing = Any()

    /** The thumbnail to show for [pageId]; null while it has none. Reads the disk the first time. */
    fun thumbnail(pageId: String): StateFlow<Thumbnail?> {
        ensureNotMainThread("ThumbnailGenerator.thumbnail")
        return stateOf(pageId)
    }

    private fun stateOf(pageId: String): MutableStateFlow<Thumbnail?> =
        shown.computeIfAbsent(pageId) { id ->
            MutableStateFlow(latestThumbnail(cacheDir, id)?.let { Thumbnail(it, versions.incrementAndGet()) })
        }

    private fun show(pageId: String, file: File?) {
        stateOf(pageId).value = file?.let { Thumbnail(it, versions.incrementAndGet()) }
    }

    /**
     * Renders [pageId]'s thumbnail unless the current one exists, at the screen's width if
     * [fullWidth]. A render is put in place only if the page's key didn't change meanwhile. Throws
     * if rendering or writing fails.
     */
    suspend fun ensureThumbnail(pageId: String, fullWidth: Boolean = false): ThumbnailResult = withContext(ioDispatcher) {
        val page = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        val currentKey = thumbnailKeyOf(page, bookRepository)
        val current = thumbnailFile(cacheDir, pageId, currentKey)
            ?: return@withContext ThumbnailResult.PAGE_GONE.also { log.w("Page id $pageId names no folder") }
        if (isEnough(current, fullWidth)) {
            synchronized(publishing) {
                if (stateOf(pageId).value?.file != current) {
                    // A process that died mid-write can leave other keys or partial writes behind.
                    deleteThumbnailsExcept(cacheDir, pageId, currentKey)
                    show(pageId, current)
                }
            }
            return@withContext ThumbnailResult.CURRENT
        }

        // One snapshot gives both the pixels and the revision they show.
        val data = pageContentRenderer.loadPageContent(pageId) ?: return@withContext gone(pageId)
        val background = thumbnailBackgroundOf(data.page, bookRepository)
        val key = thumbnailKeyFor(data.page, background)
        val file = thumbnailFile(cacheDir, pageId, key) ?: return@withContext ThumbnailResult.PAGE_GONE
        val width = widthFor(file, fullWidth)
        val renderStart = System.nanoTime()
        val bitmap = pageContentRenderer.renderPageBitmap(data, RenderTarget.Thumbnail(width, key.top), background)
        val renderMs = (System.nanoTime() - renderStart) / 1_000_000
        val written = try {
            writeThumbnail(bitmap, stagingFile(file))
        } finally {
            bitmap.recycle()
        }
        val fileKiB = stagingFile(file).length() / 1024
        if (!written) {
            // A page deleted meanwhile takes its files, the write in progress included.
            if (pageRepository.getById(pageId) == null) return@withContext gone(pageId)
            error("Writing the thumbnail of page $pageId failed")
        }

        val now = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        if (thumbnailKeyOf(now, bookRepository) != key) {
            log.d("Thumbnail of page $pageId dropped: the page changed during the render")
            stagingFile(file).delete()
            return@withContext ThumbnailResult.SUPERSEDED
        }
        synchronized(publishing) {
            val state = stateOf(pageId)
            check(publish(file)) { "Publishing the thumbnail of page $pageId failed" }
            // A decode of the previous file at this path must not delete its replacement
            // while the final freshness check is suspended.
            if (state.value?.file == file) state.value = null
        }
        // Checked again after publishing and before showing: a page deleted or changed in between
        // is not shown out of date, and the thumbnail shown meanwhile stays until the next render.
        val after = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        if (thumbnailKeyOf(after, bookRepository) != key) {
            log.d("Thumbnail of page $pageId not shown: the page changed while it was published")
            return@withContext ThumbnailResult.SUPERSEDED
        }
        synchronized(publishing) {
            // The cache or page may have been deleted during the final check.
            if (!file.exists()) return@withContext ThumbnailResult.SUPERSEDED
            deleteThumbnailsExcept(cacheDir, pageId, key)
            show(pageId, file)
        }
        log.d("Thumbnail of page $pageId written at ${key.stem}, $width px wide, rendered in $renderMs ms, $fileKiB KiB")
        ThumbnailResult.PUBLISHED
    }

    /** Deletes [failed], a thumbnail that could not be decoded, unless something else is shown by now. */
    fun discard(pageId: String, failed: Thumbnail): Boolean {
        ensureNotMainThread("ThumbnailGenerator.discard")
        synchronized(publishing) {
            if (stateOf(pageId).value != failed) return false
            failed.file.delete()
            show(pageId, null)
            return true
        }
    }

    // Whether [file] exists, at full width if [fullWidth].
    private fun isEnough(file: File, fullWidth: Boolean): Boolean = file.exists() && (!fullWidth || isFullWidth(file))

    // A full-width file of this key is never replaced by a half-width one.
    private fun widthFor(file: File, fullWidth: Boolean): Int =
        if (fullWidth || (file.exists() && isFullWidth(file))) screenShortSide else screenShortSide / 2

    // An unreadable file counts as half width, so it is rendered again.
    private fun isFullWidth(file: File): Boolean = (storedThumbnailWidth(file) ?: 0) >= screenShortSide

    private fun gone(pageId: String): ThumbnailResult {
        deleteThumbnails(cacheDir, pageId)
        show(pageId, null)
        return ThumbnailResult.PAGE_GONE
    }
}
