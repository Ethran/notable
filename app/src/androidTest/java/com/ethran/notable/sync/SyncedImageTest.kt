package com.ethran.notable.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.Notebook
import com.ethran.notable.data.ensureImagesFolder
import com.ethran.notable.editor.drawing.ImageCache
import com.ethran.notable.editor.drawing.drawImage
import com.ethran.notable.io.sanitizeFileName
import com.ethran.notable.testing.NeedsAndroid
import com.ethran.notable.testing.TestDatabaseFactory
import com.ethran.notable.testing.createAppRepositoryForTest
import com.ethran.notable.utils.AppResult
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.text.Normalizer
import java.util.UUID

/** An image that was added on one device shows on another one. */
@NeedsAndroid("the network's security")
@RunWith(AndroidJUnit4::class)
class SyncedImageTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val id = UUID.randomUUID().toString()

    @Test(timeout = 30_000)
    fun aSyncedImage_showsOnAnotherDevice() = assertShowsAfterSync("photo")

    /** A row spells this name percent-encoded. The upload also deletes images it finds no use of. */
    @Test(timeout = 30_000)
    fun aSyncedImageWithSpecialCharactersInItsName_showsOnAnotherDevice() = assertShowsAfterSync("사진 100%")

    /** Up to version 0.2.9 a download left a path in the row, with the name still percent-encoded. */
    @Test(timeout = 30_000)
    fun anImageWithARowOfAnOlderVersion_showsOnAnotherDevice() =
        assertShowsAfterSync("사진 100%", uri = { "${it.parent}/${Uri.encode(it.name)}" })

    /** The device that added an image finds its own file when the page comes back from the server. */
    @Test(timeout = 30_000)
    fun anImageLostOnTheServer_showsWhereItsFileIs() =
        assertShowsAfterSync("사진 100%", between = { _, server -> server.deleteImages() })

    /**
     * Uploads a page with an image, whose row has [uri], and draws the image after a download into
     * another database. In [between] the image's file is deleted, as another device doesn't have it.
     */
    private fun assertShowsAfterSync(
        name: String,
        uri: (File) -> String = { Uri.fromFile(it).toString() },
        between: (File, MemoryWebDavServer) -> Unit = { file, _ -> file.delete() },
    ) = runBlocking {
        val file = File(ensureImagesFolder(), sanitizeFileName("$name-$id.png"))
        val databases = List(2) { TestDatabaseFactory.createInMemory(context) }
        try {
            val [repository, otherRepository] = databases.map { createAppRepositoryForTest(context, it) }
            val picture = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            file.outputStream().use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val notebook = Notebook()
            val pageId = repository.bookRepository.create(notebook)
            repository.imageRepository.create(Image(width = 4, height = 4, uri = uri(file), pageId = pageId))

            val server = MemoryWebDavServer()
            val client = WebDAVClient(
                "https://server.test", "user", "password",
                OkHttpClient.Builder().addInterceptor(server).build(),
            )
            // With the manifest's ETag, as in every sync after the first: only then it cleans up.
            val upload = sync(repository)
                .uploadNotebook(repository.bookRepository.getById(notebook.id)!!, client, ETag.parse("\"1\""))
            assertTrue("$upload", upload is AppResult.Success)
            between(file, server)
            val download = sync(otherRepository).downloadNotebook(notebook.id, client)
            assertTrue("$download", download is AppResult.Success)

            val image = databases[1].pageDao().getPageWithDataById(pageId)!!.images.single()
            val page = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
            val cache = ImageCache(context)
            cache.decodeAhead(listOf(image), zoom = 1f)
            assertNull(drawImage(Canvas(page), image, cache.bitmapOf(image), Offset.Zero))
            assertEquals(Color.RED, page.getPixel(1, 1))
        } finally {
            databases.forEach { it.close() }
            ensureImagesFolder().listFiles { it.name.contains(id) }?.forEach { it.delete() }
        }
    }

    private fun sync(repository: AppRepository) =
        NotebookSyncService(repository, mockk(relaxed = true), mockk(relaxed = true), context)
}

/** Keeps files in memory, by their decoded path. Preconditions always hold. Composes names, as Nextcloud does. */
private class MemoryWebDavServer : Interceptor {
    private val files = sortedMapOf<String, ByteArray>()

    fun deleteImages() {
        files.keys.removeAll { "/images/" in it }
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val path = path(request.url)
        fun answer(code: Int, body: ByteArray = ByteArray(0)) = Response.Builder()
            .request(request).protocol(Protocol.HTTP_1_1).code(code).message("$code")
            .header("ETag", etag(body)).body(body.toResponseBody()).build()
        return when (request.method) {
            "HEAD" -> answer(if (files.keys.any { it == path || it.startsWith("$path/") }) 200 else 404)
            "GET" -> files[path]?.let { answer(200, it) } ?: answer(404)
            "PUT" -> answer(201).also { files[path] = Buffer().apply { request.body!!.writeTo(this) }.readByteArray() }
            "DELETE" -> answer(if (files.remove(path) != null) 204 else 404)
            "MOVE" -> {
                files[path(request.header("Destination")!!.toHttpUrl())] = files.remove(path)!!
                answer(201)
            }
            "PROPFIND" -> {
                val children = files.filterKeys { it == path || it.substringBeforeLast('/') == path }
                answer(207, children.entries.joinToString("", "<multistatus>", "</multistatus>") { [child, content] ->
                    "<response><href>/${Uri.encode(child, "/")}</href><getetag>${etag(content)}</getetag></response>"
                }.toByteArray())
            }
            else -> answer(201) // MKCOL: the folders come with their files.
        }
    }

    private fun path(url: HttpUrl) =
        Normalizer.normalize(url.pathSegments.filter { it.isNotEmpty() }.joinToString("/"), Normalizer.Form.NFC)

    private fun etag(content: ByteArray) = "\"${content.contentHashCode()}\""
}
