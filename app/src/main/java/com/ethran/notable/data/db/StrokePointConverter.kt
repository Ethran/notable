package com.ethran.notable.data.db

import io.shipbook.shipbooksdk.ShipBook
import net.jpountz.lz4.LZ4Factory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/* ------------------ Mask Bits & Helpers ------------------ */

private val log = ShipBook.getLogger("StrokePointConverter")

private const val PRESSURE_BIT = 0
private const val TILT_X_BIT = 1
private const val TILT_Y_BIT = 2
private const val DT_BIT = 3

private const val PRESSURE_MASK = 1 shl PRESSURE_BIT
private const val TILT_X_MASK = 1 shl TILT_X_BIT
private const val TILT_Y_MASK = 1 shl TILT_Y_BIT
private const val DT_MASK = 1 shl DT_BIT

fun Int.hasPressure() = (this and PRESSURE_MASK) != 0
fun Int.hasTiltX() = (this and TILT_X_MASK) != 0
fun Int.hasTiltY() = (this and TILT_Y_MASK) != 0
fun Int.hasDeltaTime() = (this and DT_MASK) != 0

/** The mask of the stored form: which optional fields [points] have. All have the same, so the first tells. */
fun computeStrokeMask(points: StrokePoints): Int {
    val p = points.first()
    var m = 0
    if (p.pressure != null) m = m or PRESSURE_MASK
    if (p.tiltX != null) m = m or TILT_X_MASK
    if (p.tiltY != null) m = m or TILT_Y_MASK
    if (p.dt != null) m = m or DT_MASK
    return m
}

/* ------------------ SB Encoding ------------------ *//*
Header (little-endian):
     MAGIC0 (1 byte) = 'S'
     MAGIC1 (1 byte) = 'B'
     VERSION (1 byte) = 2
     MASK (1 byte)
     COUNT (4 bytes, Int)
     COMPRESSION (1 byte) = 0 (no), 1 (LZ4)
   Body (compressed or uncompressed):
     [if compression] uncompressed size (4 bytes, Int)
     X_SIZE (4 bytes, Int)
     X_DATA [X_SIZE]
     Y_SIZE (4 bytes, Int)
     Y_DATA [Y_SIZE]
     [if mask&PRESSURE] pressure[count] uint16
     [if mask&TILT_X]   tiltX[count] int8
     [if mask&TILT_Y]   tiltY[count] int8
     [if mask&DT]       dt[count] uint16
--------
Notes:
- ENCODE_SIZE is always present for each channel, regardless of encoding.
- COUNT is the logical number of points for the stroke (for metadata or array allocation).
- All arrays must be uniform per stroke (no per-point nulls).
- Pressure channel:
  * v1: raw digitizer values truncated to int16 (typically 1..4096; the stroke row's
    maxPressure column holds the denominator).
  * v2: pressure is normalized to [0, 1] and stored as uint16 fixed-point
    (round(p * 65535)). The encoder requires normalized input; out-of-range values
    are clamped (and indicate a caller that skipped normalization).
*/

private const val MAGIC0: Byte = 'S'.code.toByte()
private const val MAGIC1: Byte = 'B'.code.toByte()
private const val FORMAT_VERSION: Byte = 2

// v2 fixed-point denominator for the normalized [0,1] pressure channel.
private const val PRESSURE_QUANT = 65535f
private const val HEADER_SIZE: Int = 1 + 1 + 1 + 1 + 1 + 4

// Compression flag values
private const val COMPRESSION_NONE: Byte = 0
private const val COMPRESSION_LZ4: Byte = 1

// Reserved for future use, to allow support per-point null dt in a later version.
private const val DT_NULL_SENTINEL_INT = 0xFFFF  // 65535
private const val DT_MAX_VALUE_INT = DT_NULL_SENTINEL_INT - 1  // 65534

