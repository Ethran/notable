package com.ethran.notable.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import coil.compose.rememberAsyncImagePainter
import coil.request.ImageRequest
import com.ethran.notable.io.ThumbnailQueueEntryPoint
import dagger.hilt.EntryPoints

/** Shows the thumbnail of [pageId], and has it rendered if it is missing or out of date. */
@Composable
fun PageThumbnail(modifier: Modifier = Modifier, pageId: String) {
    if (LocalInspectionMode.current) {
        Box(modifier = modifier.background(Color.LightGray))
        return
    }
    // Keyed: a card reused for another page starts without the previous page's thumbnail.
    key(pageId) {
        val context = LocalContext.current
        val queue = remember(context) {
            EntryPoints.get(context.applicationContext, ThumbnailQueueEntryPoint::class.java).thumbnailQueue()
        }
        val thumbnail by remember { queue.thumbnail(pageId) }.collectAsState(null)
        var repaired by remember { mutableStateOf(false) }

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
                // Once per card, so a file that keeps failing is not rendered over and over.
                if (shown != null && !repaired) {
                    repaired = true
                    queue.repair(pageId, shown)
                }
            }
        )

        Image(
            painter = painter,
            contentDescription = "Page thumbnail",
            contentScale = ContentScale.FillWidth,
            modifier = modifier.background(Color.LightGray)
        )
    }
}
