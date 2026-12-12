package com.ethran.notable.io

import android.content.Context
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.PageDataManager
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.BackgroundType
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
data class Thumbnail(val file: File, val version: Long, val backgroundRevision: Long? = null)

/** Once a replacement is observed, only a render of that revision can use the same disk key. */
internal fun matchesThumbnailBackground(current: Long?, rendered: Long?): Boolean =
    current == null || current == (rendered ?: 0L)

/**
 * Renders a page's thumbnail of its saved content, named by its [ThumbnailKey]: at half the
 * screen's width, or at its full width for the editor's first paint of pages visited and their
 * neighbours. Called only by [ThumbnailQueue], one page at a time. [thumbnail] is what to show: the
 * newest file on disk until the page is checked, then the current one.
 *
 * The content comes from memory when [PageDataManager.savedContent] has it, as for a page just
 * left in the editor, or else from the database.
 */
@Singleton
class ThumbnailGenerator @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageContentRenderer: PageContentRenderer,
    private val appRepository: AppRepository,
    private val pageDataManager: PageDataManager,
    @param:IoDispatcher private val ioDispatcher: CoroutineDispatcher,
) {
    private val log = ShipBook.getLogger("ThumbnailGenerator")
    private val cacheDir: File get() = context.cacheDir
    private val pageRepository = appRepository.pageRepository
    private val bookRepository = appRepository.bookRepository

    // What to show, per page asked about. Pages are few enough to keep for the process's life.
    private val shown = ConcurrentHashMap<String, MutableStateFlow<Thumbnail?>>()
    private val versions = AtomicLong()

    // Held while publishing and discarding, so a discard can't delete a fresh repair at the same path.
    private val publishing = Any()
    private var replacing: File? = null // guarded by publishing

    /** The thumbnail to show for [pageId]; null while it has none. Reads the disk the first time. */
    fun thumbnail(pageId: String): StateFlow<Thumbnail?> {
        ensureNotMainThread("ThumbnailGenerator.thumbnail")
        return stateOf(pageId)
    }

    private fun stateOf(pageId: String): MutableStateFlow<Thumbnail?> =
        shown.computeIfAbsent(pageId) { id ->
            MutableStateFlow(latestThumbnail(cacheDir, id)?.let { Thumbnail(it, versions.incrementAndGet()) })
        }

    private fun show(pageId: String, file: File?, backgroundRevision: Long? = null) {
        stateOf(pageId).value = file?.let { Thumbnail(it, versions.incrementAndGet(), backgroundRevision) }
    }

    /**
     * Renders [pageId]'s thumbnail unless the current one exists, at the screen's width if
     * [fullWidth]. A render is put in place only if the page's key didn't change meanwhile. Throws
     * if rendering or writing fails.
     */
    suspend fun ensureThumbnail(pageId: String, fullWidth: Boolean = false): ThumbnailResult = withContext(ioDispatcher) {
        val replacement = appRepository.pageReplacement(pageId)
        val replacementVersion = replacement.withStableVersion { it }
        val page = pageRepository.getById(pageId) ?: return@withContext gone(pageId)
        val currentBackground = thumbnailBackgroundOf(page, bookRepository)
        val currentKey = thumbnailKeyFor(page, currentBackground)
        val current = thumbnailFile(cacheDir, pageId, currentKey)
            ?: return@withContext ThumbnailResult.PAGE_GONE.also { log.w("Page id $pageId names no folder") }
        val currentRevision = backgroundRevision(page.background, currentBackground)
        val shownRevision = shown[pageId]?.value?.takeIf { it.file == current }?.backgroundRevision
        if (isEnough(current, fullWidth) && matchesThumbnailBackground(currentRevision, shownRevision)) {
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
        val inMemory = pageDataManager.savedContent(page)
        val data = inMemory ?: pageContentRenderer.loadPageContent(pageId) ?: return@withContext gone(pageId)
        val background = thumbnailBackgroundOf(data.page, bookRepository)
        val revision = backgroundRevision(data.page.background, background)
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
        if (!written) {
            // A page deleted meanwhile takes its files, the write in progress included.
            if (pageRepository.getById(pageId) == null) return@withContext gone(pageId)
            error("Writing the thumbnail of page $pageId failed")
        }
        val fileKiB = stagingFile(file).length() / 1024
        val result = replacement.withStableVersion { currentVersion ->
            publishIfCurrent(pageId, file, key, revision) { pageAfterRender ->
                currentVersion == replacementVersion &&
                    thumbnailKeyOf(pageAfterRender, bookRepository) == key &&
                    backgroundRevision(data.page.background, background) == revision
            }
        }
        if (result == ThumbnailResult.PUBLISHED)
            log.d("Thumbnail of page $pageId written at ${key.stem}, $width px wide, from ${if (inMemory != null) "memory" else "the database"}, rendered in $renderMs ms, $fileKiB KiB")
        result
    }

    private suspend fun publishIfCurrent(
        pageId: String,
        file: File,
        key: ThumbnailKey,
        backgroundRevision: Long?,
        isCurrent: suspend (Page) -> Boolean,
    ): ThumbnailResult {
        val now = pageRepository.getById(pageId) ?: return gone(pageId)
        if (!isCurrent(now)) {
            log.d("Thumbnail of page $pageId dropped: the page changed during the render")
            stagingFile(file).delete()
            return ThumbnailResult.SUPERSEDED
        }
        try {
            synchronized(publishing) {
                // Establish the previous card state before the disk path starts pointing at the replacement.
                stateOf(pageId)
                check(publish(file)) { "Publishing the thumbnail of page $pageId failed" }
                // Keep showing the previous thumbnail while blocking repairs for the replaced file.
                replacing = file
            }
            val after = pageRepository.getById(pageId) ?: return gone(pageId)
            if (!isCurrent(after)) {
                log.d("Thumbnail of page $pageId not shown: the page changed while it was published")
                file.delete()
                return ThumbnailResult.SUPERSEDED
            }
            synchronized(publishing) {
                if (!file.exists()) return ThumbnailResult.SUPERSEDED
                deleteThumbnailsExcept(cacheDir, pageId, key)
                show(pageId, file, backgroundRevision)
            }
        } finally {
            synchronized(publishing) { replacing = null }
        }
        return ThumbnailResult.PUBLISHED
    }

    /** Deletes a failed decode if the file is still shown as [expected], or was never shown. */
    internal fun discard(pageId: String, file: File, expected: Thumbnail?): Boolean {
        ensureNotMainThread("ThumbnailGenerator.discard")
        synchronized(publishing) {
            val displayed = shown[pageId]?.value?.takeIf { it.file == file }
            if (replacing == file || displayed != expected) return false
            if (!file.delete() && (displayed == null || file.exists())) return false
            if (displayed != null) show(pageId, null)
            return true
        }
    }

    private fun backgroundRevision(path: String, background: BackgroundType) =
        background.filePage(path)?.let { pageDataManager.thumbnailBackgroundRevision(path) }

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
