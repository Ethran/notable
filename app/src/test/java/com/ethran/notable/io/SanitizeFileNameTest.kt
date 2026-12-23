package com.ethran.notable.io

import org.junit.Assert.assertEquals
import org.junit.Test

class SanitizeFileNameTest {
    /** An export is named after its notebook, and a dot in a title starts no extension. */
    @Test
    fun aLongTitleWithADot_isCutAtItsEnd() {
        assertEquals(
            "1. Introduction to Algebraic Topology and Homotopy Theory with Applications to D",
            sanitizeFileName("1. Introduction to Algebraic Topology and Homotopy Theory with Applications to Data"),
        )
    }

    @Test
    fun aLongFileName_keepsItsExtension() {
        assertEquals("a".repeat(76) + ".pdf", sanitizeFileName("a".repeat(100) + ".pdf"))
    }
}
