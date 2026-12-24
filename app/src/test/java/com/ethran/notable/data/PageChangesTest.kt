package com.ethran.notable.data

import org.junit.Assert.assertEquals
import org.junit.Test

class PageChangesTest {
    @Test
    fun `pages of one edit are saved together, also those joined by a page between them`() {
        fun changes(vararg editedWith: String) = PageChanges().also { it.editedWith += editedWith }
        val changes = mapOf(
            "a" to changes("a", "b"), "x" to changes("x"), "c" to changes("b", "c"),
            "scrolled" to changes(), "b" to changes("a", "b", "c"),
        )
        assertEquals(
            setOf(setOf("a", "b", "c"), setOf("x"), setOf("scrolled")),
            changes.groups().map { it.keys }.toSet(),
        )
    }
}
