package dev.droidkit.pocketharness.ghost

import java.io.ByteArrayInputStream
import java.util.zip.InflaterInputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SolidBlackPngEncoderTest {
    @Test
    fun `black png has valid signature dimensions and opaque black pixels`() {
        val png = SolidBlackPngEncoder.black(3, 2)

        assertArrayEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10), png.copyOfRange(0, 8))
        assertEquals(3, readInt(png, 16))
        assertEquals(2, readInt(png, 20))

        val idatOffset = findChunk(png, "IDAT")
        val idatLength = readInt(png, idatOffset)
        val compressed = png.copyOfRange(idatOffset + 8, idatOffset + 8 + idatLength)
        val raw = InflaterInputStream(ByteArrayInputStream(compressed)).readBytes()
        assertEquals((1 + 3 * 4) * 2, raw.size)
        for (y in 0 until 2) {
            val rowStart = y * (1 + 3 * 4)
            assertEquals(0, raw[rowStart].toInt())
            for (x in 0 until 3) {
                val pixel = rowStart + 1 + x * 4
                assertEquals(0, raw[pixel].toInt())
                assertEquals(0, raw[pixel + 1].toInt())
                assertEquals(0, raw[pixel + 2].toInt())
                assertEquals(0xFF, raw[pixel + 3].toInt() and 0xFF)
            }
        }
    }

    @Test
    fun `ghost capture wire round trips bytes with original timestamp and rejects raw frames`() {
        val png = byteArrayOf(1, 2, 3, 4)
        val encoded = GhostCaptureWire.encode(png, capturedAtMs = 9_876L)

        val decoded = GhostCaptureWire.decode(encoded)

        assertEquals(9_876L, decoded?.capturedAtMs)
        assertArrayEquals(png, decoded?.pngBytes)
        assertTrue(GhostCaptureWire.decode(png) == null)
    }

    private fun readInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun findChunk(bytes: ByteArray, type: String): Int {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        var offset = 8
        while (offset + 8 <= bytes.size) {
            if (bytes.copyOfRange(offset + 4, offset + 8).contentEquals(typeBytes)) return offset
            offset += 12 + readInt(bytes, offset)
        }
        error("PNG chunk not found: $type")
    }
}