// Encoding precision constants
private const val ENCODING_PRECISION_XY = 2
private const val MIN_BYTES_FOR_COMPRESSION: Int = 512
private const val MIN_SAVING_RATIO: Double = 0.75
private const val MAX_PAGE_HEIGHT = 10_000_000f


/* ------------------ LZ4 Helpers ------------------ */

private val lz4Factory = LZ4Factory.fastestInstance()
private val compressor = lz4Factory.highCompressor() // slower, but smaller size

private fun lz4CompressBlock(raw: ByteArray): ByteArray {
    val maxCompressedLength = compressor.maxCompressedLength(raw.size)
    val compressed = ByteArray(maxCompressedLength)
    val compressedSize = compressor.compress(raw, 0, raw.size, compressed, 0, maxCompressedLength)
    return compressed.copyOf(compressedSize) // trim unused tail
}

private val decompressor = lz4Factory.fastDecompressor()

// Thread-local reusable compression buffer to avoid reallocating for each stroke.
private val TL_DECOMP_BUFFER = object : ThreadLocal<ByteArray>() {
    override fun initialValue(): ByteArray = ByteArray(0)
}

private fun lz4DecompressBlock(
    compressed: ByteArray,
    @Suppress("SameParameterValue") offset: Int,
    originalSize: Int
): ByteArray {
    var restored = TL_DECOMP_BUFFER.get()
    if (restored!!.size < originalSize) {
        restored = ByteArray(originalSize)
        TL_DECOMP_BUFFER.set(restored)
    }
    decompressor.decompress(compressed, offset, restored, 0, originalSize)
    return restored
}


private fun compress(rawBody: ByteArray): Pair<Byte, ByteArray> {
    return if (rawBody.size >= MIN_BYTES_FOR_COMPRESSION) {
        val compressed = lz4CompressBlock(rawBody)
        if (compressed.size.toDouble() <= rawBody.size * MIN_SAVING_RATIO) {
            COMPRESSION_LZ4 to compressed
        } else {
            COMPRESSION_NONE to rawBody
        }
    } else {
        COMPRESSION_NONE to rawBody
    }
}


/* ------------------ Encoding ------------------ */

private val TL_ENCODING_BUFFER = object : ThreadLocal<ByteBuffer>() {
    override fun initialValue(): ByteBuffer =
        ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
}

private fun getReusableBuffer(rawBodySize: Int): ByteBuffer {
    var bodyBuffer = TL_ENCODING_BUFFER.get()
    // Resize the buffer if it's smaller than needed
    if (bodyBuffer!!.capacity() < rawBodySize) {
        // Allocate a new buffer and replace the old one in the ThreadLocal
        bodyBuffer = ByteBuffer.allocate(rawBodySize).order(ByteOrder.LITTLE_ENDIAN)
        TL_ENCODING_BUFFER.set(bodyBuffer)
    }
    // Reset the buffer before reuse
    bodyBuffer.clear()
    return bodyBuffer
}


