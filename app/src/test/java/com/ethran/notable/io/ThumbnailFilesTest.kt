package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ThumbnailFilesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val page = "0b7c2d0e-1111-4c4c-9a9a-123456789abc"
    private val other = "0b7c2d0e-2222-4c4c-9a9a-123456789abc"

    private fun write(file: File) = file.apply { parentFile.mkdirs(); writeText("x") }

    @Test
    fun theNewestRevisionWins_andTheRevisionIsReadBackFromTheName() {
        val dir = tmp.root
        write(thumbnailFile(dir, page, 1_000))
        write(thumbnailFile(dir, page, 3_000))
        write(thumbnailFile(dir, page, 2_000))
        write(thumbnailFile(dir, other, 9_000))

        val (file, revision) = latestThumbnail(dir, page)!!
        assertEquals(3_000L, revision)
        assertEquals(thumbnailFile(dir, page, 3_000), file)
        assertEquals(3_000L, thumbnailRevision(file, page))
        assertNull(thumbnailRevision(file, other))
    }

    @Test
    fun aWriteInProgress_isNoThumbnail_butGoesWithThePage() {
        val dir = tmp.root
        val temp = write(File(thumbnailsDir(dir), "$page-5000.webp.123.tmp"))
        assertNull(latestThumbnail(dir, page))

        write(thumbnailFile(dir, page, 4_000))
        deleteThumbnails(dir, page)
        assertFalse(temp.exists())
        assertNull(latestThumbnail(dir, page))
    }

    @Test
    fun publishing_deletesOnlyOlderRevisionsOfThatPage() {
        val dir = tmp.root
        val old = write(thumbnailFile(dir, page, 1_000))
        val shown = write(thumbnailFile(dir, page, 2_000))
        val newer = write(thumbnailFile(dir, page, 3_000))
        val elsewhere = write(thumbnailFile(dir, other, 1_000))

        deleteThumbnailsBefore(dir, page, 2_000)
        assertFalse(old.exists())
        assertTrue(shown.exists())
        assertTrue(newer.exists())
        assertTrue(elsewhere.exists())
    }

    @Test
    fun thumbnailsOfTheOldLayout_areDeleted() {
        val dir = tmp.root
        val legacy = write(File(dir, "pages/previews/thumbs/$page.webp"))
        val current = write(thumbnailFile(dir, page, 1_000))
        deleteLegacyThumbnails(dir)
        assertFalse(legacy.exists())
        assertTrue(current.exists())
    }

    @Test
    fun noFolderYet_meansNoThumbnail() {
        assertNull(latestThumbnail(tmp.root, page))
        deleteThumbnails(tmp.root, page)
    }
}
