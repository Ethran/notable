package com.ethran.notable.io

import com.ethran.notable.data.datastore.A4_HEIGHT
import com.ethran.notable.data.datastore.A4_WIDTH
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
        val scale = A4_WIDTH.toFloat() / sheet.width
        assertEquals(listOf(PdfExportPart(A4_HEIGHT, 0f)), pdfExportPages(sheet, sheet.height, scale, paginate = true))
    }

    @Test
    fun `a sheet of other proportions is one page of its own height`() {
        val slide = SheetSize(1800, 1012)
        val scale = A4_WIDTH.toFloat() / slide.width
        assertEquals(listOf(PdfExportPart(335, 0f)), pdfExportPages(slide, slide.height, scale, paginate = true))
    }

    @Test
    fun `an infinite page is cut into A4 pages, or kept whole`() {
        // At scale 0.5 an A4 page shows 1684 page pixels.
        assertEquals(
            listOf(PdfExportPart(A4_HEIGHT, 0f), PdfExportPart(A4_HEIGHT, 1684f), PdfExportPart(A4_HEIGHT, 3368f)),
            pdfExportPages(null, 4000, 0.5f, paginate = true),
        )
        assertEquals(listOf(PdfExportPart(2000, 0f)), pdfExportPages(null, 4000, 0.5f, paginate = false))
    }
}
