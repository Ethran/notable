package com.ethran.notable.data

import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Stroke
import java.util.UUID

/** Strokes and images of a page, or of several pages, each in the coordinates of the page it names. */
data class PageContent(val strokes: List<Stroke> = emptyList(), val images: List<Image> = emptyList()) {
    val isEmpty: Boolean get() = strokes.isEmpty() && images.isEmpty()

    val pageIds: Set<String>
        get() = strokes.mapTo(LinkedHashSet()) { it.pageId }.also { ids -> images.mapTo(ids) { it.pageId } }

    /** The ids of its strokes and images. */
    val ids: Set<String> get() = strokes.mapTo(HashSet()) { it.id }.also { ids -> images.mapTo(ids) { it.id } }

    operator fun plus(other: PageContent) = PageContent(strokes + other.strokes, images + other.images)

    /** The part of it on the pages that are wanted ([isWanted]). */
    fun onPages(isWanted: (pageId: String) -> Boolean) =
        PageContent(strokes.filter { isWanted(it.pageId) }, images.filter { isWanted(it.pageId) })

    /** This content but for the strokes and images [ids]. */
    fun without(ids: Set<String>): PageContent =
        if (ids.isEmpty()) this else PageContent(strokes.filterNot { it.id in ids }, images.filterNot { it.id in ids })
}

/**
 * A change of the content of pages: [removed] goes and [added] comes. What is in both, by its id and page,
 * changes in its place.
 */
data class PageEdit(val removed: PageContent = PageContent(), val added: PageContent = PageContent()) {
    val isEmpty: Boolean get() = removed.isEmpty && added.isEmpty

    val pageIds: Set<String> get() = removed.pageIds + added.pageIds

    /** The edit that takes this one back. */
    val inverse: PageEdit get() = PageEdit(removed = added, added = removed)

    /** This edit and [other], of other strokes and images, as one. */
    operator fun plus(other: PageEdit) = PageEdit(removed + other.removed, added + other.added)

    /** The part of it on the pages that are wanted ([isWanted]). */
    fun onPages(isWanted: (pageId: String) -> Boolean) = PageEdit(removed.onPages(isWanted), added.onPages(isWanted))

    /**
     * This edit with what it adds put on the pages that [assign] says. What comes from one page to another
     * gets a new id there: rows are deleted by id alone, and a downloaded page inserts its own, so no id may
     * be on two pages.
     */
    fun assignAdded(assign: (PageContent) -> PageContent): PageEdit {
        val strokePages = removed.strokes.associate { it.id to it.pageId }
        val imagePages = removed.images.associate { it.id to it.pageId }
        val to = assign(added)
        return copy(
            added = PageContent(
                to.strokes.map { if ((strokePages[it.id] ?: it.pageId) == it.pageId) it else it.copy(id = newId()) },
                to.images.map { if ((imagePages[it.id] ?: it.pageId) == it.pageId) it else it.copy(id = newId()) },
            ),
        )
    }

    private fun newId() = UUID.randomUUID().toString()
}

/** What an edit did to one page's strokes, or to its images: [items] after it, and those that went and came. */
internal class EditResult<T>(val items: List<T>, val removed: List<T>, val added: List<T>)

/**
 * One page's items with [removed] out and [added] in. What is in both, by its [id], changes in its place;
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
