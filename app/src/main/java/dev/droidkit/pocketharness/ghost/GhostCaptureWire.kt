package dev.droidkit.pocketharness.ghost

import dev.droidkit.pocketharness.core.CapturedDisplayFrame
import java.nio.ByteBuffer

internal object GhostCaptureWire {
    private val magic = "DKGF0001".toByteArray(Charsets.US_ASCII)
    private const val headerBytes = 16

    fun encode(pngBytes: ByteArray, capturedAtMs: Long): ByteArray {
        val buffer = ByteBuffer.allocate(headerBytes + pngBytes.size)
        buffer.put(magic)
        buffer.putLong(capturedAtMs)
        buffer.put(pngBytes)
        return buffer.array()
    }

    fun decode(bytes: ByteArray): CapturedDisplayFrame? {
        if (bytes.size <= headerBytes) return null
        if (!bytes.copyOfRange(0, magic.size).contentEquals(magic)) return null
        val capturedAtMs = ByteBuffer.wrap(bytes, magic.size, Long.SIZE_BYTES).long
        if (capturedAtMs <= 0L) return null
        return CapturedDisplayFrame(
            pngBytes = bytes.copyOfRange(headerBytes, bytes.size),
            capturedAtMs = capturedAtMs
        )
    }
}
