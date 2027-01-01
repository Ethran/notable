package com.ethran.notable.data

import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import java.util.UUID

/** Strokes and images of one page or of several, each in the coordinates of the page it names. */
data class Ink(val strokes: List<Stroke> = emptyList(), val images: List<Image> = emptyList()) {
    val isEmpty: Boolean get() = strokes.isEmpty() && images.isEmpty()

    val pageIds: Set<String>
        get() = strokes.mapTo(LinkedHashSet()) { it.pageId }.also { ids -> images.mapTo(ids) { it.pageId } }

    /** The ids of its strokes and images. */
    val ids: Set<String> get() = strokes.mapTo(HashSet()) { it.id }.also { ids -> images.mapTo(ids) { it.id } }

    operator fun plus(other: Ink) = Ink(strokes + other.strokes, images + other.images)

    /** The part of it on the pages that are [among] those meant. */
    fun onPages(among: (pageId: String) -> Boolean) =
        Ink(strokes.filter { among(it.pageId) }, images.filter { among(it.pageId) })

    /** This ink but for the strokes and images [ids]. */
    fun without(ids: Set<String>): Ink =
        if (ids.isEmpty()) this else Ink(strokes.filterNot { it.id in ids }, images.filterNot { it.id in ids })
}

/**
 * A change of ink, on any number of pages: [removed] goes and [added] comes. What is in both, by its id
 * and page, changes in its place.
 */
data class InkEdit(val removed: Ink = Ink(), val added: Ink = Ink()) {
    val isEmpty: Boolean get() = removed.isEmpty && added.isEmpty

    val pageIds: Set<String> get() = removed.pageIds + added.pageIds

    /** The edit that takes this one back. */
    val inverse: InkEdit get() = InkEdit(removed = added, added = removed)

    /** This edit and [other], of other ink, as one. */
    operator fun plus(other: InkEdit) = InkEdit(removed + other.removed, added + other.added)

    /** The part of it on the pages that are [among] those meant. */
    fun onPages(among: (pageId: String) -> Boolean) = InkEdit(removed.onPages(among), added.onPages(among))

    /**
     * This edit with what it adds put on the pages that [place] says. What comes from one page to another
     * gets a new id there: rows are deleted by id alone, and a downloaded page inserts its own, so no id may
     * be on two pages.
     */
    fun placed(place: (Ink) -> Ink): InkEdit {
        val strokePages = removed.strokes.associate { it.id to it.pageId }
        val imagePages = removed.images.associate { it.id to it.pageId }
        val to = place(added)
        return copy(
            added = Ink(
                to.strokes.map { if ((strokePages[it.id] ?: it.pageId) == it.pageId) it else it.copy(id = newId()) },
                to.images.map { if ((imagePages[it.id] ?: it.pageId) == it.pageId) it else it.copy(id = newId()) },
            ),
        )
    }

    private fun newId() = UUID.randomUUID().toString()
}

/** What an edit did to one page's strokes, or to its images: [items] after it, and those that went and came. */
internal class Edited<T>(val items: List<T>, val removed: List<T>, val added: List<T>)

/**
 * One page's items with [removed] out and [added] in. What is in both, by its [id], changes in its place;
 * once the page has lost it, it stays away: moving ink doesn't bring back what was erased meanwhile.
 * What is only [added] goes to the end, or replaces the item that has its id already.
 *
 * @param complete Whether these are all the items of the page. If not, the edit counts as made in full.
 */
internal fun <T> List<T>.edited(
    removed: List<T>, added: List<T>, complete: Boolean, id: (T) -> String,
): Edited<T> {
    if (removed.isEmpty() && added.isEmpty()) return Edited(this, removed, added)
    val leaving = removed.associateByTo(LinkedHashMap(), id)
    val coming = added.associateByTo(LinkedHashMap(), id)
    val items = ArrayList<T>(size + added.size)
    val gone = ArrayList<T>()
    val new = ArrayList<T>()
    for (item in this) {
        val key = id(item)
        val changed = coming.remove(key)
        if (leaving.remove(key) == null && changed == null) {
            items += item
            continue
        }
        gone += item
        if (changed != null) {
            new += changed
            items += changed
        }
    }
    // What is left to go isn't here: the page has lost it, or hasn't loaded it yet.
    if (complete) coming -= leaving.keys else gone += leaving.values
    new += coming.values
    items += coming.values
    return Edited(items, gone, new)
}
