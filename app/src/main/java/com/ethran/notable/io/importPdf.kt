package com.ethran.notable.io

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.WorkerThread
import com.ethran.notable.SCREEN_HEIGHT
import com.ethran.notable.SCREEN_WIDTH
import com.ethran.notable.data.copyBackgroundToDatabase
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageWithData
import com.ethran.notable.data.model.BackgroundType
import com.ethran.notable.data.model.SheetSize
import com.ethran.notable.utils.ensureNotMainThread
import io.shipbook.shipbooksdk.ShipBook
import java.io.File

private val log = ShipBook.getLogger("importPdf")

fun isPdfFile(mimeType: String?, fileName: String?): Boolean {
    return mimeType == "application/pdf" || fileName?.endsWith(
        ".pdf", ignoreCase = true
    ) == true
}


@WorkerThread
fun handleFileSaving(
    context: Context,
    uri: Uri,
    options: ImportOptions,
): File? {
    ensureNotMainThread("Importing")

    // A plain file has no permission to keep; reading it relies on storage access.
    if (uri.scheme == ContentResolver.SCHEME_CONTENT) {
        context.contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
        )
    }
    val subfolder = BackgroundType.Pdf(0).folderName
    return if (!options.linkToExternalFile) copyBackgroundToDatabase(context, uri, subfolder)
    else {
        val fileName = getFilePathFromUri(context, uri)
        if (fileName == null) {
            log.e("Couldn't determine file path. Missing permission for external storage?")
            return null
        } else File(fileName)
    }
}

/**
 * The sheet of each page of the PDF at [path], with that page's proportions; empty if the file
 * can't be read. A page whose size can't be read gets none, so it is an infinite canvas.
 */
@WorkerThread
fun pdfPageSheets(path: String): List<SheetSize?> {
    ensureNotMainThread("Reading PDF page sizes")
    return getPdfPageSizes(path).map { (width, height) -> pdfPageSheet(width, height) }
}

/** The sheet of a PDF page [width] x [height] points: its proportions, sized to this screen. */
fun pdfPageSheet(width: Int, height: Int): SheetSize? =
    if (width <= 0 || height <= 0) null
    else SheetSize.ofPaper(width.toFloat(), height.toFloat(), SCREEN_WIDTH, SCREEN_HEIGHT)

/** Saves a page for each of [sheets], the sheets of the PDF [fileToSave]'s pages, in order. */
@WorkerThread
suspend fun importPdf(
    fileToSave: File,
    sheets: List<SheetSize?>,
    options: ImportOptions,
    savePageToDatabase: suspend (PageWithData) -> Unit
): String {
    log.v("Importing PDF from")

    sheets.forEachIndexed { i, sheet ->
        val page = Page(
            notebookId = options.saveToBookId,
            background = fileToSave.toString(),
            backgroundType = if (options.linkToExternalFile) BackgroundType.AutoPdf.key
            else BackgroundType.Pdf(i).key,
            sheet = sheet,
        )
        savePageToDatabase(PageWithData(page, emptyList(), emptyList()))
    }
    return "Imported ${fileToSave.name}"
}
