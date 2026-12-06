package com.ethran.notable.receiver

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * The receiver's pushes, numbered as they arrive. Of the pushes of one name the latest wins: an
 * earlier one that ends after it, being larger or slower, neither replaces its file nor shows its
 * page.
 */
internal class Pushes {
    private val count = AtomicLong()

    /** Per name, the push whose file is in place. Guards itself. */
    private val inPlace = HashMap<String, Long>()

    /** Pushes open one at a time, so that one can't pass another. */
    private val opening = Mutex()

    /** The number of a push that has just arrived: larger than any before. */
    fun next(): Long = count.incrementAndGet()

    /**
     * Runs [rename], which puts [push]'s file in place, unless a later push of [name] already did;
     * returns whether it ran.
     */
    fun renameIfLatest(name: String, push: Long, rename: () -> Unit): Boolean {
        synchronized(inPlace) {
            if ((inPlace[name] ?: 0L) > push) return false
            rename()
            inPlace[name] = push
        }
        return true
    }

    /**
     * Runs [open] once no other push is opening, unless a later push of [name] has replaced
     * [push]'s file by then; null if so.
     */
    suspend fun <T : Any> openIfLatest(name: String, push: Long, open: suspend () -> T): T? =
        opening.withLock {
            val latest = synchronized(inPlace) { inPlace[name] == push }
            if (latest) open() else null
        }
}
