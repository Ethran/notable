package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream

class SaveNamedByContentTest {
    @get:Rule
    val folder = TemporaryFolder()

    /** Where the background picker lists every file. */
    private lateinit var pdfs: File

    @Before
    fun setUp() {
        pdfs = folder.newFolder("pdfs")
    }

    private fun save(content: String) = save(content.byteInputStream())

    private fun save(content: InputStream) = saveNamedByContent(content, "scan.pdf", pdfs)

    /** Two different files called scan.pdf, as from two folders: neither replaces the other. */
    @Test
    fun filesThatShareANameButNotTheirBytes_areKeptApart() {
        val first = save("first")
        val second = save("second")

        assertEquals("first", first.readText())
        assertEquals("second", second.readText())
        assertEquals("The same file reuses its copy", first, save("first"))
        assertEquals("The picker shows the original name", "scan", withoutContentHash(first.nameWithoutExtension))
    }

    /** A file from the cloud can stop coming halfway. */
    @Test
    fun aFileThatBreaksOff_leavesNothing_andTheCopyInUseWhole() {
        val copy = save("whole file")
        val connectionLost = object : InputStream() {
            override fun read() = throw IOException("Connection lost")
        }

        assertThrows(IOException::class.java) {
            save(SequenceInputStream("whole".byteInputStream(), connectionLost))
        }
        assertEquals("whole file", copy.readText())
        assertEquals(setOf(pdfs, copy), folder.root.walk().minus(folder.root).toSet())
    }
}
