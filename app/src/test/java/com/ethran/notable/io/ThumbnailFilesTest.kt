package com.ethran.notable.io

import com.ethran.notable.data.model.SheetSize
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

    private fun write(file: File) = file.apply { parentFile?.mkdirs(); writeText("x") }

    private fun key(revision: Long) = ThumbnailKey(revision, null)

    @Test
    fun theNewestRevisionIsTheGuess_andTheRevisionIsReadBackFromTheName() {
        val dir = tmp.root
        write(thumbnailFile(dir, page, key(1_000))!!)
        write(thumbnailFile(dir, page, key(3_000))!!)
        write(thumbnailFile(dir, page, key(2_000))!!)
        write(thumbnailFile(dir, other, key(9_000))!!)

        val file = latestThumbnail(dir, page)!!
        assertEquals(thumbnailFile(dir, page, key(3_000))!!, file)
        assertEquals(3_000L, thumbnailRevision(file))
    }

    @Test
    fun aWriteInProgress_isNoThumbnail_butGoesWithThePage() {
        val dir = tmp.root
        val temp = write(File(thumbnailFile(dir, page, key(5_000))!!.parentFile, "5000.webp.123.tmp"))
        assertNull(thumbnailRevision(temp))
        assertNull(latestThumbnail(dir, page))

        write(thumbnailFile(dir, page, key(4_000))!!)
        deleteThumbnails(dir, page)
        assertFalse(temp.exists())
        assertNull(latestThumbnail(dir, page))
    }

    @Test
    fun publishing_keepsOnlyThatRevision_ofThatPage() {
        val dir = tmp.root
        val old = write(thumbnailFile(dir, page, key(1_000))!!)
        val shown = write(thumbnailFile(dir, page, key(2_000))!!)
        val newer = write(thumbnailFile(dir, page, key(3_000))!!)
        val elsewhere = write(thumbnailFile(dir, other, key(1_000))!!)
        // Left over by a process that died mid-write.
        val staged = write(stagingFile(thumbnailFile(dir, page, key(4_000))!!))
        val temp = write(File(shown.parentFile, "4000.webp.new.123.tmp"))

        deleteThumbnailsExcept(dir, page, key(2_000))
        assertFalse(old.exists())
        assertTrue(shown.exists())
        assertFalse(newer.exists())
        assertFalse(staged.exists())
        assertFalse(temp.exists())
        assertTrue(elsewhere.exists())
    }

    // A page's revision can go back (a sync restoring it): publishing the older revision must
    // leave it the only thumbnail, so nothing picks the newer, wrong one.
    @Test
    fun aRevisionGoingBack_leavesOnlyItsThumbnail() {
        val dir = tmp.root
        write(thumbnailFile(dir, page, key(200))!!)
        write(thumbnailFile(dir, page, key(100))!!)
        deleteThumbnailsExcept(dir, page, key(100))
        assertEquals(thumbnailFile(dir, page, key(100))!!, latestThumbnail(dir, page))
    }

    // A new version of the background file, or another PDF page (a notebook reorder), makes another
    // key at the same revision; the revision is still read back from the name.
    @Test
    fun theKey_followsTheBackgroundFile_andThePdfPage() {
        val pdf = tmp.newFile("background.pdf").apply { writeText("v1") }
        val key = ThumbnailKey.of(1_000, 3, pdf.path)
        assertEquals(key, ThumbnailKey.of(1_000, 3, pdf.path))
        assertTrue(key != ThumbnailKey.of(1_000, 4, pdf.path))
        pdf.writeText("version 2")
        assertTrue(key != ThumbnailKey.of(1_000, 3, pdf.path))
        assertEquals(ThumbnailKey(1_000, null), ThumbnailKey.of(1_000, null, pdf.path))

        val file = write(thumbnailFile(tmp.root, page, key)!!)
        assertEquals(1_000L, thumbnailRevision(file))
        assertEquals(file, latestThumbnail(tmp.root, page))
    }

    // An infinite page's thumbnail starts where it was left scrolled to; a sheet's at its top.
    @Test
    fun theKey_followsTheScrollOfAnInfinitePage() {
        val pdf = tmp.newFile("background.pdf").apply { writeText("v1") }
        assertEquals(0, thumbnailTop(SheetSize(1000, 1400), 500))
        assertEquals(500, thumbnailTop(null, 500))
        assertEquals(0, thumbnailTop(null, -40))
        assertTrue(ThumbnailKey(1_000, null, 500) != ThumbnailKey(1_000, null, 0))
        for (key in listOf(ThumbnailKey(1_000, null, 500), ThumbnailKey.of(1_000, 3, pdf.path, 500))) {
            val file = write(thumbnailFile(tmp.root, page, key)!!)
            assertEquals(1_000L, thumbnailRevision(file))
        }
    }

    // Pages deleted with their notebook or by a sync leave their folders; only those go.
    @Test
    fun theFoldersOfMissingPages_areDeleted() {
        val dir = tmp.root
        val kept = write(thumbnailFile(dir, page, key(1_000))!!)
        val gone = write(thumbnailFile(dir, other, key(1_000))!!)

        deleteFoldersOfMissingPages(thumbnailFolders(dir), existingPageIds = setOf(page))
        assertTrue(kept.exists())
        assertFalse(gone.parentFile!!.exists())
    }

    @Test
    fun previewsOfTheOldLayouts_areDeleted() {
        val dir = tmp.root
        val legacy = listOf("thumbs", "screens", "thumbnails", "full").map { write(File(dir, "pages/previews/$it/$page/1000.webp")) }
        val current = write(thumbnailFile(dir, page, key(1_000))!!)
        val unrelated = write(File(dir, "pages/keep"))
        deleteLegacyPreviews(dir)
        legacy.forEach { assertFalse(it.path, it.exists()) }
        assertTrue(current.exists())
        assertTrue(unrelated.exists())
    }

    @Test
    fun noFolderYet_meansNoThumbnail() {
        assertNull(latestThumbnail(tmp.root, page))
        deleteThumbnails(tmp.root, page)
        deleteThumbnailsExcept(tmp.root, page, key(1))
    }

    @Test
    fun aStagedThumbnail_isNoRevision_untilPublished() {
        val dir = tmp.root
        val file = thumbnailFile(dir, page, key(7_000))!!
        write(stagingFile(file))
        assertNull(latestThumbnail(dir, page))
        assertTrue(publish(file))
        assertEquals(file, latestThumbnail(dir, page))
    }

    // Page ids come from sync: one that isn't a plain name gets no folder, so nothing outside the
    // page's own folder is ever read or deleted.
    @Test
    fun anIdThatIsNoPlainName_namesNoFolder_andDeletesNothing() {
        val dir = tmp.root
        val sibling = write(File(thumbnailsDir(dir).parentFile, "full/keep.webp"))
        val other = write(thumbnailFile(dir, page, key(1_000))!!)
        for (id in listOf("", ".", "..", "../full", "a/b", "a\\b", "x\u0000y", "/abs")) {
            assertNull(id, thumbnailFile(dir, id, key(1)))
            deleteThumbnails(dir, id)
            deleteThumbnailsExcept(dir, id, key(1))
            assertNull(id, latestThumbnail(dir, id))
        }
        assertTrue(sibling.exists())
        assertTrue(other.exists())
        assertTrue(thumbnailsDir(dir).exists())
    }
}
