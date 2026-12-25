package com.ethran.notable.data.db

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Base64
import kotlin.math.abs

class StrokePointConverterTest {

    private fun assertPointsApproxEqual(expected: List<StrokePoint>, actual: List<StrokePoint>) {
        assertEquals("count mismatch", expected.size, actual.size)
        expected.zip(actual).forEachIndexed { i, (e, a) ->
            // Precision 2 in encoding => ~1e-2 absolute tolerance on x/y.
            assertTrue("x[$i]: expected ${e.x} ≈ ${a.x}", abs(e.x - a.x) < 1e-2f)
            assertTrue("y[$i]: expected ${e.y} ≈ ${a.y}", abs(e.y - a.y) < 1e-2f)
            if (e.pressure == null) {
                assertNull("pressure[$i]", a.pressure)
            } else {
                // v2 stores normalized pressure as uint16 fixed-point => ~1/65535 tolerance.
                assertNotNull("pressure[$i]", a.pressure)
                assertTrue(
                    "pressure[$i]: expected ${e.pressure} ≈ ${a.pressure}",
                    abs(e.pressure - a.pressure!!) < 1e-4f
                )
            }
            assertEquals("tiltX[$i]", e.tiltX, a.tiltX)
            assertEquals("tiltY[$i]", e.tiltY, a.tiltY)
            assertEquals("dt[$i]", e.dt, a.dt)
        }
    }

    @Test
    fun roundTrip_bare_points_preserves_coordinates() {
        val points = listOf(
            StrokePoint(x = 0f, y = 0f),
            StrokePoint(x = 10.25f, y = 20.5f),
            StrokePoint(x = 100.75f, y = 50.0f),
        )
        val mask = computeStrokeMask(points)
        assertEquals(0, mask)

        val encoded = encodeStrokePoints(points)
        val decoded = decodeStrokePoints(encoded)
        assertPointsApproxEqual(points, decoded)
    }

    @Test
    fun roundTrip_pressure_only_mask() {
        val points = listOf(
            StrokePoint(x = 0f, y = 0f, pressure = 0.25f),
            StrokePoint(x = 1f, y = 1f, pressure = 0.75f),
        )
        val encoded = encodeStrokePoints(points)
        val decoded = decodeStrokePoints(encoded)
        assertPointsApproxEqual(points, decoded)
        decoded.forEach {
            assertNotNull(it.pressure)
            assertNull(it.tiltX)
            assertNull(it.tiltY)
            assertNull(it.dt)
        }
    }

    @Test
    fun encode_clamps_out_of_range_pressure() {
        // The v2 encoder requires normalized [0,1] input; out-of-range values are clamped.
        val points = listOf(
            StrokePoint(x = 0f, y = 0f, pressure = 4096f),
            StrokePoint(x = 1f, y = 1f, pressure = -1f),
        )
        val decoded = decodeStrokePoints(encodeStrokePoints(points))
        assertEquals(1f, decoded[0].pressure!!, 1e-4f)
        assertEquals(0f, decoded[1].pressure!!, 1e-4f)
    }

    @Test
    fun decode_v1_blob_returns_raw_pressure() {
        // v1 stored raw digitizer pressure as int16. Build a v1 blob by encoding a tiny
        // (uncompressed) stroke, then patching the version byte and the pressure section
        // using the documented layout:
        //   header(9) | X_SIZE(4) | X_DATA | Y_SIZE(4) | Y_DATA | pressure[count] int16
        val points = listOf(
            StrokePoint(x = 0f, y = 0f, pressure = 0f),
            StrokePoint(x = 1f, y = 1f, pressure = 0f),
        )
        val encoded = encodeStrokePoints(points)
        assertEquals("fixture must be uncompressed", 0.toByte(), encoded[8])
        encoded[2] = 1 // version byte -> v1

        val buf = java.nio.ByteBuffer.wrap(encoded).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        buf.position(9)
        buf.position(buf.position() + 4 + buf.getInt(buf.position())) // skip X section
        buf.position(buf.position() + 4 + buf.getInt(buf.position())) // skip Y section
        buf.putShort(100.toShort()).putShort(4096.toShort()) // raw v1 pressure values

        val decoded = decodeStrokePoints(encoded)
        assertEquals(100f, decoded[0].pressure!!, 1e-4f)
        assertEquals(4096f, decoded[1].pressure!!, 1e-4f)
    }

    @Test
    fun header_mask_matches_computed_mask() {
        val points = listOf(
            StrokePoint(x = 0f, y = 0f, pressure = 100f, tiltY = 5),
        )
        val expectedMask = computeStrokeMask(points)
        val encoded = encodeStrokePoints(points)
        assertEquals(expectedMask, getStrokeMask(encoded))
    }

    @Test
    fun large_stroke_round_trips_through_compression() {
        // Many points → raw body well over the 512-byte threshold; values are
        // highly compressible (monotonic), so the encoder should pick LZ4 and
        // the decoder must still reconstruct the points exactly.
        val points = (0 until 500).map {
            StrokePoint(
                x = it.toFloat(),
                y = (it * 2).toFloat(),
                pressure = (it % 100) / 100f,
                tiltX = (it % 21) - 10,
                tiltY = (it % 41) - 20,
                dt = (it % 50).toUShort(),
            )
        }
        val encoded = encodeStrokePoints(points)
        assertEquals("fixture must be compressed", 1.toByte(), encoded[8])
        val decoded = decodeStrokePoints(encoded)
        assertPointsApproxEqual(points, decoded)
    }

