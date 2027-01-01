package com.ethran.notable.editor.notebook

import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.editor.OpenPage
import org.junit.Assert.assertEquals
import org.junit.Test

/** What becomes of a strip once its notebook has other pages. */
class NotebookStripTest {
    /** The notebook with pages [ids]; those in [missing] are listed, but have no record. */
    private fun strip(ids: String, missing: String = "", width: (Char) -> Int = { 800 }) = NotebookStrip(
        "book", ids.map { "$it" },
        ids.toList().mapIndexedNotNull { number, id ->
            if (id in missing) null else OpenPage("$id", Page(id = "$id", sheet = SheetSize(width(id), 1000)), number)
        },
    )

    @Test
    fun `the nearest page is the one itself, one after it, or before it, that is here`() {
        val strip = strip("abcde", missing = "d")
        val nearest = listOf("abcde", "abde", "abd", "xyz").map { left -> strip.nearestRemaining("c", left.map { "$it" }) }
        assertEquals(listOf("c", "e", "b", null), nearest)
    }

    @Test
    fun `a strip goes on from another only if none of its pages has moved`() {
        val strip = strip("abc")
        fun goesOn(ids: String, missing: String = "", width: (Char) -> Int = { 800 }) =
            strip(ids, missing, width).isExtensionOf(strip)
        assertEquals(listOf(true, true), listOf(goesOn("abcde"), goesOn("abcde", missing = "d")))
        assertEquals(listOf(false, false), listOf(goesOn("ab"), goesOn("axbc")))
        assertEquals("centred on a wider page", false, goesOn("abcd") { if (it == 'd') 900 else 800 })
    }
}
