package com.ethran.notable.io

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.testing.PageDataTestHarness
import com.ethran.notable.testing.testStroke
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ExportedContentTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun anExport_showsStrokesOverImages_alsoBesideAnImageThatIsMissing() = runBlocking {
        val data = PageDataTestHarness(context)
        val file = File(context.cacheDir, "exported-content-test.png")
        try {
            val red = createBitmap(20, 10).apply { eraseColor(Color.RED) }
            file.outputStream().use { red.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val page = Page(sheet = SheetSize(600, 800)).also { data.db.pageDao().create(it) }
            val uri = Uri.fromFile(file).toString()
            val image = Image(x = 50, y = 50, width = 200, height = 100, uri = uri, pageId = page.id)
            val missing = Image(x = 300, y = 50, width = 200, height = 100, uri = "$uri.gone", pageId = page.id)
            data.db.ImageDao().create(listOf(missing, image))
            // 100 to 140 across, 100 to 108 down.
            data.db.strokeDao().create(listOf(testStroke(page.id)))

            val renderer = PageContentRenderer(context, data.appRepository.pageRepository, data.appRepository)
            for ((top, target) in listOf(0 to RenderTarget.Full, 60 to RenderTarget.Thumbnail(600, top = 60))) {
                val bitmap = renderer.renderPageBitmap(page.id, target)
                assertEquals("image, from $top", Color.RED, bitmap[200, 130 - top])
                assertTrue("stroke, from $top", (100..140).any { x ->
                    (98..110).any { y -> Color.red(bitmap[x, y - top]) < 128 }
                })
            }
        } finally {
            file.delete()
            data.close()
        }
    }
}
