package com.ethran.notable.io

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Size
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.utils.Timing
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File


private val log = ShipBook.getLogger("renderFromFile")

/**
 * Converts a URI to a Bitmap using the provided [context] and [uri].
 *
 * @param context The context used to access the content resolver.
 * @param uri The URI of the image to be converted to a Bitmap.
 * @param setUp Changes how it is decoded, knowing the size of the image in its file.
 * @return The Bitmap representation of the image, or null if conversion fails.
 * https://medium.com/@munbonecci/how-to-display-an-image-loaded-from-the-gallery-using-pick-visual-media-in-jetpack-compose-df83c78a66bf
 */
fun uriToBitmap(context: Context, uri: Uri, setUp: ImageDecoder.(Size) -> Unit = {}): Bitmap? {
    return try {
        // Obtain the content resolver from the context
        val contentResolver: ContentResolver = context.contentResolver

        // Since the minimum SDK is 29, we can directly use ImageDecoder to decode the Bitmap
        val source = ImageDecoder.createSource(contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            // Pages are drawn in software, which can't use a bitmap in graphics memory.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setUp(info.size)
        }
    } catch (e: SecurityException) {
        log.e("SecurityException: ${e.message}", e)
        null
    } catch (e: ImageDecoder.DecodeException) {
        log.e("DecodeException: ${e.message}", e)
        null
    } catch (e: Exception) {
        log.e("Unexpected error: ${e.message}", e)
        null
    }
}

/** How large the image at [uri] is, or null if it can't be read. */
fun imageSize(context: Context, uri: Uri): Size? {
    var size: Size? = null
    // A decoder gives the size only along with the image, so that is read as a single pixel.
    val pixel = uriToBitmap(context, uri) {
        size = it
        setTargetSize(1, 1)
    }
    return if (pixel != null) size else null
}

/**
 * The background at [filePath]: an image as it is, or page [pageNumber] of a PDF rendered
 * [renderWidth] pixels wide (see [com.ethran.notable.editor.drawing.backgroundRenderWidth]), oversampled.
 */
fun loadBackgroundBitmap(filePath: String, pageNumber: Int, renderWidth: Int): Bitmap? {
    // TODO: it's very slow, needs to be changed for better tool
    if (filePath.isEmpty()) return null
    ensureNotMainThread("loadBackgroundBitmap")
    log.v("Reloading background, path: $filePath, width: $renderWidth")
    val file = File(filePath)
    if (!file.exists()) {
        log.v("getOrLoadBackground: File does not exist at path: $filePath")
        return null
    }
    val timer = Timing("loadBackgroundBitmap")
    if (!filePath.endsWith(".pdf", ignoreCase = true)) {
        try {
            timer.step("decode bitmap image")
            val result = BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap()
            if (result == null)
                log.e(
                    "loadBackgroundBitmap: result is null, couldn't decode image, file name ends with ${
                        filePath.takeLast(
                            4
                        )
                    }"
                )
            timer.end("loaded background")
            return result?.asAndroidBitmap()
        } catch (e: Exception) {
            log.e("getOrLoadBackground: Error loading background - ${e.message}", e)
        }
    }
    timer.step("start android Pdf")
    log.d("Rendering using ${if (GlobalAppSettings.current.muPdfRendering) "MuPdf" else "Android Pdf"}")
    val newBitmap: Bitmap? = if (GlobalAppSettings.current.muPdfRendering)
        renderPdfPageMuPdf(filePath, pageNumber, renderWidth, resolutionModifier = 1.5f)
    else
        renderPdfPageAndroid(file, pageNumber, renderWidth, resolutionModifier = 1.2f)
    timer.end("loaded background")
    return newBitmap
}