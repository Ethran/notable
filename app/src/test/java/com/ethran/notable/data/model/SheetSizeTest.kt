package com.ethran.notable.data.model

import org.junit.Assert.assertEquals
import org.junit.Test

class SheetSizeTest {

    // A Note Air 4C screen, held either way: the sheet does not depend on how it is held.
    private val screens = listOf(1860 to 2480, 2480 to 1860)

    @Test
    fun `upright paper is as wide as the screen's short side`() {
        for ((width, height) in screens) {
            assertEquals(SheetSize(1860, 2604), SheetSize.ofPaper(200f, 280f, width, height))
        }
    }

    @Test
    fun `wide paper is as wide as the screen's long side`() {
        for ((width, height) in screens) {
            assertEquals(SheetSize(2480, 1395), SheetSize.ofPaper(960f, 540f, width, height))
        }
    }

    @Test
    fun `square paper is as wide as the screen's short side`() {
        assertEquals(SheetSize(1860, 1860), SheetSize.ofPaper(500f, 500f, 2480, 1860))
    }
}
