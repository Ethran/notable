package com.ethran.notable.io

private val RANGE_PART = Regex("""(\d+)\s*[-–]\s*(\d+)""")

/** [pages] as runs of consecutive page numbers, in order. */
internal fun pageRuns(pages: Set<Int>): List<IntRange> {
    val runs = mutableListOf<IntRange>()
    pages.sorted().forEach { page ->
        val last = runs.lastOrNull()
        if (last != null && page == last.last + 1) runs[runs.lastIndex] = last.first..page
        else runs.add(page..page)
    }
    return runs
}

/** [pages] written as a range list, such as "1-3, 10". */
fun formatPageRanges(pages: Set<Int>): String =
    pageRuns(pages).joinToString(", ") { if (it.first == it.last) "${it.first}" else "${it.first}-${it.last}" }

/**
 * The page numbers a range list such as "1-3, 10" names, or null if it names a page outside
 * 1..[pageCount] or isn't a range list. Blank text names no pages.
 */
fun parsePageRanges(text: String, pageCount: Int): Set<Int>? {
    val pages = mutableSetOf<Int>()
    for (part in text.split(',').map { it.trim() }.filter { it.isNotEmpty() }) {
        val match = RANGE_PART.matchEntire(part)
        val first = (match?.groupValues?.get(1) ?: part).toIntOrNull() ?: return null
        val last = match?.groupValues?.get(2)?.toIntOrNull() ?: if (match == null) first else return null
        if (first < 1 || first > last || last > pageCount) return null
        pages.addAll(first..last)
    }
    return pages
}
