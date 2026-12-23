package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class NameByContentTest {
    private fun name(fileName: String, content: String) = nameByContent(fileName, content.byteInputStream())

    /** Two different files called scan.pdf, as from two folders: their copies stay apart. */
    @Test
    fun filesThatShareANameButNotTheirBytes_getDifferentNames() {
        val first = name("scan.pdf", "first")

        assertNotEquals(first, name("scan.pdf", "second"))
        assertEquals("The same file reuses its copy", first, name("scan.pdf", "first"))
        assertEquals("The picker shows the original name", "scan", withoutContentHash(first.removeSuffix(".pdf")))
    }
}
