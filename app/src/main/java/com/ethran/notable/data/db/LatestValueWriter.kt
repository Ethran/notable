package com.ethran.notable.data.db

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Persists the latest value of [read] one write at a time; does nothing until [load] has run. */
internal class LatestValueWriter<T>(
    private val read: () -> T,
    private val onError: (Exception) -> Unit = {},
    private val write: suspend (T) -> Unit,
) {
    private val mutex = Mutex()
    var isLoaded = false
        private set
    private var saved: T? = null

    // NonCancellable: a cancelled caller must not leave the load half done. Loads once.
    suspend fun <L : T> load(load: suspend () -> L, publish: (L) -> Unit) =
        withContext(NonCancellable) {
            mutex.withLock {
                if (isLoaded) return@withLock
                val value = load()
                publish(value)
                saved = value
                isLoaded = true
            }
        }

    // NonCancellable: a cancelled caller must not leave memory ahead of storage.
    suspend fun persist() = withContext(NonCancellable) {
        mutex.withLock {
            val latest = read()
            if (isLoaded && latest != saved) {
                try {
                    write(latest)
                    saved = latest
                } catch (e: Exception) {
                    onError(e)
                }
            }
        }
    }
}
