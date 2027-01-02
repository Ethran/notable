package com.ethran.notable.io

import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.net.Uri
import android.util.Xml
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.graphics.toColorInt
import com.ethran.notable.BuildConfig
import com.ethran.notable.data.datastore.A4_WIDTH
import com.ethran.notable.data.db.BookRepository
import com.ethran.notable.data.db.Image
import com.ethran.notable.data.db.MAX_PRESSURE_NORMALIZED
import com.ethran.notable.data.db.Page
import com.ethran.notable.data.db.PageRepository
import com.ethran.notable.data.db.Stroke
import com.ethran.notable.data.db.StrokePoint
import com.ethran.notable.data.db.imageAddress
import com.ethran.notable.data.db.toStrokePoints
import com.ethran.notable.data.ensureImagesFolder
import com.ethran.notable.data.events.AppEvent
import com.ethran.notable.data.events.AppEventBus
import com.ethran.notable.editor.utils.Pen
import com.ethran.notable.screenShortSide
import com.ethran.notable.utils.AppResult
import com.ethran.notable.utils.DomainError
import com.ethran.notable.utils.ensureNotMainThread
import dagger.hilt.android.qualifiers.ApplicationContext
import io.shipbook.shipbooksdk.Log
import io.shipbook.shipbooksdk.ShipBook
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.Base64
import java.util.UUID
import javax.inject.Inject

private const val PRESSURE_FACTOR = 0.5f

/**
 * How many strokes are handed off to [XoppFile.importBook]'s onStrokeBatch callback before the next
 * batch starts. Keeping this bounded means peak memory during import is proportional to one
 * batch, not one full page.
 */
private const val STROKE_SAVE_BATCH_SIZE = 500

// -----------------------------------------------------------------------------------------
// Float parsing — zero per-stroke allocation after warm-up
//
// Outside XoppFile because they run for every number in a file: a test that mocks XoppFile
// makes MockK intercept every call to its methods, which would slow later imports ten-fold.
// -----------------------------------------------------------------------------------------

/**
 * Parses whitespace-separated floats from [input] into [buf], growing [buf] only when
 * the current capacity is exhausted. Returns the (possibly grown) buffer and the count
 * of values written.
 *
 * Single-pass, no preliminary space-count scan, no intermediate String or List
 * allocation. The caller keeps the returned buffer reference across calls so it survives
 * as a long-lived object and is never re-allocated once it has grown to the maximum
 * stroke size encountered.
 */
private fun extractFloatsInto(input: String, buf: FloatArray): Pair<FloatArray, Int> {
    var result = buf
    var resultIdx = 0
    val len = input.length
    var start = 0

    // XML whitespace (space, tab, CR, LF) is all at or below ' ', and this test is much cheaper
    // than Char.isWhitespace.
    while (start < len) {
        while (start < len && input[start] <= ' ') start++
        if (start >= len) break

        var end = start
        while (end < len && input[end] > ' ') end++

        try {
            val value = parseCoordinateFast(input, start, end)
            if (resultIdx == result.size) {
                result = result.copyOf(result.size * 2)
            }
            result[resultIdx++] = value
        } catch (_: Exception) {
            // Ignore malformed tokens
        }
        start = end
    }
    return result to resultIdx
}

/**
 * Parses a standard decimal float directly from a [String] slice [[start], [end])
 * without allocating an intermediate String. Falls back to [String.toFloat] only for
 * rare scientific-notation values (e.g. "1.5e-3").
 */
private fun parseCoordinateFast(input: String, start: Int, end: Int): Float {
    var isNegative = false
    var i = start
    if (i < end && input[i] == '-') {
        isNegative = true
        i++
    } else if (i < end && input[i] == '+') {
        i++
    }

    var intPart = 0.0
    var fraction = 0.0
    var divisor = 1.0
    var isFraction = false

    while (i < end) {
        when (val c = input[i]) {
            '.' -> isFraction = true
            in '0'..'9' -> {
                val digit = c - '0'
                if (isFraction) {
                    divisor *= 10.0
                    fraction += digit / divisor
                } else {
                    intPart = intPart * 10.0 + digit
                }
            }
            // Anything else, such as scientific notation, is rare; only then pay the allocation cost
            else -> return input.substring(start, end).toFloat()
        }
        i++
    }

    val finalValue = (intPart + fraction).toFloat()
    return if (isNegative) -finalValue else finalValue
}

