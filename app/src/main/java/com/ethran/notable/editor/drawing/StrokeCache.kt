package com.ethran.notable.editor.drawing

import com.ethran.notable.data.db.Stroke
import java.lang.ref.WeakReference

/**
 * Keeps something made from each stroke, at most [maxBytes] of it. For any thread.
 *
 * It is kept for one [Stroke] object. Strokes don't change: an edit makes another one, and so does
 * loading the page again.
 */
internal class StrokeCache<T : Any>(private val maxBytes: Long) {
    private class Entry<T>(stroke: Stroke, val value: T, val bytes: Int) {
        // Weak, so that a page's strokes can still leave memory.
        val stroke = WeakReference(stroke)
    }

    private class OfPage<T> {
        val entries = HashMap<String, Entry<T>>()
        var bytes = 0L
    }

    // By page, the one used last at the end. Also the lock for the two below.
    private val pages = LinkedHashMap<String, OfPage<T>>(16, 0.75f, true)
    private var kept = emptySet<String>()
    private var bytes = 0L

    /** How much is kept now. */
    val size: Long get() = synchronized(pages) { bytes }

    operator fun get(stroke: Stroke): T? = synchronized(pages) {
        val page = pages[stroke.pageId] ?: return null
        val entry = page.entries[stroke.id] ?: return null
        if (entry.stroke.get() === stroke) return entry.value
        // Made from the stroke as it was before an edit.
        remove(page, stroke.id)
        return null
    }

    /** The pages [pageIds] stay; the others go once there is no more room. */
    fun keep(pageIds: Set<String>) = synchronized(pages) { kept = pageIds }

    /** Whether [size] more bytes fit. Pages not to [keep] go for them, the one used longest ago first. */
    fun makeRoom(size: Int): Boolean = synchronized(pages) {
        val oldest = pages.entries.iterator()
        while (bytes + size > maxBytes && oldest.hasNext()) {
            val (pageId, page) = oldest.next()
            if (pageId in kept) continue
            oldest.remove()
            bytes -= page.bytes
        }
        bytes + size <= maxBytes
    }

    /** Keeps [value], of [size] bytes, for [stroke], if there is room. */
    fun put(stroke: Stroke, value: T, size: Int): Unit = synchronized(pages) {
        if (!makeRoom(size)) return
        val page = pages.getOrPut(stroke.pageId) { OfPage() }
        remove(page, stroke.id)
        page.entries[stroke.id] = Entry(stroke, value, size)
        page.bytes += size
        bytes += size
    }

    private fun remove(page: OfPage<T>, strokeId: String) {
        val entry = page.entries.remove(strokeId) ?: return
        page.bytes -= entry.bytes
        bytes -= entry.bytes
    }

    fun clear() = synchronized(pages) {
        pages.clear()
        bytes = 0
    }
}
