package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ExportPageRangeTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun parseAndFormatRoundTrip() {
        val pages = setOf(1, 2, 3, 7, 10, 11)
        assertEquals("1-3, 7, 10-11", formatPageRanges(pages))
        assertEquals(pages, parsePageRanges(" 1-3, 7, 10–11 ", 12))
        assertEquals(emptySet<Int>(), parsePageRanges("  ", 12))
    }

    @Test
    fun parseRejectsOutOfRangeOrMalformed() {
        assertNull(parsePageRanges("0", 5))
        assertNull(parsePageRanges("6", 5))
        assertNull(parsePageRanges("4-2", 5))
        assertNull(parsePageRanges("1-a", 5))
        assertNull(parsePageRanges("1-2-3", 5))
    }

    @Test
    fun selectPagesMatchesIdsInBookOrder() {
        val pageIds = listOf("a", "b", "c", "d", "e")
        assertEquals(
            listOf(2 to "b", 4 to "d", 5 to "e"),
            selectPages(pageIds, setOf("e", "b", "d", "deleted")),
        )
        assertEquals(pageIds.mapIndexed { i, id -> i + 1 to id }, selectPages(pageIds, null))
    }

    @Test
    fun bookFileNameFormatsShortPageListsAndPreservesSuffixForLongTitles() {
        assertEquals("Book", bookFileName("Book", null))
        assertEquals("Book-p3", bookFileName("Book", setOf(3)))
        assertEquals("Book-p1-3_10", bookFileName("Book", setOf(10, 1, 2, 3)))

        val longTitle = "A".repeat(90)
        val partial = sanitizeFileName(bookFileName(longTitle, setOf(1)))
        assertTrue(partial.endsWith("-p1"))
        assertTrue(partial.length <= MAX_FILE_NAME_LENGTH)
        assertNotEquals(sanitizeFileName(bookFileName(longTitle, null)), partial)
    }

    @Test
    fun bookFileNameShortensLongDisjointListsWithUniqueHash() {
        val title = "Linear Algebra Lecture Notes"
        val oddPages = (1..49 step 2).toSet()
        val evenPages = (2..50 step 2).toSet()

        val oddName = sanitizeFileName(bookFileName(title, oddPages))
        val evenName = sanitizeFileName(bookFileName(title, evenPages))

        assertTrue("Title stays intact: $oddName", oddName.startsWith("$title-25pages-"))
        assertTrue(oddName.length <= MAX_FILE_NAME_LENGTH)
        assertEquals(oddName, sanitizeFileName(bookFileName(title, oddPages)))
        assertNotEquals("Different subsets of equal size must not collide", oddName, evenName)
    }

    @Test
    fun uniqueFilePicksFreeNameWithoutOverwriting() {
        val dir = folder.root
        val first = uniqueFile(dir, "Thesis.pdf")
        assertEquals("Thesis.pdf", first.name)
        assertTrue(first.createNewFile())

        val second = uniqueFile(dir, "Thesis.pdf")
        assertEquals("Thesis (1).pdf", second.name)
        assertTrue(second.createNewFile())

        val third = uniqueFile(dir, "Thesis.pdf")
        assertEquals("Thesis (2).pdf", third.name)
    }
}
