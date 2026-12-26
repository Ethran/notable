package com.ethran.notable.editor.drawing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.db.Image
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** An image's file is read once, with the pixels it needs. A deleted file shows what is kept. */
@RunWith(AndroidJUnit4::class)
class ImageCacheTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val files = mutableListOf<File>()

    /** An image 200 x 150 on the page, whose file has twice as many pixels each way. */
    private fun image(y: Int = 0): Image {
        val file = File.createTempFile("image", ".png").also { files += it }
        file.outputStream().use { createBitmap(400, 300).compress(Bitmap.CompressFormat.PNG, 100, it) }
        return Image(y = y, width = 200, height = 150, uri = Uri.fromFile(file).toString(), pageId = "page")
    }

    @After
    fun deleteFiles() = files.forEach { it.delete() }

    @Test
    fun anImageIsReadAgain_onlyForMorePixels() {
        val cache = ImageCache(context)
        val image = image()
        val half = cache.bitmapOf(image, zoom = 1f)!!
        assertEquals(200, half.width)
        assertSame("moved, zoomed out", half, cache.bitmapOf(image.copy(x = 70), zoom = 0.4f))

        val whole = cache.bitmapOf(image, zoom = 1.1f)!!
        assertEquals(400, whole.width)
        assertSame("the file has no more", whole, cache.bitmapOf(image, zoom = 5f))
    }

    @Test
    fun decodeAhead_keepsTheNearestThatFit() = runBlocking {
        val cache = ImageCache(context, maxBytes = 2 * 200 * 150 * 4)
        val far = image(y = 5000)
        val near = listOf(image(y = 100), image(y = 900))
        cache.decodeAhead(listOf(far) + near, zoom = 1f, areaInView = Rect(0, 0, 1000, 1000))
        deleteFiles()
        near.forEach { assertNotNull("at ${it.y}", cache.bitmapOf(it, zoom = 1f)) }
        assertNull(cache.bitmapOf(far, zoom = 1f))
    }

    @Test
    fun anImageLargerThanTheMemory_isDrawnAndPushesNothingOut() {
        val cache = ImageCache(context, maxBytes = 200 * 150 * 4)
        val small = image()
        val kept = cache.bitmapOf(small, zoom = 1f)
        assertEquals(400, cache.bitmapOf(image(), zoom = 2f)?.width)
        assertSame(kept, cache.bitmapOf(small, zoom = 1f))
    }
}
