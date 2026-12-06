package dev.droidkit.pocketharness.ghost

import android.graphics.Bitmap
import android.media.Image
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

internal object RgbaPngEncoder {
    fun blank(width: Int, height: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(android.graphics.Color.BLACK)
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    fun encode(image: Image, width: Int, height: Int): ByteArray? {
        if (width <= 0 || height <= 0) return null
        val plane = image.planes.firstOrNull() ?: return null
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        if (pixelStride <= 0 || rowStride < width * pixelStride) return null

        val bytesPerPixel = 4
        val packedRowBytes = width * bytesPerPixel
        val packed = ByteArray(packedRowBytes * height)
        val source = plane.buffer.duplicate()
        val sourceCapacity = source.capacity()

        if (pixelStride == bytesPerPixel) {
            for (y in 0 until height) {
                val sourcePosition = y * rowStride
                val destinationPosition = y * packedRowBytes
                if (sourcePosition < 0 || sourcePosition + packedRowBytes > sourceCapacity) return null
                source.position(sourcePosition)
                source.get(packed, destinationPosition, packedRowBytes)
            }
        } else {
            for (y in 0 until height) {
                val rowStart = y * rowStride
                for (x in 0 until width) {
                    val sourcePosition = rowStart + x * pixelStride
                    val destinationPosition = (y * width + x) * bytesPerPixel
                    if (sourcePosition < 0 || sourcePosition + 3 >= sourceCapacity) return null
                    packed[destinationPosition] = source.get(sourcePosition)
                    packed[destinationPosition + 1] = source.get(sourcePosition + 1)
                    packed[destinationPosition + 2] = source.get(sourcePosition + 2)
                    packed[destinationPosition + 3] = source.get(sourcePosition + 3)
                }
            }
        }

        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(packed))
            val output = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                output.toByteArray()
            } else {
                null
            }
        } finally {
            bitmap.recycle()
        }
    }
}
