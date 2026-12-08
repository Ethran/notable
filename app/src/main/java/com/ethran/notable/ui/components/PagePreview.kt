package com.ethran.notable.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.ethran.notable.io.Thumbnail
import com.ethran.notable.io.ThumbnailGeneratorEntryPoint
import dagger.hilt.EntryPoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The thumbnail of [pageId]. Shown, it asks for the page's thumbnail to be checked, and it shows
 * what the generator says to show: a guess from the disk at first, then the checked one. A file
 * that can't be decoded is deleted and rendered again, once while the card is shown.
 */
@Composable
fun PagePreview(modifier: Modifier = Modifier, pageId: String) {
    if (LocalInspectionMode.current) {
        Box(modifier = modifier.background(Color.LightGray))
        return
    }
    // Keyed: a card reused for another page starts without the previous page's thumbnail.
    key(pageId) {
        val context = LocalContext.current
        val entryPoint = remember(context) {
            EntryPoints.get(context.applicationContext, ThumbnailGeneratorEntryPoint::class.java)
        }
        val generator = remember(entryPoint) { entryPoint.thumbnailGenerator() }
        val queue = remember(entryPoint) { entryPoint.thumbnailQueue() }
        val scope = rememberCoroutineScope()

        var repaired by remember { mutableStateOf(false) }
        val thumbnail by produceState<Thumbnail?>(null) {
            val state = withContext(Dispatchers.IO) { generator.thumbnail(pageId) }
            queue.request(pageId)
            state.collect { value = it }
        }

        // The version is in the key: a file rendered again at the same path is loaded again.
        val shown = thumbnail
        val request = remember(shown) {
            shown?.let {
                ImageRequest.Builder(context).data(it.file).memoryCacheKey("${it.file.path}#${it.version}").build()
            }
        }
        val painter = rememberAsyncImagePainter(
            model = request,
            onError = {
                if (shown != null && !repaired) {
                    repaired = true
                    scope.launch(Dispatchers.IO) {
                        generator.discard(pageId, shown)
                        queue.request(pageId)
                    }
                }
            }
        )

        Image(
            painter = painter,
            contentDescription = "Page Preview",
            contentScale = ContentScale.FillWidth,
            modifier = modifier.background(Color.LightGray)
        )
    }
}
