package com.ethran.notable.editor.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailBitmapsTest {
    @Test
    fun `a thumbnail is decoded smaller, but no narrower than asked for`() {
        val samples = listOf(2000, 1860, 931, 930, 500, 465, 186).map { thumbnailSampleSize(stored = 1860, width = it) }
        assertEquals(listOf(1, 1, 1, 2, 2, 4, 8), samples)
        assertEquals("one whose width can't be read", 1, thumbnailSampleSize(stored = 0, width = 186))
    }
}
