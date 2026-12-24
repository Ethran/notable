package com.ethran.notable.io

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RenderPdfClipsTest {

    private lateinit var pdfFile: File

    @Before
    fun setUp() {
        val cacheDir = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        pdfFile = File.createTempFile("render-clips-test-", ".pdf", cacheDir)
        val document = PdfDocument()
        try {
            val pageInfo = PdfDocument.PageInfo.Builder(200, 200, 1).create()
            val page = document.startPage(pageInfo)
            val paint = Paint().apply { style = Paint.Style.FILL }
            paint.color = Color.BLACK
            page.canvas.drawRect(0f, 0f, 100f, 100f, paint)
            paint.color = Color.RED
            page.canvas.drawRect(100f, 100f, 200f, 200f, paint)
            document.finishPage(page)
            FileOutputStream(pdfFile).use { document.writeTo(it) }
        } finally {
            document.close()
        }
    }

    @After
    fun tearDown() {
        pdfFile.delete()
    }

    @Test
    fun muPdfClipPoolRendersMultipleBatchesAndDropsOutOfBoundsClips() {
        val clips = listOf(
            Rect(0, 0, 200, 200),
            Rect(200, 200, 400, 400),
            Rect(0, 500, 200, 700),
        )
        repeat(2) {
            val rendered = renderPdfClips(
                path = pdfFile.absolutePath,
                pageIndex = 0,
                targetWidthPx = 400,
                clips = clips,
                muPdf = true,
            )
            assertEquals(3, rendered.size)
            val topLeft = rendered[0]
            val bottomRight = rendered[1]
            assertNotNull(topLeft)
            assertNotNull(bottomRight)
            assertNull(rendered[2])
            assertEquals(Color.BLACK, topLeft!!.bitmap.getPixel(50, 50))
            assertEquals(Color.RED, bottomRight!!.bitmap.getPixel(50, 50))
            topLeft.bitmap.recycle()
            bottomRight.bitmap.recycle()
        }
    }

    @Test
    fun muPdfClipRenderStopsWhenKeepGoingTurnsFalse() {
        val clips = List(8) { i -> Rect((i % 4) * 100, (i / 4) * 200, (i % 4 + 1) * 100, (i / 4 + 1) * 200) }
        val checks = AtomicInteger()
        // Checks 1 & 2 pass before MuPdfClipBatch starts; check 3+ inside the worker pool aborts it.
        val rendered = renderPdfClips(
            path = pdfFile.absolutePath,
            pageIndex = 0,
            targetWidthPx = 400,
            clips = clips,
            muPdf = true,
            keepGoing = { checks.incrementAndGet() <= 2 },
        )
        assertEquals(clips.size, rendered.size)
        assertTrue(checks.get() >= 3)
        assertTrue(rendered.all { it == null })
    }
}
