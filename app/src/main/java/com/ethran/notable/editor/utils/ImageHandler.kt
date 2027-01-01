package com.ethran.notable.editor.utils

import android.content.Context
import android.net.Uri
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.SelectionController
import com.ethran.notable.editor.state.PlacementMode
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.io.imageSize

import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ImageHandler(
    private val context: Context,
    private val page: PageView,
    private val viewModel: EditorViewModel,
    private val selection: SelectionController,
    private val coroutineScope: CoroutineScope
) {
    private val logImageHandler = ShipBook.getLogger("ImageHandler")

     fun observeImageUri() {
        coroutineScope.launch {
            CanvasEventBus.addImageByUri.drop(1).collect { imageUri ->
                if (imageUri != null) {
                    logImageHandler.v("Received image: $imageUri")
                    handleImage(imageUri)
                } //else
//                    log.i(  "Image uri is empty")
            }
        }
    }

    private suspend fun handleImage(imageUri: Uri) {
        // Taken here, by the editor only: drawing a page's images (a thumbnail rendered meanwhile)
        // must not take an image the user is adding.
        // Only this one: a URI sent meanwhile stays for the next round.
        CanvasEventBus.addImageByUri.compareAndSet(imageUri, null)
        val image = readImage(imageUri)
        if (image == null) {
            viewModel.snackDispatcher.showOrUpdateSnack(
                SnackConf(text = "There was an error during image processing.", duration = 3000)
            )
            return
        }
        // A page that is being opened takes it: selected before that is shown, it would be lost. The same goes for a page
        // turned to while this waits.
        val _ = page.shownRequests.first { it >= (viewModel.pageRequest.value?.number ?: 0) }
        // The view may have moved meanwhile.
        val placed = image.copy(
            x = (page.viewWidth - image.width) / 2 + page.scroll.x.toInt(),
            y = (page.viewHeight - image.height) / 2 + page.scroll.y.toInt(),
            pageId = page.currentPageId
        )
        // image will be added to database when released, the same as with paste element.
        selection.select(images = listOf(placed), strokes = emptyList(), mode = PlacementMode.Paste)
        // make sure, that after regaining focus, we wont go back to drawing mode
    }

    /** The image at [uri], read already so that it shows as soon as it is selected; null if that fails. */
    private suspend fun readImage(uri: Uri): Image? {
        val size = withContext(Dispatchers.IO) { imageSize(context, uri) } ?: return null
        val image = Image(
            height = size.height, width = size.width, uri = uri.toString(), pageId = page.currentPageId
        )
        page.imageCache.decodeAhead(listOf(image), page.zoom, imageBoundsInt(image))
        return image.takeIf { page.imageCache.bitmapOf(it) != null }
    }
}