fun encodeStrokePoints(points: StrokePoints): ByteArray {
    require(points.isNotEmpty()) { "Empty point list" }
    val pageHeight = points.y(0)
    if (pageHeight > MAX_PAGE_HEIGHT) {
        log.e("Page is too large: y=$pageHeight, max=$MAX_PAGE_HEIGHT")
        throw IllegalArgumentException("Page is too large: y=$pageHeight")
    }
    val count = points.size
    val mask = computeStrokeMask(points)

    // encode mandatory data, using Polyline
    val encodedX = encode(FloatArray(count, points::x), precision = ENCODING_PRECISION_XY)
    val encodedY = encode(FloatArray(count, points::y), precision = ENCODING_PRECISION_XY)

    // Build raw (uncompressed) body first to optionally compress
    val rawBodySize = 4 + encodedX.size + 4 + encodedY.size +
        (if (mask.hasPressure()) count * 2 else 0) +
        (if (mask.hasTiltX()) count else 0) +
        (if (mask.hasTiltY()) count else 0) +
        (if (mask.hasDeltaTime()) count * 2 else 0)

    val bodyBuffer = getReusableBuffer(rawBodySize)
    // Body layout
    bodyBuffer.putInt(encodedX.size)
    bodyBuffer.put(encodedX)
    bodyBuffer.putInt(encodedY.size)
    bodyBuffer.put(encodedY)

    if (mask.hasPressure()) {
        var highest = 0f
        for (i in points.indices) {
            val pressure = points.pressureOrOne(i)
            highest = maxOf(highest, pressure)
            bodyBuffer.putShort((pressure.coerceIn(0f, 1f) * PRESSURE_QUANT).roundToInt().toShort())
        }
        if (highest > 1f) {
            log.e(
                "Encoded a stroke with un-normalized pressure (>1); values were clamped. " +
                    "Callers must normalize to [0,1] first. points=$count, maxPressure=$highest"
            )
        }
    }
    if (mask.hasTiltX()) repeat(count) { bodyBuffer.put(points.tiltXOrZero(it).toByte()) }
    if (mask.hasTiltY()) repeat(count) { bodyBuffer.put(points.tiltYOrZero(it).toByte()) }
    if (mask.hasDeltaTime()) repeat(count) {
        bodyBuffer.putShort(points.dtOrZero(it).coerceAtMost(DT_MAX_VALUE_INT).toShort())
    }
    bodyBuffer.flip() // Ready for reading
    val rawBody = ByteArray(bodyBuffer.remaining()) // Extract only valid data
    bodyBuffer.get(rawBody) // Copy from position to limit into new array
    require(rawBodySize == rawBody.size) { "Body size mismatch: expected $rawBodySize, got ${rawBody.size}" }

    val (compressionFlag, finalBody) = compress(rawBody)
    // Allocate final buffer: header + body
    val totalSize =
        HEADER_SIZE + finalBody.size + (if (compressionFlag == COMPRESSION_LZ4) 4 else 0)
    val out = ByteBuffer.allocate(totalSize).order(ByteOrder.LITTLE_ENDIAN)
    // Header
    out.put(MAGIC0)
    out.put(MAGIC1)
    out.put(FORMAT_VERSION)
    out.put(mask.toByte())
    out.putInt(count)
    out.put(compressionFlag)

    if (compressionFlag == COMPRESSION_LZ4) out.putInt(rawBodySize) // put raw size for LZ4

    // Body (compressed or raw)
    out.put(finalBody)

    return out.array()
}


/**
 * Returns the mask stored in the binary header without decoding the points.
 * Throws IllegalArgumentException if header is malformed or version unsupported.
 */
fun getStrokeMask(bytes: ByteArray): Int {
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    if (buf.remaining() < HEADER_SIZE) {
        throw IllegalArgumentException("Buffer too small for header (need $HEADER_SIZE bytes)")
    }
    val m0 = buf.get()
    val m1 = buf.get()
    if (m0 != MAGIC0 || m1 != MAGIC1) {
        throw IllegalArgumentException("Bad magic, not a Stroke binary")
    }
    val version = buf.get()
    if (version > FORMAT_VERSION) {
        throw IllegalArgumentException("Unsupported version: $version")
    }
    return buf.get().toInt() and 0xFF
}

/* ------------------ Decoding ------------------ */

/**
 * The mask applies to every point. When the dt channel is present, 0xFFFF decodes
 * as 65535. Only an absent channel yields null.
 */
