package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ExportPageRangeTest {

    private val pageIds = listOf("a", "b", "c", "d", "e")

    @Test
    fun `chosen pages keep the notebook's page numbers and order`() {
        assertEquals(listOf(2 to "b", 4 to "d", 5 to "e"), selectPages(pageIds, setOf(5, 2, 4)))
        assertEquals(pageIds.mapIndexed { i, id -> i + 1 to id }, selectPages(pageIds, null))
    }

    @Test
    fun `an export of some pages is named after them, so it doesn't replace the whole book's file`() {
        assertEquals("Book", bookFileName("Book", null))
        assertEquals("Book-p3", bookFileName("Book", setOf(3)))
        assertEquals("Book-p1-3_10", bookFileName("Book", setOf(10, 1, 2, 3)))
    }

    @Test
    fun `a long title keeps the page suffix after the final sanitizing`() {
        val title = sanitizeFileName("A".repeat(90))
        val name = sanitizeFileName(bookFileName(title, setOf(1)))
        assertEquals("A".repeat(77) + "-p1", name)
        assertNotEquals(sanitizeFileName(bookFileName(title, null)), name)
    }

    @Test
    fun `a range list reads and writes the same pages`() {
        assertEquals(setOf(1, 2, 3, 10), parsePageRanges(" 1-3 , 10,", pageCount = 12))
        assertEquals("1-3, 5, 10-11", formatPageRanges(setOf(11, 1, 2, 3, 5, 10)))
        assertEquals(emptySet<Int>(), parsePageRanges("", pageCount = 12))
    }

    @Test
    fun `a range list naming pages the notebook lacks is rejected`() {
        assertNull(parsePageRanges("3-20", pageCount = 12))
        assertNull(parsePageRanges("0", pageCount = 12))
        assertNull(parsePageRanges("5-3", pageCount = 12))
        assertNull(parsePageRanges("2-", pageCount = 12))
        assertNull(parsePageRanges("a", pageCount = 12))
        assertNull(parsePageRanges("99999999999", pageCount = 12))
    }
}
