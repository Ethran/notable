package com.ethran.notable.io

import com.ethran.notable.data.datastore.A4_HEIGHT
import com.ethran.notable.data.model.PageFormat
import com.ethran.notable.data.model.SheetOrientation
import com.ethran.notable.data.model.SheetSize
import org.junit.Assert.assertEquals
import org.junit.Test

class PdfExportPagesTest {

    @Test
    fun `an A4 sheet is one A4 page, though rounding makes it a hair taller than one`() {
        // 1404 x 1987: an A4 page at that width holds 1986.84 page pixels.
        val sheet = PageFormat.A4.sheetSize(SheetOrientation.PORTRAIT, 1404, 1872)!!
        assertEquals(listOf(PdfExportPart(A4_HEIGHT, 0f)), pdfExportPages(sheet.width, sheet.height, paginate = false))
    }

    @Test
    fun `a sheet of other proportions is one page of its own height`() {
        val slide = SheetSize(1800, 1012)
        assertEquals(listOf(PdfExportPart(335, 0f)), pdfExportPages(slide.width, slide.height, paginate = false))
    }

    @Test
    fun `an infinite page is cut into A4 pages, or kept whole`() {
        // 1190 wide spans A4 at scale 0.5, so an A4 page shows 1684 page pixels.
        assertEquals(
            listOf(PdfExportPart(A4_HEIGHT, 0f), PdfExportPart(A4_HEIGHT, 1684f), PdfExportPart(A4_HEIGHT, 3368f)),
            pdfExportPages(1190, 4000, paginate = true),
        )
        assertEquals(listOf(PdfExportPart(2000, 0f)), pdfExportPages(1190, 4000, paginate = false))
    }

    @Test
    fun `the border below the content starts no page of its own`() {
        // Content that ends at the first page break, and the 50-pixel border below it.
        assertEquals(1, pdfExportPages(1190, 1684 + 50, paginate = true).size)
        assertEquals(2, pdfExportPages(1190, 1684 + 51, paginate = true).size)
    }
}