fun decodeStrokePoints(bytes: ByteArray): StrokePoints {
    if (bytes.size < HEADER_SIZE + 8) {
        throw IllegalArgumentException("Buffer too small for SB header (need $HEADER_SIZE bytes)")
    }
    val header = ByteBuffer.wrap(bytes, 0, HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)


    val m0 = header.get()
    val m1 = header.get()
    if (m0 != MAGIC0 || m1 != MAGIC1) {
        throw IllegalArgumentException("Bad magic, not a Stroke binary")
    }
    val version = header.get()
    if (version > FORMAT_VERSION) {
        throw IllegalArgumentException("Unsupported version: $version")
    }
    val mask = header.get().toInt() and 0xFF
    val count = header.int
    if (count < 0) throw IllegalArgumentException("Negative point count")
    val compressionFlag = header.get()


    val buffer: ByteBuffer = when (compressionFlag) {
        COMPRESSION_NONE -> {
            ByteBuffer.wrap(bytes, HEADER_SIZE, bytes.size - HEADER_SIZE)
                .order(ByteOrder.LITTLE_ENDIAN)
        }

        COMPRESSION_LZ4 -> {
            require(bytes.size > HEADER_SIZE + 4) { "Truncated (missing raw size)" }
            val rawSize = ByteBuffer.wrap(bytes, HEADER_SIZE, 4)
                .order(ByteOrder.LITTLE_ENDIAN).int
            require(rawSize > 0) { "Invalid raw size $rawSize" }
            val compressedDataOffset = HEADER_SIZE + 4
            val compressedLen = bytes.size - compressedDataOffset
            require(compressedLen > 0) { "No compressed data" }
            val decompressed = lz4DecompressBlock(
                compressed = bytes,
                offset = compressedDataOffset,
                originalSize = rawSize
            )
            // The array is reused, so behind this stroke it can still hold data of an earlier one.
            ByteBuffer.wrap(decompressed, 0, rawSize).order(ByteOrder.LITTLE_ENDIAN)
        }

        else -> error("Unknown compression flag $compressionFlag")
    }


    // decode mandatory coordinates
    val xs = readCoordinates(buffer, ENCODING_PRECISION_XY)
    val ys = readCoordinates(buffer, ENCODING_PRECISION_XY)
    require(xs.size == count && ys.size == count) { "Point count mismatch, xs=${xs.size} ys=${ys.size} count=$count, ${ys.contentToString()}" }

    // v1 stored raw digitizer pressure (int16); v2 stores normalized [0,1] as uint16
    // fixed-point. Decode both: v1 values stay raw here and are normalized at load
    // time via the stroke's maxPressure column (see Stroke.withNormalizedPressure).
    val pressures: FloatArray? = if (mask.hasPressure()) {
        if (buffer.remaining() < count * 2) throw IllegalArgumentException("Truncated pressure section")
        if (version >= 2) {
            FloatArray(count) { (buffer.short.toInt() and 0xFFFF).toFloat() / PRESSURE_QUANT }
        } else {
            FloatArray(count) { buffer.short.toFloat() }
        }
    } else null

    val tiltXs: ByteArray? = if (mask.hasTiltX()) {
        if (buffer.remaining() < count * 1) throw IllegalArgumentException("Truncated tiltX section")
        ByteArray(count) { buffer.get() }
    } else null

    val tiltYs: ByteArray? = if (mask.hasTiltY()) {
        if (buffer.remaining() < count * 1) throw IllegalArgumentException("Truncated tiltY section")
        ByteArray(count) { buffer.get() }
    } else null

    val dts: ShortArray? = if (mask.hasDeltaTime()) {
        if (buffer.remaining() < count * 2) throw IllegalArgumentException("Truncated dt section")
        ShortArray(count) { buffer.short }
    } else null

    if (buffer.hasRemaining()) {
        throw IllegalArgumentException("Trailing bytes after decoding stroke")
    }
    return StrokePoints(xs, ys, pressures, tiltXs, tiltYs, dts)
}


/** Reads the next coordinates from [buffer], first all x and then all y. */
private fun readCoordinates(buffer: ByteBuffer, precision: Int): FloatArray {
    val size = buffer.int
    if (size < 0 || buffer.remaining() < size) {
        throw IllegalArgumentException("Truncated coordinates section")
    }
    val bytes = ByteArray(size)
    buffer.get(bytes)
    return decode(bytes, precision)
}