package com.ethran.notable.editor.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class ThumbnailBitmapsTest {
    @Test
    fun `a thumbnail is read wide enough to keep its lines whole, and no wider`() {
        val samples = listOf(2000, 465, 233, 232, 117, 116, 58).map { thumbnailSampleSize(stored = 1860, width = it) }
        assertEquals(listOf(1, 1, 1, 2, 2, 4, 8), samples)
        assertEquals("one whose width can't be read", 1, thumbnailSampleSize(stored = 0, width = 186))
    }
}
