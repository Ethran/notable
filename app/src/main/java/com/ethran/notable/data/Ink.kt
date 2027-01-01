package com.ethran.notable.data

import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke

/** Strokes and images, in the coordinates of their page. */
data class Ink(val strokes: List<Stroke> = emptyList(), val images: List<Image> = emptyList()) {
    val isEmpty: Boolean get() = strokes.isEmpty() && images.isEmpty()

    /** The ids of its strokes and images. */
    val ids: Set<String> get() = strokes.mapTo(HashSet()) { it.id }.also { ids -> images.mapTo(ids) { it.id } }

    operator fun plus(other: Ink) = Ink(strokes + other.strokes, images + other.images)
}

/** A change of a page's ink: [removed] goes and [added] comes. What is in both, by its id, changes in its place. */
data class InkEdit(val removed: Ink = Ink(), val added: Ink = Ink()) {
    val isEmpty: Boolean get() = removed.isEmpty && added.isEmpty

    /** The edit that takes this one back. */
    val inverse: InkEdit get() = InkEdit(removed = added, added = removed)

    /** This edit and [other], of other ink, as one. */
    operator fun plus(other: InkEdit) = InkEdit(removed + other.removed, added + other.added)
}

/** What an edit did to a page's strokes, or to its images: [items] after it, and those that went and came. */
internal class Edited<T>(val items: List<T>, val removed: List<T>, val added: List<T>)

/**
 * A page's items with [removed] out and [added] in. What is in both, by its [id], changes in its place;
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
