package com.ethran.notable.editor.utils

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.ethran.notable.data.db.Image
import com.ethran.notable.editor.EditorViewModel
import com.ethran.notable.editor.PageView
import com.ethran.notable.editor.state.PlacementMode
import com.ethran.notable.editor.canvas.CanvasEventBus
import com.ethran.notable.editor.drawing.drawImage
import com.ethran.notable.ui.SnackConf
import com.ethran.notable.io.uriToBitmap
import com.ethran.notable.utils.onError

import io.shipbook.shipbooksdk.Log
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class ImageHandler(
    private val context: Context,
    private val page: PageView,
    private val viewModel: EditorViewModel,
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

    private fun handleImage(imageUri: Uri) {
        // Taken here, by the editor only: drawing a page's images (a thumbnail rendered meanwhile)
        // must not take an image the user is adding.
        // Only this one: a URI sent meanwhile stays for the next round.
        CanvasEventBus.addImageByUri.compareAndSet(imageUri, null)
        // Convert the image to a software-backed bitmap
        val imageBitmap = uriToBitmap(context, imageUri)?.asImageBitmap()
        if (imageBitmap == null) {
            viewModel.snackDispatcher.showOrUpdateSnack(
                SnackConf(text = "There was an error during image processing.", duration = 3000)
            )
            return
        }
        val softwareBitmap = imageBitmap.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, true)
        if (softwareBitmap != null) {
            // Get the image dimensions
            val imageWidth = softwareBitmap.width
            val imageHeight = softwareBitmap.height

            // Calculate the center position for the image relative to the page dimensions
            val centerX = (page.viewWidth - imageWidth) / 2 + page.scroll.x.toInt()
            val centerY = (page.viewHeight - imageHeight) / 2 + page.scroll.y.toInt()
            val imageToSave = Image(
                x = centerX,
                y = centerY,
                height = imageHeight,
                width = imageWidth,
                uri = imageUri.toString(),
                pageId = page.currentPageId
            )
            drawImage(
                context, page.windowedCanvas, imageToSave, -page.scroll
            ).onError { logImageHandler.w("Drawing the inserted image failed: ${it.userMessage}") }
            selectImage(coroutineScope, page, viewModel,  imageToSave)
            // image will be added to database when released, the same as with paste element.
            viewModel.selectionState.placementMode = PlacementMode.Paste
            // make sure, that after regaining focus, we wont go back to drawing mode
        } else {
            // Handle cases where the bitmap could not be created
            Log.e("ImageProcessing", "Failed to create software bitmap from URI.")
        }
    }
}