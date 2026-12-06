package com.ethran.notable.receiver

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicLong

/**
 * Runs the block it is given only if the push is still the latest of its name, under the lock a
 * later push's rename takes, so that none can replace the file meanwhile; says whether it ran.
 */
typealias IfCurrent = (block: () -> Unit) -> Boolean

/**
 * The receiver's pushes, numbered as they arrive. Of the pushes of one name the latest wins: an
 * earlier one that ends after it, being larger or slower, neither replaces its file nor shows its
 * page. One for the receiver's whole life, not one per server: a push's steps after its rename go
 * on when the server stops, and a push to the next server must not pass them.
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
     * [push]'s file by then; null if so. A later push may rename while [open] runs, so [open] is
     * given `ifCurrent` for its steps that must not outlast the file: it runs a block only if
     * [push]'s file is in place, holding off renames while the block runs. It stays valid after
     * [open] returns: the page cache keeps it, to publish renders of the file only while it is the
     * one in place.
     */
    suspend fun <T : Any> openIfLatest(
        name: String,
        push: Long,
        open: suspend (ifCurrent: IfCurrent) -> T?,
    ): T? = opening.withLock {
        if (!synchronized(inPlace) { inPlace[name] == push }) return@withLock null
        open { commit ->
            synchronized(inPlace) {
                if (inPlace[name] != push) false else {
                    commit()
                    true
                }
            }
        }
    }
}
