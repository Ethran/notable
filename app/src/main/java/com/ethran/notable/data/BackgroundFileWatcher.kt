package com.ethran.notable.data

import android.os.FileObserver
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.io.fileObserverEventNames
import com.ethran.notable.io.waitForFileAvailable
import com.ethran.notable.utils.chunked
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Why the code that observes background files is deprecated. The PDF receiver replaces it: a push
 * writes the file and redraws its pages itself. Kept while notebooks that observe a file exist.
 */
const val OBSERVING_FILES_DEPRECATED =
    "Use the PDF receiver for updates. File watching is kept for notebooks that observe a file."

/**
 * Watches the image/PDF files that pages use as backgrounds and reports which of them changed on
 * disk. Which pages show a file, and what a change means for them, is [PageDataManager]'s business;
 * the pages here only decide how long a file is watched.
 *
 * Registering a file is blocking disk I/O and an inotify registration, so it is kept out of the
 * page cache's lock:
 * - **This class owns [registryLock] and nothing else takes it.** Every method may be called with no
 *   other lock held, and none of them calls back into [PageDataManager].
 * - **Callers must not hold the page-cache lock** when calling [watch] / [unwatch]: both touch the
 *   filesystem.
 */
@Deprecated(OBSERVING_FILES_DEPRECATED)
@Singleton
class BackgroundFileWatcher @Inject constructor(
    private val appEventBus: AppEventBus,
) {
    private val log = ShipBook.getLogger("BackgroundFileWatcher")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Guards [observers] and [pagesByFile]. Never held across a call out of this class. */
    private val registryLock = Any()

    /** Absolute file path -> the running observer for it. */
    private val observers = mutableMapOf<String, FileObserver>()

    /** Absolute file path -> the pages it is watched for; the file is watched while there are any. */
    private val pagesByFile = mutableMapOf<String, MutableSet<String>>()

    private val fileChanges = MutableSharedFlow<String>(extraBufferCapacity = 64)

    /**
     * Absolute paths of files that just changed. One save can report a file more than once; reports
     * that queue up while the collector is busy come as one batch.
     */
    val changedFiles: Flow<Set<String>> = fileChanges.chunked(10).map { it.toSet() }

    /**
     * Watch [filePath] for [pageId]. Registering the same file for a second page only adds the id —
     * one observer per file. Returns whether the file is observed; it isn't if it is missing or
     * unreadable now.
     *
     * Touches the filesystem: **must not** be called while holding the page-cache lock.
     */
    @IgnorableReturnValue
    fun watch(pageId: String, filePath: String): Boolean {
        synchronized(registryLock) {
            pagesByFile.getOrPut(filePath) { mutableSetOf() }.add(pageId)
            if (observers.containsKey(filePath)) return true // already observing this file

            val file = File(filePath)
            if (!file.exists() || !file.canRead()) {
                log.w("Cannot observe background file: $filePath does not exist or is not readable")
                return false
            }
            val observer = newObserver(file, filePath)
            observer.startWatching()
            observers[filePath] = observer
            return true
        }
    }

    /**
     * After an event that may mean the file was replaced, installs an observer for the file now at
     * [filePath] — but **only if pages still use it**, and without touching the page set.
     *
     * Goes by [pagesByFile], not by the page that first registered the file: that page may have
     * been evicted meanwhile while another page still shows the file, and every page may have been
     * unwatched during [waitForFileAvailable].
     */
    private fun rearm(filePath: String) {
        synchronized(registryLock) {
            if (pagesByFile[filePath].isNullOrEmpty()) return // all real users gone -> stay unwatched
            if (observers.containsKey(filePath)) return       // someone already re-armed it
            val file = File(filePath)
            if (!file.exists() || !file.canRead()) {
                log.w("Cannot re-observe background file: $filePath does not exist or is not readable")
                return
            }
            val observer = newObserver(file, filePath)
            observer.startWatching()
            observers[filePath] = observer
        }
    }

    /**
     * Queue [unwatch] to run off the calling thread.
     *
     * Unlike [watch] / [unwatch] this **is** safe to call while holding another lock: it only
     * dispatches. Page eviction happens under the cache lock and must not stop an inotify watch
     * inline. It isn't ordered against [watch]: a page watched again before it runs loses that watch
     * until the page's next background load watches it again. Rare enough to accept.
     */
    fun unwatchAsync(pageId: String) {
        scope.launch { unwatch(pageId) }
    }

    /**
     * Stop watching files for [pageId], shutting down any observer left with no pages. Touches the
     * filesystem — see [unwatchAsync] if a lock is held.
     */
    fun unwatch(pageId: String) {
        synchronized(registryLock) {
            val iterator = pagesByFile.entries.iterator()
            while (iterator.hasNext()) {
                val (filePath, pageIds) = iterator.next()
                if (pageIds.remove(pageId) && pageIds.isEmpty()) {
                    observers.remove(filePath)?.stopWatching()
                    iterator.remove()
                }
            }
        }
    }

    /** Stops [observer] if it still watches [filePath]; false if it was stopped already. */
    private fun retire(filePath: String, observer: FileObserver): Boolean {
        synchronized(registryLock) {
            if (observers[filePath] !== observer) return false
            observers.remove(filePath)
            observer.stopWatching()
            return true
        }
    }

    private fun newObserver(file: File, filePath: String): FileObserver =
        object : FileObserver(file, WATCH_MASK) {
            override fun onEvent(event: Int, path: String?) {
                val observer = this
                // FileObserver calls this on its own thread; do the work on our scope so nothing
                // blocks the inotify callback.
                scope.launch {
                    log.d("Background file changed: $filePath [event=${fileObserverEventNames(event)}]")
                    if (event == CLOSE_WRITE) {
                        fileChanges.emit(filePath)
                        return@launch
                    }

                    // The watch follows the inode, not the path, so a file replaced by a new one
                    // needs a fresh observer once the new file appears. How a replacement shows up
                    // depends on the filesystem: ATTRIB (the old file's link count drops) then
                    // DELETE_SELF on app storage, MOVE_SELF for a file moved away, and only ATTRIB,
                    // or ATTRIB then IGNORED, on /sdcard (FUSE). The first of these events retires
                    // the observer; the ones after it, and the IGNORED that stopping an observer
                    // delivers, find it retired. ATTRIB also comes when only permissions or times
                    // change: the same file is watched again and reported as changed.
                    if (!retire(filePath, observer)) return@launch
                    if (!waitForFileAvailable(filePath)) {
                        // Still empty: its writer hasn't written yet, and the CLOSE_WRITE that
                        // comes when it has is reported by the observer watching it again. A write
                        // done before that observer started is reported here.
                        val file = File(filePath)
                        if (file.exists()) {
                            rearm(filePath)
                            if (file.length() > 0) fileChanges.emit(filePath)
                            return@launch
                        }
                        log.w("File changed, but does not exist: $filePath")
                        appEventBus.tryEmit(
                            AppEvent.ActionHint("Background does not exist", 3000)
                        )
                        return@launch
                    }
                    // Re-arm by file path, re-checking who still uses it -- never by a captured
                    // page id, which may have been evicted while this observer waited.
                    rearm(filePath)
                    fileChanges.emit(filePath)
                }
            }
        }

    private companion object {
        // Events on the watched file itself; CREATE, DELETE and MOVED_TO only come from directories.
        // IGNORED is always delivered.
        private const val WATCH_MASK = FileObserver.DELETE_SELF or
            FileObserver.CLOSE_WRITE or
            FileObserver.MOVE_SELF or
            FileObserver.ATTRIB
    }
}