class XoppFile @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pageRepo: PageRepository,
    private val bookRepo: BookRepository,
    private val appEventBus: AppEventBus,
) {
    private val log = ShipBook.getLogger("XoppFile")

    /**
     * The state of one import: its scale, and mutable buffers that are allocated once per import
     * operation and reused across every stroke on every page. This eliminates the per-stroke heap
     * churn that would otherwise cause repeated GC cycles when importing notebooks with many strokes.
     *
     * Kept local to importBook (not a class field) so concurrent imports each get their own
     * independent state with no risk of data races.
     */
    private class ParseState {
        /**
         * Points per page pixel: A4's width spans the screen's short side, as on a blank infinite
         * page's export. Pages come back infinite, rescaled to this screen.
         */
        val scale = A4_WIDTH.toFloat() / screenShortSide

        /**
         * Reusable float storage for stroke point coordinates.
         * Grows to fit the largest stroke seen so far, then stays at that size.
         */
        var coordsBuffer = FloatArray(128)

        /**
         * Reusable float storage for the width attribute (strokeWidth + per-point pressures).
         * Grows to fit the largest pressure array seen, then stays at that size.
         */
        var widthsBuffer = FloatArray(16)
    }

    // -----------------------------------------------------------------------------------------
    // Export
    // -----------------------------------------------------------------------------------------

    suspend fun writeToXoppStream(target: ExportTarget, output: OutputStream): Unit =
        withContext(Dispatchers.IO) {
            val pageIds = when (target) {
                is ExportTarget.Book -> {
                    val book = bookRepo.getById(target.bookId)
                        ?: throw IOException("Book not found: ${target.bookId}")
                    selectPages(book.pageIds, target.pageIds).map { it.second }
                }

                is ExportTarget.Page -> listOf(target.pageId)
            }
            if (pageIds.isEmpty()) throw IOException("No pages to export")
            writePagesToXoppStream(pageIds, output)
        }

    internal suspend fun writePagesToXoppStream(pageIds: List<String>, output: OutputStream): Unit =
        withContext(Dispatchers.IO) {
            if (pageIds.isEmpty()) throw IOException("No pages to export")
            val tmp = File.createTempFile("notable_xopp_", ".xml", context.cacheDir)

            try {
                BufferedWriter(
                    OutputStreamWriter(
                        FileOutputStream(tmp),
                        Charsets.UTF_8
                    )
                ).use { writer ->
                    writer.write("""<?xml version="1.0" encoding="UTF-8"?>""" + "\n")
                    writer.write("""<xournal creator="Notable ${BuildConfig.VERSION_NAME}" version="0.4">""" + "\n")
                    pageIds.forEach { pageId ->
                        writePage(pageId, writer)
                    }
                    writer.write("</xournal>\n")
                }

                GzipCompressorOutputStream(BufferedOutputStream(output)).use { gz ->
                    tmp.inputStream().use { it.copyTo(gz) }
                }
            } finally {
                if (tmp.exists() && !tmp.delete()) {
                    log.w("Failed to delete temporary export file: ${tmp.absolutePath}")
                }
            }
        }

    private suspend fun writePage(pageId: String, writer: BufferedWriter) =
        withContext(Dispatchers.IO) {
            val pageWithData = pageRepo.getWithDataById(pageId) ?: return@withContext
            // The page is the export's page ([exportSize]). Unlike a PDF, a .xopp keeps everything:
            // its strokes stay editable, so ink beside a sheet stays too, off the page. A linked
            // notebook's .xopp is written this way on every close.
            val strokes = pageWithData.strokes
            val images = pageWithData.images
            val (widthPx, heightPx) = exportSize(pageWithData)
            val scale = exportScale(widthPx)
            val heightPt = heightPx * scale

            writer.write("<page width=\"")
            writer.write(A4_WIDTH.toString())
            writer.write("\" height=\"")
            writer.write(heightPt.toString())
            writer.write("\">\n")
            writer.write("""<background type="solid" color="#ffffffff" style="plain"/>""" + "\n")
            writer.write("<layer>\n")

            for (stroke in strokes) {
                // A line needs two points; a single-point dot is not written.
                if (stroke.points.size < 2) continue

                writer.write("<stroke tool=\"")
                writer.write(escapeXml(stroke.pen.toString()))
                writer.write("\" color=\"")
                writer.write(escapeXml(getColorName(Color(stroke.color))))
                writer.write("\" width=\"")
                writer.write((stroke.size * scale).toString())

                if ((stroke.pen == Pen.FOUNTAIN) || (stroke.pen == Pen.BRUSH) || (stroke.pen == Pen.PENCIL) ||
                    (stroke.pen == Pen.CHARCOAL) || (stroke.pen == Pen.CALLIGRAPHY)
                ) {
                    stroke.points.forEach { point ->
                        writer.write(" ")
                        writer.write(
                            (point.pressure?.div(stroke.maxPressure * PRESSURE_FACTOR)
                                ?: 1f).toString()
                        )
                    }
                }

                writer.write("\">")
                var firstPoint = true
                stroke.points.forEach { point ->
                    if (!firstPoint) writer.write(" ")
                    writer.write((point.x * scale).toString())
                    writer.write(" ")
                    writer.write((point.y * scale).toString())
                    firstPoint = false
                }
                writer.write("</stroke>\n")
            }

            for (image in images) {
                val left = image.x * scale
                val top = image.y * scale
                val right = (image.x + image.width) * scale
                val bottom = (image.y + image.height) * scale

                val uri = image.uri
                if (uri.isNullOrBlank()) {
                    appEventBus.tryEmit(AppEvent.ActionHint("Image cannot be loaded."))
                    continue
                }

                writer.write("<image left=\"")
                writer.write(left.toString())
                writer.write("\" top=\"")
                writer.write(top.toString())
                writer.write("\" right=\"")
                writer.write(right.toString())
                writer.write("\" bottom=\"")
                writer.write(bottom.toString())
                writer.write("\" filename=\"")
                writer.write(escapeXml(uri))
                writer.write("\">")

                val imageWasWritten = writeImageBase64ToWriter(uri, writer)
                writer.write("</image>\n")

                if (!imageWasWritten) {
                    appEventBus.tryEmit(AppEvent.ActionHint("Image cannot be loaded."))
                }
            }

            writer.write("</layer>\n")
            writer.write("</page>\n")
        }

    private fun writeImageBase64ToWriter(uri: String, writer: BufferedWriter): Boolean {
        return try {
            context.contentResolver.openInputStream(imageAddress(uri))?.use { inputStream ->
                val buffer = ByteArray(DEFAULT_IMAGE_CHUNK_SIZE)
                val tail = ByteArray(3)
                var tailSize = 0
                var hasData = false

                while (true) {
                    val bytesRead = inputStream.read(buffer)
                    if (bytesRead <= 0) break

                    var offset = 0
                    if (tailSize > 0) {
                        val needed = 3 - tailSize
                        if (bytesRead >= needed) {
                            System.arraycopy(buffer, 0, tail, tailSize, needed)
                            writer.write(Base64.getEncoder().encodeToString(tail))
                            hasData = true
                            tailSize = 0
                            offset = needed
                        } else {
                            System.arraycopy(buffer, 0, tail, tailSize, bytesRead)
                            tailSize += bytesRead
                            continue
                        }
                    }

                    val encodableBytes = ((bytesRead - offset) / 3) * 3
                    if (encodableBytes > 0) {
                        writer.write(
                            Base64.getEncoder().encodeToString(
                                buffer.copyOfRange(offset, offset + encodableBytes)
                            )
                        )
                        hasData = true
                        offset += encodableBytes
                    }

                    val remainder = bytesRead - offset
                    if (remainder > 0) {
                        System.arraycopy(buffer, offset, tail, 0, remainder)
                        tailSize = remainder
                    }
                }

                if (tailSize > 0) {
                    writer.write(
                        Base64.getEncoder().encodeToString(tail.copyOfRange(0, tailSize))
                    )
                    hasData = true
                }
                hasData
            } ?: false
        } catch (e: Exception) {
            log.e("convertImageToBase64: ${e.message}")
            false
        }
    }

    private fun escapeXml(value: String): String = buildString(value.length) {
        value.forEach { ch ->
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Import
    // -----------------------------------------------------------------------------------------

    /**
     * Imports a .xopp file as a book, streaming strokes to the caller in bounded batches so
     * that peak memory is proportional to [STROKE_SAVE_BATCH_SIZE], not to an entire page.
     *
     * **Caller contract** (replacing the old single `savePageToDatabase` lambda):
     *
     * 1. [onPageCreated]  — called once when a `<page>` element opens. Insert the [Page]
     *    record into the database here so strokes (which reference `page.id`) can follow.
     *
     * 2. [onStrokeBatch]  — called one or more times per page with up to
     *    [STROKE_SAVE_BATCH_SIZE] strokes. Use a bulk/batch Room insert here. Each call hands
     *    off ownership of the list; the caller must not hold a reference after returning.
     *
     * 3. [onPageFinalized] — called once when all strokes and images for the page have been
     *    delivered. The [images] list is complete at this point. A page the file breaks off in is
     *    finalized too, with what was read of it.
     *
     * Returns the error that stopped the import, if any: a file that can't be opened or read to
     * its end, or that has no pages. The last page created may then be incomplete.
     */
    suspend fun importBook(
        uri: Uri,
        onPageCreated: suspend (Page) -> Unit,
        onStrokeBatch: suspend (List<Stroke>) -> Unit,
        onPageFinalized: suspend (pageId: String, images: List<Image>) -> Unit,
    ): AppResult<Unit, DomainError> = withContext(Dispatchers.IO) {
        log.v("Importing book from $uri")
        ensureNotMainThread("xoppImportBook")

        val parseState = ParseState()
        var pageCount = 0

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext AppResult.Error(DomainError.FileError("Could not open $uri"))
            input.use { inputStream ->
                GzipCompressorInputStream(BufferedInputStream(inputStream)).use { gzipIn ->
                    val parser = Xml.newPullParser()
                    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                    parser.setInput(gzipIn, null)

                    var eventType = parser.eventType
                    while (eventType != XmlPullParser.END_DOCUMENT) {
                        if (eventType == XmlPullParser.START_TAG && parser.name == "page") {
                            val page = Page()
                            pageCount++
                            onPageCreated(page)
                            parsePageContentStreaming(
                                parser, page, parseState, onStrokeBatch, onPageFinalized
                            )
                        }
                        eventType = parser.next()
                    }
                    // The parser takes an end inside an open element for a normal one.
                    if (parser.depth > 0) throw IOException("The file ends inside an element")
                    log.i("Read $pageCount pages.")
                }
            }
            if (pageCount > 0) AppResult.Success(Unit)
            else AppResult.Error(DomainError.FileError("The Xournal++ file has no pages"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.e("Error importing book from $uri: ${e.message}")
            val reached = if (pageCount > 0) " past page $pageCount, which may be incomplete" else ""
            AppResult.Error(DomainError.FileError("Could not read the Xournal++ file$reached"))
        }
    }

    /**
     * Parses the content of one `<page>` element, flushing strokes to [onStrokeBatch] in
     * batches of [STROKE_SAVE_BATCH_SIZE]. Hands all images to [onPageFinalized] at the end
     * (images are few so collecting them is fine).
     *
     * Ownership of each batch ArrayList is transferred to the caller on each [onStrokeBatch]
     * invocation; a fresh list is started right before, so old stroke objects become
     * unreachable as soon as the caller's suspend function returns.
     */
    private suspend fun parsePageContentStreaming(
        parser: XmlPullParser,
        page: Page,
        state: ParseState,
        onStrokeBatch: suspend (List<Stroke>) -> Unit,
        onPageFinalized: suspend (pageId: String, images: List<Image>) -> Unit,
    ) {
        val images = mutableListOf<Image>()
        // Pre-sized to the batch limit so the backing array is never re-allocated mid-batch.
        var strokeBatch = ArrayList<Stroke>(STROKE_SAVE_BATCH_SIZE)

        try {
            while (parser.next() != XmlPullParser.END_DOCUMENT &&
                !(parser.eventType == XmlPullParser.END_TAG && parser.name == "page")
            ) {
                if (parser.eventType != XmlPullParser.START_TAG) continue
                when (parser.name) {
                    "stroke" -> {
                        strokeBatch.add(parseStrokeStreaming(parser, page, state) ?: continue)
                        if (strokeBatch.size >= STROKE_SAVE_BATCH_SIZE) {
                            // Start a fresh list, then hand off ownership of this batch to
                            // the caller. Old Stroke/StrokePoint objects become unreachable
                            // as soon as onStrokeBatch returns.
                            val fullBatch = strokeBatch
                            strokeBatch = ArrayList(STROKE_SAVE_BATCH_SIZE)
                            onStrokeBatch(fullBatch)
                        }
                    }

                    "image" -> parseImageStreaming(parser, page, state)?.let { images.add(it) }
                }
            }
        } finally {
            // Also when the file breaks off here: what was read of the page stays.
            if (strokeBatch.isNotEmpty()) onStrokeBatch(strokeBatch)
            onPageFinalized(page.id, images)
        }
    }

    // -----------------------------------------------------------------------------------------
    // Stroke parsing
    // -----------------------------------------------------------------------------------------

    private fun parseStrokeStreaming(
        parser: XmlPullParser,
        page: Page,
        state: ParseState
    ): Stroke? {
        val toolName = parser.getAttributeValue(null, "tool") ?: ""
        val colorString = parser.getAttributeValue(null, "color") ?: "black"
        val widthString = parser.getAttributeValue(null, "width") ?: "1"

        val color = parseColor(colorString)

        // Parse width attribute (strokeWidth [pressure0 pressure1 …]) into reusable buffer.
        val (newWidthsBuf, widthCount) = extractFloatsInto(widthString, state.widthsBuffer)
        state.widthsBuffer = newWidthsBuf
        val strokeSize = if (widthCount > 0) state.widthsBuffer[0] / state.scale else 1.0f

        // The text of <stroke>: almost always one TEXT event, which the parser already made a String.
        var text = ""
        var eventType = parser.next()
        while (eventType != XmlPullParser.END_DOCUMENT &&
            !(eventType == XmlPullParser.END_TAG && parser.name == "stroke")
        ) {
            if (eventType == XmlPullParser.TEXT) {
                text = if (text.isEmpty()) parser.text else text + parser.text
            }
            eventType = parser.next()
        }

        // Parse coordinate pairs into reusable buffer. copyOf only occurs when this stroke
        // is larger than any previously seen — after warm-up, no allocation at all.
        val (newCoordsBuf, coordCount) = extractFloatsInto(text, state.coordsBuffer)
        state.coordsBuffer = newCoordsBuf
        val pointsCount = coordCount / 2

        if (pointsCount == 0) return null

        val points = ArrayList<StrokePoint>(pointsCount)
        val boundingBox = RectF()

        for (i in 0 until pointsCount) {
            val x = state.coordsBuffer[i * 2] / state.scale
            val y = state.coordsBuffer[i * 2 + 1] / state.scale

            // Width attribute layout: index 0 = stroke width, indices 1..N = per-point pressure.
            // Stored normalized to [0, 1] (the stroke is created with MAX_PRESSURE_NORMALIZED).
            val pressureIdx = i + 1
            val pressure = if (pressureIdx < widthCount) {
                (state.widthsBuffer[pressureIdx] * PRESSURE_FACTOR).coerceIn(0f, 1f)
            } else {
                0f
            }

            points.add(StrokePoint(x, y, pressure, 0, 0))
            if (i == 0) {
                boundingBox.left = x
                boundingBox.top = y
                boundingBox.right = x
                boundingBox.bottom = y
            } else {
                boundingBox.union(x, y)
            }
        }

        boundingBox.inset(-strokeSize, -strokeSize)

        return Stroke(
            size = strokeSize,
            pen = Pen.fromString(toolName),
            pageId = page.id,
            top = boundingBox.top,
            bottom = boundingBox.bottom,
            left = boundingBox.left,
            right = boundingBox.right,
            points = points.toStrokePoints(),
            color = android.graphics.Color.argb(
                (color.alpha * 255).toInt(),
                (color.red * 255).toInt(),
                (color.green * 255).toInt(),
                (color.blue * 255).toInt()
            ),
            maxPressure = MAX_PRESSURE_NORMALIZED
        )
    }

    // -----------------------------------------------------------------------------------------
    // Image parsing
    // -----------------------------------------------------------------------------------------

    private fun parseImageStreaming(parser: XmlPullParser, page: Page, state: ParseState): Image? {
        val left =
            parser.getAttributeValue(null, "left")?.toFloatOrNull()?.div(state.scale) ?: return null
        val top =
            parser.getAttributeValue(null, "top")?.toFloatOrNull()?.div(state.scale) ?: return null
        val right =
            parser.getAttributeValue(null, "right")?.toFloatOrNull()?.div(state.scale)
                ?: return null
        val bottom =
            parser.getAttributeValue(null, "bottom")?.toFloatOrNull()?.div(state.scale)
                ?: return null

        val outputDir = ensureImagesFolder()
        val fileName = "image_${UUID.randomUUID()}.png"
        val outputFile = File(outputDir, fileName)

        try {
            FileOutputStream(outputFile).use { fos ->
                val base64In = Base64.getMimeDecoder().wrap(XmlTextInputStream(parser, "image"))
                base64In.use { it.copyTo(fos) }
            }

            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(outputFile.absolutePath, options)
            if (options.outWidth <= 0 || options.outHeight <= 0) {
                log.e("ImageProcessing: Invalid image data received.")
                outputFile.delete()
                return null
            }
        } catch (e: Exception) {
            log.e("ImageProcessing: Error decoding and saving image: ${e.message}")
            if (outputFile.exists()) outputFile.delete()
            return null
        }

        return Image(
            x = left.toInt(),
            y = top.toInt(),
            width = (right - left).toInt(),
            height = (bottom - top).toInt(),
            uri = Uri.fromFile(outputFile).toString(),
            pageId = page.id
        )
    }

    private class XmlTextInputStream(
        private val parser: XmlPullParser,
        private val tagName: String
    ) : InputStream() {
        private var currentText: String? = null
        private var offset = 0
        private var eof = false

        override fun read(): Int {
            if (eof) return -1
            if (currentText == null || offset >= currentText!!.length) {
                if (!fetchNextChunk()) return -1
            }
            return currentText!![offset++].code and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (eof) return -1
            if (currentText == null || offset >= currentText!!.length) {
                if (!fetchNextChunk()) return -1
            }

            val available = currentText!!.length - offset
            val toRead = minOf(len, available)
            for (i in 0 until toRead) {
                b[off + i] = currentText!![offset + i].code.toByte()
            }
            offset += toRead
            return toRead
        }

        private fun fetchNextChunk(): Boolean {
            while (true) {
                val eventType = parser.next()
                if (eventType == XmlPullParser.TEXT || eventType == XmlPullParser.CDSECT) {
                    currentText = parser.text
                    offset = 0
                    if (currentText!!.isNotEmpty()) return true
                } else if (eventType == XmlPullParser.END_TAG && parser.name == tagName) {
                    eof = true
                    return false
                } else if (eventType == XmlPullParser.END_DOCUMENT) {
                    eof = true
                    return false
                }
            }
        }
    }

    // -----------------------------------------------------------------------------------------
    // Color helpers
    // -----------------------------------------------------------------------------------------

    private fun parseColor(colorString: String): Color {
        return when (colorString.lowercase()) {
            "black" -> Color.Black
            "blue" -> Color.Blue
            "red" -> Color.Red
            "green" -> Color.Green
            "magenta" -> Color.Magenta
            "yellow" -> Color.Yellow
            "gray" -> Color.Gray
            else -> {
                if (colorString.startsWith("#") && colorString.length == 9) {
                    Color(
                        ("#" + colorString.substring(7, 9) + colorString.substring(
                            1,
                            7
                        )).toColorInt()
                    )
                } else {
                    log.e("Unknown color: $colorString")
                    Color.Black
                }
            }
        }
    }

    private fun getColorName(color: Color): String {
        return when (color) {
            Color.Black -> "black"
            Color.Blue -> "blue"
            Color.Red -> "red"
            Color.Green -> "green"
            Color.Magenta -> "magenta"
            Color.Yellow -> "yellow"
            Color.DarkGray, Color.Gray -> "gray"
            else -> {
                val argb = color.toArgb()
                String.format(
                    "#%02X%02X%02X%02X",
                    (argb shr 16) and 0xFF,
                    (argb shr 8) and 0xFF,
                    (argb) and 0xFF,
                    (argb shr 24) and 0xFF
                )
            }
        }
    }

    companion object {
        private const val DEFAULT_IMAGE_CHUNK_SIZE = 16 * 1024

        fun isXoppFile(mimeType: String?, fileName: String?): Boolean {
            val isXoppFile = mimeType in listOf(
                "application/x-xopp",
                "application/gzip",
                "application/octet-stream"
            ) || fileName?.endsWith(".xopp", ignoreCase = true) == true
            Log.d("XoppFile", "isXoppFile($isXoppFile): $mimeType, $fileName")
            return isXoppFile
        }
    }
}
