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

    private fun save(content: InputStream, edit: (File) -> Unit = {}) =
        saveNamedByContent(content, "scan.pdf", pdfs, edit)

    /** Two different files called scan.pdf, as from two folders: neither replaces the other. */
    @Test
    fun filesThatShareANameButNotTheirBytes_areKeptApart() {
        val first = save("first")
        val second = save("second")

        assertEquals("first", first.readText())
        assertEquals("second", second.readText())
        first.setLastModified(1000)
        assertEquals("The same file reuses its copy", first, save("first"))
        assertEquals("Thumbnails made from the copy stay current", 1000, first.lastModified())
        assertEquals("The picker shows the original name", "scan", withoutContentHash(first.nameWithoutExtension))
    }

    /** An image is scaled to the screen, so the same one comes out in another size after a rotation. */
    @Test
    fun theSameImageInAnotherSize_leavesTheFirstAsItIs() {
        val large = save("image".byteInputStream()) { it.writeText("large") }
        val small = save("image".byteInputStream()) { it.writeText("small") }

        assertEquals("large", large.readText())
        assertEquals("small", small.readText())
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