    @Test
    fun stored_form_of_every_value_stays_the_same() {
        val points = listOf(
            StrokePoint(x = 1.25f, y = 2f, pressure = 1f, tiltX = -10, tiltY = 20, dt = 0.toUShort()),
            StrokePoint(x = 3f, y = 4f, pressure = 0f, tiltX = -5, tiltY = 25, dt = 300.toUShort()),
        )
        val header = "5342020f0200000000" // "SB", version 2, all four values, 2 points, not compressed
        val coordinates = "0400000079467d49" + "040000006f4b6f4b" // x, y
        val values = "ffff0000" + "f6fb" + "1419" + "00002c01" // pressure, tilt x, tilt y, time
        val encoded = encodeStrokePoints(points)
        assertEquals(header + coordinates + values, encoded.joinToString("") { "%02x".format(it) })
        assertEquals(points, decodeStrokePoints(encoded))
    }

    @Test
    fun decode_reads_a_stroke_that_an_older_version_stored() {
        // Compressed by lz4-java 1.15.0.
        val stored = Base64.getDecoder().decode(
            "U0ICAfQBAAABvgsAAH/nAwAAP2dFAgD////UAesDL29LAgD////UH/8BAP///9JQ//////8="
        )
        val line = List(500) { StrokePoint(x = it.toFloat(), y = it * 2f, pressure = 1f) }
        assertEquals(line, decodeStrokePoints(stored))
    }

    @Test
    fun decode_rejects_a_compressed_stroke_whose_mask_does_not_fit() {
        fun line(count: Int, pressure: Float?) = encodeStrokePoints(
            List(count) { StrokePoint(x = it.toFloat(), y = it.toFloat(), pressure = pressure) }
        )
        val missing = line(count = 500, pressure = null)
        assertEquals("fixture must be compressed", 1.toByte(), missing[8])
        missing[3] = 1 // the mask claims a pressure that is not there
        // Leaves a longer stroke in the reused buffer, whose data must not pass for the pressure.
        decodeStrokePoints(line(count = 2000, pressure = 0.5f))
        assertThrows(IllegalArgumentException::class.java) { decodeStrokePoints(missing) }

        val unnamed = line(count = 500, pressure = 0.5f)
        unnamed[3] = 0 // the mask does not name the pressure that is there
        assertThrows(IllegalArgumentException::class.java) { decodeStrokePoints(unnamed) }
    }

    @Test(expected = IllegalArgumentException::class)
    fun decode_rejects_buffer_too_small_for_header() {
        decodeStrokePoints(ByteArray(4))
    }

    @Test
    fun decode_rejects_bad_magic() {
        val encoded = encodeStrokePoints(
            listOf(StrokePoint(x = 0f, y = 0f), StrokePoint(x = 1f, y = 1f))
        )
        encoded[0] = 'X'.code.toByte()
        try {
            decodeStrokePoints(encoded)
            fail("expected IllegalArgumentException for bad magic")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Bad magic"))
        }
    }

    @Test
    fun decode_rejects_future_version() {
        val encoded = encodeStrokePoints(
            listOf(StrokePoint(x = 0f, y = 0f), StrokePoint(x = 1f, y = 1f))
        )
        encoded[2] = 99.toByte() // version byte
        try {
            decodeStrokePoints(encoded)
            fail("expected IllegalArgumentException for unsupported version")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Unsupported version"))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun getStrokeMask_rejects_truncated_header() {
        getStrokeMask(ByteArray(3))
    }

    @Test
    fun getStrokeMask_rejects_bad_magic() {
        val bytes = ByteArray(16)
        // MAGIC bytes are wrong (all zero), should fail before reading further.
        try {
            getStrokeMask(bytes)
            fail("expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("Bad magic"))
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun encode_rejects_empty_points() {
        encodeStrokePoints(emptyList())
    }

    @Test
    fun encode_rejects_non_uniform_pressure() {
        // First point has pressure (mask bit set), second is null → validateUniform must fail.
        val points = listOf(
            StrokePoint(x = 0f, y = 0f, pressure = 100f),
            StrokePoint(x = 1f, y = 1f, pressure = null),
        )
        try {
            encodeStrokePoints(points)
            fail("expected IllegalArgumentException for non-uniform pressure")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("pressure"))
        }
    }

    @Test
    fun encode_rejects_non_uniform_when_first_lacks_field() {
        // First point lacks pressure (mask bit clear), but a later point has it.
        val points = listOf(
            StrokePoint(x = 0f, y = 0f, pressure = null),
            StrokePoint(x = 1f, y = 1f, pressure = 100f),
        )
        try {
            encodeStrokePoints(points)
            fail("expected IllegalArgumentException for non-uniform pressure (extra)")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("pressure"))
        }
    }
}
