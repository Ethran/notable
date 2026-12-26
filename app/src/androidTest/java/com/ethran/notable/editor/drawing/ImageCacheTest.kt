package com.ethran.notable.editor.drawing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.core.graphics.get
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Image
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.onMain
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** An image's file is read once, with the pixels it needs. A deleted file shows what is kept. */
@RunWith(AndroidJUnit4::class)
class ImageCacheTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val files = mutableListOf<File>()

    /** A red image 200 x 150 on the page, whose file has twice as many pixels each way. */
    private fun image(y: Int = 0, pageId: String = "page"): Image {
        val file = File.createTempFile("image", ".png").also { files += it }
        val red = createBitmap(400, 300).apply { eraseColor(Color.RED) }
        file.outputStream().use { assertTrue(red.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return Image(y = y, width = 200, height = 150, uri = Uri.fromFile(file).toString(), pageId = pageId)
    }

    @After
    fun deleteFiles() = files.forEach { it.delete() }

    @Test
    fun anImageIsReadAgain_onlyForMorePixels() {
        val cache = ImageCache(context)
        val image = image()
        val small = cache.bitmapOf(image, zoom = 1.13f)!!
        assertEquals(226f, small.width.toFloat(), 1f)
        assertSame("moved, at the same zoom", small, cache.bitmapOf(image.copy(x = 70), zoom = 1.13f))
        assertSame("zoomed out", small, cache.bitmapOf(image, zoom = 0.4f))

        val whole = cache.bitmapOf(image, zoom = 3f)!!
        assertEquals(400, whole.width)
        assertSame("the file has no more", whole, cache.bitmapOf(image, zoom = 5f))
    }

    @Test
    fun decodeAhead_keepsTheNearestThatFit() = runBlocking {
        val cache = ImageCache(context, maxBytes = 2 * 200 * 150 * 4)
        val far = image(y = 5000)
        val near = listOf(image(y = 100), image(y = 900))
        val samePhoto = near[0].copy(y = 200)
        cache.decodeAhead(listOf(far, samePhoto) + near, zoom = 1f, areaInView = Rect(0, 0, 1000, 1000))
        deleteFiles()
        near.forEach { assertNotNull("at ${it.y}", cache.bitmapOf(it, zoom = 1f)) }
        assertNull(cache.bitmapOf(far, zoom = 1f))
    }

    @Test
    fun anImageLargerThanTheMemory_isKeptAsLargeAsFits() {
        val cache = ImageCache(context, maxBytes = 200 * 150 * 4)
        val image = image()
        val bitmap = cache.bitmapOf(image, zoom = 2f)!!
        assertEquals(200, bitmap.width)
        assertSame(bitmap, cache.bitmapOf(image, zoom = 2f))
    }

    @Test
    fun openedPage_drawsItsImagesWithoutTheirFiles() = runBlocking {
        SheetPageViews(context).use { views ->
            val pageId = views.seedPage(sheet = null)
            views.data.db.ImageDao().create(image(pageId = pageId))
            val page = views.open(pageId, width = 400, height = 600)
            deleteFiles()
            onMain {
                assertTrue(page.redrawIfLoaded())
                assertEquals(Color.RED, page.windowedBitmap[50, 50])
            }
        }
    }
}
