package com.ethran.notable.data

import android.graphics.Bitmap
import androidx.annotation.VisibleForTesting
import com.ethran.notable.io.isPdfFile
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

    val bitmap: Bitmap? = if (path.isEmpty()) null else read(path, pageNumber, renderWidth)

    var lastAccessSeq: Long = 0

    fun bitmapBytes(): Long = bitmap?.allocationByteCount?.toLong() ?: 0L

    /** Whether it will do for a page [width] wide. An image always does: only a PDF has more to show than [bitmap]. */
    internal fun isWideEnough(width: Int): Boolean =
        bitmap != null && (renderWidth >= width || !isPdfFile(mimeType = null, path))

    /** Sampled before decoding. Call on a worker for failed renders or external file changes. */
    internal fun fileChanged(): Boolean = fileStamp != fileStamp(path)

    companion object {
        val NONE = CachedBackground("", 0, 0)

        /** Reads or renders every background. A test can put its own here. */
        @VisibleForTesting
        @Volatile
        internal var read: (path: String, pageNumber: Int, renderWidth: Int) -> Bitmap? = ::loadBackgroundBitmap

        private fun fileStamp(path: String): Pair<Long, Long> =
            File(path).let { it.lastModified() to it.length() }
    }
}
