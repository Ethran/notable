package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SanitizeFileNameTest {
    /** An export is named after its notebook, whose title can have a dot near its start. */
    @Test
    fun aLongTitleWithAnEarlyDot_isCutAtItsEnd() {
        assertEquals(
            "1. Introduction to Algebraic Topology and Homotopy Theory with Applications to D",
            sanitizeFileName("1. Introduction to Algebraic Topology and Homotopy Theory with Applications to Data"),
        )
    }

    /** Under one name, the export of one volume would replace the other's. */
    @Test
    fun aLongName_keepsWhatFollowsItsLastDot() {
        val series = "Lecture notes on ".repeat(5)

        assertNotEquals(sanitizeFileName("$series vol. 1 Basics"), sanitizeFileName("$series vol. 2 Proofs"))
        assertEquals("a".repeat(76) + ".pdf", sanitizeFileName("a".repeat(100) + ".pdf"))
    }

    @Test
    fun aLongTitle_isNotCutInsideAnEmoji() {
        assertEquals("a".repeat(79), sanitizeFileName("a".repeat(79) + "😀"))
        // Nothing is left in front of the dot, and the name must not start with it.
        assertEquals("a".repeat(78), sanitizeFileName("😀." + "a".repeat(78)))
    }
}
