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

    /** The files a folder listing shows, as the background picker lists them. */
    private fun listedFiles() = tmp.root.listFiles()!!.filter { it.isFile }.map { it.name }.sorted()

    /** Two different files called scan.pdf, as from two folders: neither replaces the other. */
    @Test
    fun filesThatShareANameButNotTheirBytes_areKeptApart() {
        val first = save("scan.pdf", "first")
        val second = save("scan.pdf", "second")

        assertNotEquals(first, second)
        assertEquals("first", first.readText())
        assertEquals("second", second.readText())
        assertEquals("pdf", first.extension)
        assertEquals("scan", withoutContentHash(first.nameWithoutExtension))
    }

    /** The same file imported again reuses its copy, and the listing shows no temporary file. */
    @Test
    fun theSameBytesAgain_reuseTheFile() {
        val first = save("photo.jpg", "same")
        val again = save("photo.jpg", "same")

        assertEquals(first, again)
        assertEquals(listOf(first.name), listedFiles())
    }

    /** A copy cut short under the final name, as power loss can leave it, is written again. */
    @Test
    fun aTargetCutShort_isReplaced() {
        val whole = save("scan.pdf", "whole file")
        whole.writeText("whole")

        assertEquals(whole, save("scan.pdf", "whole file"))
        assertEquals("whole file", whole.readText())
    }
}
