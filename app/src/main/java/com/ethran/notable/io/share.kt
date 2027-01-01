package com.ethran.notable.io

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Build
import androidx.core.app.ShareCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import com.ethran.notable.data.AppRepository
import com.ethran.notable.data.datastore.GlobalAppSettings
import com.ethran.notable.navigation.DeepLink
import com.ethran.notable.navigation.toMarkup
import com.ethran.notable.ui.SnackConf
import io.shipbook.shipbooksdk.ShipBook
import java.io.File
import java.io.IOException

private val log = ShipBook.getLogger("share")

// How many shared and copied pictures to keep: another app can still ask for one long after it was sent.
private const val PICTURES_KEPT = 10

fun shareBitmap(context: Context, bitmap: Bitmap) {
    val uri = savePicture(context, bitmap) ?: return

    // Use ShareCompat for safe sharing
    val shareIntent = ShareCompat.IntentBuilder(context)
        .setStream(uri)
        .setType("image/png")
        .intent
        .apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

    context.startActivity(Intent.createChooser(shareIntent, "Choose an app"))
}


fun copyBitmapToClipboard(context: Context, bitmap: Bitmap) {
    val uri = savePicture(context, bitmap) ?: return

    // Grant temporary permission to read the URI
    context.grantUriPermission(
        context.packageName,
        uri,
        Intent.FLAG_GRANT_READ_URI_PERMISSION
    )

    // Create a ClipData holding the URI
    val clipData = ClipData.newUri(context.contentResolver, "Image", uri)

    // Set the ClipData to the clipboard
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(clipData)
}

/**
 * Saves [bitmap] on a white background and returns its address, or null if that fails. Each picture gets a file of its
 * own, so that it doesn't replace one that another app is still to read.
 */
private fun savePicture(context: Context, bitmap: Bitmap): Uri? {
    val onWhite = createBitmap(bitmap.width, bitmap.height)
    val canvas = Canvas(onWhite)
    canvas.drawColor(Color.WHITE)
    canvas.drawBitmap(bitmap, 0f, 0f, null)

    val folder = File(context.cacheDir, "images")
    return try {
        folder.mkdirs()
        val file = File.createTempFile("share", ".png", folder)
        file.outputStream().use { onWhite.compress(Bitmap.CompressFormat.PNG, 100, it) }
        folder.listFiles()?.sortedByDescending { it.lastModified() }?.drop(PICTURES_KEPT)?.forEach { it.delete() }
        // The other app shows it under this name.
        FileProvider.getUriForFile(context, "com.ethran.notable.provider", file, "share.png")
    } catch (e: IOException) {
        log.e("Failed to save a picture to share", e)
        null
    }
}

/**
 * Puts [link] on the clipboard as markup in the format chosen in settings, shown as [title]. Below
 * Android 13 it confirms with [showSnack]; from 13 the system confirms a copy itself.
 */
fun copyLink(context: Context, link: DeepLink, title: String, showSnack: (SnackConf) -> Unit) {
    val text = link.toMarkup(title, GlobalAppSettings.current.linkFormat)
    context.getSystemService(ClipboardManager::class.java)
        ?.setPrimaryClip(ClipData.newPlainText("Notable link", text))
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
        showSnack(SnackConf(text = "Link copied", duration = 2000))
}

/** The title of a link to [pageId]: its notebook and page number. */
suspend fun pageLinkTitle(appRepository: AppRepository, pageId: String): String {
    val book = appRepository.pageRepository.getById(pageId)?.notebookId
        ?.let { appRepository.bookRepository.getById(it) }
    val index = book?.pageIds?.indexOf(pageId) ?: -1
    return if (book != null && index >= 0) "${book.title}, p. ${index + 1}" else "Notable page"
}
