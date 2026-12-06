package com.ethran.notable.receiver

import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps the pushes of each name in the order they arrived, so that the last one sent wins: an
 * earlier push that ends after a later one, being larger or slower, doesn't replace its file.
 */
internal class PushOrder {
    private val arrived = AtomicLong()

    /** Per name, the push whose file is there now. Guards itself. */
    private val written = HashMap<String, Long>()

    /** A number for a push that has just arrived, larger than any before. */
    fun arrive(): Long = arrived.incrementAndGet()

    /**
     * Runs [rename], which puts the file of [push] in place, unless a later push of [name] already
     * did; returns whether it ran.
     */
    fun replace(name: String, push: Long, rename: () -> Unit): Boolean {
        synchronized(written) {
            if ((written[name] ?: 0L) > push) return false
            rename()
            written[name] = push
        }
        return true
    }
}
