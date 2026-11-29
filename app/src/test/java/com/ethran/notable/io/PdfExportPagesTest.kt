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
        assertEquals(PdfExportPart(A4_HEIGHT, 0f), onePdfPage(sheet.width, sheet.height))
    }

    @Test
    fun `a sheet of other proportions is one page of its own height`() {
        val slide = SheetSize(1800, 1012)
        assertEquals(PdfExportPart(335, 0f), onePdfPage(slide.width, slide.height))
    }

    @Test
    fun `an infinite page is cut into the A4 pages its content needs`() {
        // 1190 wide spans A4 at scale 0.5, so an A4 page shows 1684 page pixels.
        assertEquals(
            listOf(PdfExportPart(A4_HEIGHT, 0f), PdfExportPart(A4_HEIGHT, 1684f), PdfExportPart(A4_HEIGHT, 3368f)),
            a4PdfPages(1190, contentBottom = 4000),
        )
        assertEquals(1, a4PdfPages(1190, contentBottom = 1684).size)
        assertEquals(2, a4PdfPages(1190, contentBottom = 1685).size)
    }

    @Test
    fun `a sheet page is cut into one PDF page per sheet its content reaches`() {
        // An A4 sheet at 304.8 dpi.
        val a4 = SheetSize(2519, 3564)
        val pageHeightPt = 842
        assertEquals(
            listOf(PdfExportPart(pageHeightPt, 0f), PdfExportPart(pageHeightPt, 3564f), PdfExportPart(pageHeightPt, 7128f)),
            sheetPdfPages(a4, contentBottom = 9000),
        )
        assertEquals(1, sheetPdfPages(a4, contentBottom = 3564).size)
        assertEquals(2, sheetPdfPages(a4, contentBottom = 3565).size)
        assertEquals("an empty page is still one sheet", 1, sheetPdfPages(a4, contentBottom = 0).size)
        assertEquals(PdfExportPart(335, 1012f), sheetPdfPages(SheetSize(1800, 1012), contentBottom = 1500)[1])
    }

    @Test
    fun `a sheet page counts the whole sheets its content reaches`() {
        val sheet = SheetSize(1000, 1500)
        assertEquals(1, sheetCount(sheet, 0))
        assertEquals(1, sheetCount(sheet, 1500))
        assertEquals(41, sheetCount(sheet, 60_523))
    }

    /** A screen taller than A4 (a Palma, 824 x 1648) doesn't add a blank page to a short page. */
    @Test
    fun `a short page is one A4 page, also from a tall screen`() {
        assertEquals(1, a4PdfPages(824, contentBottom = 100).size)
        assertEquals(1, a4PdfPages(824, contentBottom = 0).size)
    }
}
