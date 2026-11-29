package com.ethran.notable.data

import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.ScreenSizeRule
import com.ethran.notable.testing.SheetPageViews
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** A page's cached background is rendered for the width its page's sheet stores. */
@RunWith(AndroidJUnit4::class)
class BackgroundRenderWidthTest {

    // Held upright, smaller than the sheet either way.
    @get:Rule
    val screen = ScreenSizeRule(400, 500)

    /** A PDF page is rendered for its sheet's width, wider than this screen, as on a page made on a bigger one. */
    @Test
    fun aPdfPage_isRenderedForItsSheetsWidth_notThisScreens() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val pdf = File(context.cacheDir, "wide.pdf")
        val document = PdfDocument()
        try {
            document.finishPage(document.startPage(PdfDocument.PageInfo.Builder(300, 200, 1).create()))
            pdf.outputStream().use { document.writeTo(it) }
        } finally {
            document.close()
        }
        try {
            SheetPageViews(context).use { views ->
                val page = Page(sheet = SheetSize(700, 467), background = pdf.path, backgroundType = BackgroundType.Pdf(0).key)
                views.data.db.pageDao().create(page)
                views.open(page.id, 500, 400)
                val background = views.data.pageDataManager.getBackground(page.id)
                val bitmap = background.bitmap
                assertNotNull(bitmap)
                assertTrue("asked for ${background.renderWidth} wide", background.renderWidth >= 700)
                assertTrue("rendered ${bitmap!!.width} wide", bitmap.width >= 700)
            }
        } finally {
            pdf.delete()
        }
    }
}
