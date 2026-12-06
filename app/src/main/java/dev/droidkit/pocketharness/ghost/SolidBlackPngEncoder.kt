package dev.droidkit.pocketharness.ghost

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

internal object SolidBlackPngEncoder {
    private val signature = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)

    fun black(width: Int, height: Int): ByteArray {
        require(width > 0 && height > 0) { "PNG dimensions must be positive" }
        val rowBytes = 1 + width.toLong() * 4L
        val rawSize = rowBytes * height.toLong()
        require(rawSize <= Int.MAX_VALUE) { "PNG dimensions are too large" }

        val raw = ByteArray(rawSize.toInt())
        for (y in 0 until height) {
            val rowStart = y * rowBytes.toInt()
            for (x in 0 until width) {
                raw[rowStart + 1 + x * 4 + 3] = 0xFF.toByte()
            }
        }

        val compressedOutput = ByteArrayOutputStream()
        DeflaterOutputStream(compressedOutput, Deflater(Deflater.BEST_SPEED)).use { output ->
            output.write(raw)
        }

        val ihdr = ByteArrayOutputStream(13).apply {
            writeInt(width)
            writeInt(height)
            write(8)
            write(6)
            write(0)
            write(0)
            write(0)
        }.toByteArray()

        return ByteArrayOutputStream().apply {
            write(signature)
            writeChunk("IHDR", ihdr)
            writeChunk("IDAT", compressedOutput.toByteArray())
            writeChunk("IEND", byteArrayOf())
        }.toByteArray()
    }

    private fun ByteArrayOutputStream.writeChunk(type: String, data: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        writeInt(data.size)
        write(typeBytes)
        write(data)
        val crc = CRC32()
        crc.update(typeBytes)
        crc.update(data)
        writeInt(crc.value.toInt())
    }

    private fun ByteArrayOutputStream.writeInt(value: Int) {
        write((value ushr 24) and 0xFF)
        write((value ushr 16) and 0xFF)
        write((value ushr 8) and 0xFF)
        write(value and 0xFF)
    }
}
