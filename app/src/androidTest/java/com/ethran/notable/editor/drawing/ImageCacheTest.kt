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
import com.ethran.notable.data.PageContent
import com.ethran.notable.data.PageEdit
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.testing.SheetPageViews
import com.ethran.notable.testing.onMain
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** An image's file is read once, with the pixels it needs, and never by a draw. A deleted file shows what is kept. */
@RunWith(AndroidJUnit4::class)
class ImageCacheTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val files = mutableListOf<File>()
    private val view = Rect(0, 0, 1000, 1000)

    /** A red image 200 x 150 on the page, whose file has twice as many pixels each way. */
    private fun image(y: Int = 0, pageId: String = "page", config: Bitmap.Config = Bitmap.Config.ARGB_8888): Image {
        val file = File.createTempFile("image", ".png").also { files += it }
        val red = createBitmap(400, 300, config).apply { eraseColor(Color.RED) }
        file.outputStream().use { assertTrue(red.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        return Image(y = y, width = 200, height = 150, uri = Uri.fromFile(file).toString(), pageId = pageId)
    }

    /** What [image] is drawn with at [zoom], once its file is read. */
    private suspend fun ImageCache.read(image: Image, zoom: Float): Bitmap? {
        decodeAhead(listOf(image), zoom)
        return bitmapOf(image)
    }

    @After
    fun deleteFiles() = files.forEach { it.delete() }

    @Test
    fun anImageIsReadAgain_onlyForMorePixels() = runBlocking {
        val cache = ImageCache(context)
        val image = image()
        val small = cache.read(image, zoom = 1.13f)!!
        assertEquals(226f, small.width.toFloat(), 1f)
        assertSame("moved, at the same zoom", small, cache.read(image.copy(x = 70), zoom = 1.13f))
        assertSame("zoomed out", small, cache.read(image, zoom = 0.4f))

        val whole = cache.read(image, zoom = 3f)!!
        assertEquals(400, whole.width)
        assertSame("the file has no more", whole, cache.read(image, zoom = 5f))

        val narrow = cache.read(image().copy(width = 50), zoom = 1f)!!
        assertEquals("a pixel for each it is shown on", 50 to 150, narrow.width to narrow.height)
    }

    @Test
    fun thoseOutsideTheView_areReadNearestFirst_besideThoseInView() = runBlocking {
        val cache = ImageCache(context, maxBytes = 3 * 200 * 150 * 4)
        val inView = listOf(image(y = 100), image(y = 900))
        val smallerCopy = inView[0].copy(y = 450, width = 100, height = 75)
        val far = image(y = 5000)
        val near = image(y = 425).copy(x = 2000)
        cache.decodeAhead(inView + smallerCopy, zoom = 1f)
        cache.decodeOthers(listOf(far, near, smallerCopy) + inView, zoom = 1f, areaInView = view)
        (inView + near).forEach { assertNotNull("at ${it.x}, ${it.y}", cache.bitmapOf(it)) }
        assertNull(cache.bitmapOf(far))
    }

    @Test
    fun imagesInViewThatDontFit_areKeptSmaller() = runBlocking {
        val cache = ImageCache(context, maxBytes = 2 * 200 * 150 * 4)
        // Not quite the shape of their files, as a resize rounds to whole pixels.
        val images = List(3) { image(y = 150 * it).copy(height = 145) }
        cache.decodeAhead(images, zoom = 1f)
        images.forEach { assertNotNull("at ${it.y}", cache.bitmapOf(it)) }
        assertFalse(cache.lacks(images, zoom = 1f, area = view))
    }

    /** Otherwise the images would push each other out in turn, and the page would be drawn again without end. */
    @Test
    fun anImageReadForACloserZoom_makesRoomForTheOthers() = runBlocking {
        val cache = ImageCache(context, maxBytes = 3 * 200 * 150 * 4)
        val images = List(3) { image(y = 150 * it) }
        assertNotNull(cache.read(images[0], zoom = 1.7f))
        cache.decodeAhead(images, zoom = 1f)
        assertFalse(cache.lacks(images, zoom = 1f, area = view))
    }

    /** As for the page and a selection pasted onto it. Read in turn, neither would have all its images in the end. */
    @Test
    fun imagesReadForTwoDrawsAtOnce_dontMix() = runBlocking {
        val cache = ImageCache(context, maxBytes = 3 * 200 * 150 * 4)
        val draws = List(2) { List(3) { image(y = 150 * it) } }
        draws.map { images -> launch { cache.decodeAhead(images, zoom = 1f) } }.joinAll()
        assertTrue(draws.any { images -> images.all { cache.bitmapOf(it) != null } })
    }

    /** Otherwise a page opened while a photo of the page before is being read wouldn't take the pen until that is done. */
    @Test(timeout = 30000)
    fun imagesThatAreThere_dontWaitForAnotherBeingRead() = runBlocking {
        val cache = ImageCache(context)
        val there = image()
        assertNotNull(cache.read(there, zoom = 1f))
        // The other one's bitmap is kept on the main thread, so its read can't end before that is free.
        val freeMain = CountDownLatch(1)
        launch(Dispatchers.Main) { freeMain.await() }
        launch(Dispatchers.Default) { cache.decodeAhead(listOf(image()), zoom = 1f) }
        delay(200.milliseconds)
        try {
            withTimeout(5.seconds) {
                cache.decodeAhead(emptyList(), zoom = 1f)
                cache.decodeAhead(listOf(there), zoom = 1f)
            }
        } finally {
            freeMain.countDown()
        }
    }

    @Test
    fun anImageLargerThanTheMemory_isKeptAsLargeAsFits() = runBlocking {
        val cache = ImageCache(context, maxBytes = 200 * 150 * 4)
        for (config in listOf(Bitmap.Config.ARGB_8888, Bitmap.Config.RGBA_F16)) {
            val image = image(config = config)
            val bitmap = cache.read(image, zoom = 2f)!!
            assertEquals(200, bitmap.width)
            assertSame("$config", bitmap, cache.read(image, zoom = 2f))
        }
    }

    @Test
    fun aFileThatFailed_isReadAgainButNotForEachDraw() = runBlocking {
        val cache = ImageCache(context)
        val image = image()
        val content = files.single().readBytes()
        deleteFiles()
        assertTrue(cache.lacks(listOf(image), zoom = 1f, area = view))
        assertNull(cache.read(image, zoom = 1f))
        assertFalse(cache.lacks(listOf(image), zoom = 1f, area = view))
        files.single().writeBytes(content)
        assertNotNull(cache.read(image, zoom = 1f))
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

    @Test(timeout = 30000)
    fun anImageNotReadYet_comesWithAnotherRedraw() = runBlocking {
        SheetPageViews(context).use { views ->
            val pageId = views.seedPage(sheet = null)
            val page = views.open(pageId, width = 400, height = 600)
            val redraw = async(start = CoroutineStart.UNDISPATCHED) { CanvasEventBus.forceUpdate.first() }
            suspend fun drawn() = withContext(Dispatchers.Main) {
                assertTrue(page.redrawIfLoaded())
                page.windowedBitmap[50, 50]
            }
            onMain { page.applyEdit(PageEdit(added = PageContent(images = listOf(image(pageId = pageId))))) }
            assertEquals("a draw doesn't read it", Color.WHITE, drawn())
            redraw.await()
            assertEquals(Color.RED, drawn())
        }
    }
}
