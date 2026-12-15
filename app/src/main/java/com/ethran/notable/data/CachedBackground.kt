package com.ethran.notable.data

import android.graphics.Bitmap
import androidx.annotation.VisibleForTesting
import com.ethran.notable.io.loadBackgroundBitmap
import java.io.File

internal data class BackgroundPage(val path: String, val pageNumber: Int) {
    val debugId: String get() = "${path.hashCode().toUInt().toString(16)}#$pageNumber"
}

internal data class BackgroundFrame(
    val source: BackgroundPage?,
    val revision: Long,
    val renderWidth: Int = 0,
    // The page's background type and name it was drawn with; see OpenPage.backgroundStyle.
    val style: String? = null,
) {
    companion object {
        val NATIVE = BackgroundFrame(null, 0)
    }
}

/** A background bitmap shared by pages that use the same file and PDF page. */
internal class CachedBackground(
    val path: String,
    val pageNumber: Int,
    val renderWidth: Int,
    revision: Long = 0,
) {
    internal val frame = BackgroundFrame(BackgroundPage(path, pageNumber), revision, renderWidth)
    private val fileStamp = if (path.isEmpty()) null else fileStamp(path)

    val bitmap: Bitmap? = run {
        if (path.isNotEmpty()) onRender?.invoke(this)
        loadBackgroundBitmap(path, pageNumber, renderWidth)
    }

    var lastAccessSeq: Long = 0

    fun bitmapBytes(): Long = bitmap?.allocationByteCount?.toLong() ?: 0L

    internal fun isWideEnough(width: Int): Boolean = bitmap != null && renderWidth >= width

    /** Sampled before decoding. Call on a worker for failed renders or external file changes. */
    internal fun fileChanged(): Boolean = fileStamp != fileStamp(path)

    companion object {
        val NONE = CachedBackground("", 0, 0)

        @VisibleForTesting
        @Volatile
        internal var onRender: ((CachedBackground) -> Unit)? = null

        private fun fileStamp(path: String): Pair<Long, Long> =
            File(path).let { it.lastModified() to it.length() }
    }
}
