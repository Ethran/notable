package com.ethran.notable.data

import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke

/** The strokes and images of a page, or some of them, in the page's coordinates. */
data class PageContent(val strokes: List<Stroke> = emptyList(), val images: List<Image> = emptyList()) {
    val isEmpty: Boolean get() = strokes.isEmpty() && images.isEmpty()

    /** The ids of its strokes and images. */
    val ids: Set<String> get() = strokes.mapTo(HashSet()) { it.id }.also { ids -> images.mapTo(ids) { it.id } }

    operator fun plus(other: PageContent) = PageContent(strokes + other.strokes, images + other.images)

    /** This content but for the strokes and images [ids]. */
    fun without(ids: Set<String>): PageContent =
        if (ids.isEmpty()) this else PageContent(strokes.filterNot { it.id in ids }, images.filterNot { it.id in ids })
}

/** A change of a page's content: [removed] goes and [added] comes. What is in both, by its id, changes in its place. */
data class PageEdit(val removed: PageContent = PageContent(), val added: PageContent = PageContent()) {
    val isEmpty: Boolean get() = removed.isEmpty && added.isEmpty

    /** The edit that takes this one back. */
    val inverse: PageEdit get() = PageEdit(removed = added, added = removed)

    /** This edit and [other], of other strokes and images, as one. */
    operator fun plus(other: PageEdit) = PageEdit(removed + other.removed, added + other.added)
}

/** What an edit did to a page's strokes, or to its images: [items] after it, and those that went and came. */
internal class EditResult<T>(val items: List<T>, val removed: List<T>, val added: List<T>)

/**
 * A page's items with [removed] out and [added] in. What is in both, by its [id], changes in its place;
 * once the page has lost it, it stays away: a move doesn't bring back what was erased meanwhile.
 * What is only [added] goes to the end, or replaces the item that has its id already.
 *
 * @param complete Whether these are all the items of the page. If not, the edit counts as made in full.
 */
internal fun <T> List<T>.applyEdit(
    removed: List<T>, added: List<T>, complete: Boolean, id: (T) -> String,
): EditResult<T> {
    if (removed.isEmpty() && added.isEmpty()) return EditResult(this, removed, added)
    val toRemove = removed.associateByTo(LinkedHashMap(), id)
    val toAdd = added.associateByTo(LinkedHashMap(), id)
    val items = ArrayList<T>(size + added.size)
    val removedItems = ArrayList<T>()
    val addedItems = ArrayList<T>()
    for (item in this) {
        val key = id(item)
        val changed = toAdd.remove(key)
        if (toRemove.remove(key) == null && changed == null) {
            items += item
            continue
        }
        removedItems += item
        if (changed != null) {
            addedItems += changed
            items += changed
        }
    }
    // What is left to go isn't here: the page has lost it, or hasn't loaded it yet.
    if (complete) toAdd -= toRemove.keys else removedItems += toRemove.values
    addedItems += toAdd.values
    items += toAdd.values
    return EditResult(items, removedItems, addedItems)
}
