package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SaveNamedByContentTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun save(name: String, text: String) =
        saveNamedByContent(tmp.root, name) { it.write(text.toByteArray()) }

    /** Two different files called scan.pdf, as from two folders: neither replaces the other. */
    @Test
    fun filesThatShareANameButNotTheirBytes_areKeptApart() {
        val first = save("scan.pdf", "first")
        val second = save("scan.pdf", "second")

        assertNotEquals(first, second)
        assertEquals("first", first.readText())
        assertEquals("second", second.readText())
        assertEquals("pdf", first.extension)
    }

    /** The same file imported again reuses its copy, and no temporary file is left. */
    @Test
    fun theSameBytesAgain_reuseTheFile() {
        val first = save("photo.jpg", "same")
        val again = save("photo.jpg", "same")

        assertEquals(first, again)
        assertEquals(listOf(first.name), tmp.root.list()!!.toList())
    }
}
