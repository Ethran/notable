package com.ethran.notable.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode
import coil.compose.rememberAsyncImagePainter
import com.ethran.notable.io.ThumbnailGeneratorEntryPoint
import dagger.hilt.EntryPoints
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The thumbnail of [pageId]. Shown, it asks for the page's thumbnail to be checked, and it shows
 * the newest one written, the old one until a new one is ready. A file that can't be decoded is
 * deleted and rendered again, once while the card is shown.
 */
@Composable
fun PagePreview(modifier: Modifier = Modifier, pageId: String) {
    if (LocalInspectionMode.current) {
        Box(modifier = modifier.background(Color.LightGray))
        return
    }
    val context = LocalContext.current
    val entryPoint = remember(context) {
        EntryPoints.get(context.applicationContext, ThumbnailGeneratorEntryPoint::class.java)
    }
    val generator = remember(entryPoint) { entryPoint.thumbnailGenerator() }
    val queue = remember(entryPoint) { entryPoint.thumbnailQueue() }

    var file by remember(pageId) { mutableStateOf<File?>(null) }
    var repaired by remember(pageId) { mutableStateOf(false) }

    LaunchedEffect(pageId) {
        // Subscribed before the check is asked for, so no write it causes is missed. Asked for
        // once: an update only shows the new file, it doesn't ask again.
        generator.thumbnailUpdated
            .onSubscription {
                queue.request(pageId)
                emit(pageId)
            }
            .filter { it == pageId }
            .collect { file = withContext(Dispatchers.IO) { generator.latest(pageId) } }
    }

    // A file is never written over: each revision has its own name, so the path is the cache key.
    val painter = rememberAsyncImagePainter(
        model = file,
        onError = {
            val broken = file
            if (broken != null && !repaired) {
                repaired = true
                generator.discard(pageId, broken)
                queue.request(pageId)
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
