package com.pdfchemy.app.security

import android.graphics.Bitmap
import androidx.core.graphics.createBitmap
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Fixed raw ARGB rows; no encoded image decoder is involved in the host. */
object PixelWire {
    fun write(bitmap: Bitmap?, output: OutputStream, checkActive: () -> Unit = {}) {
        val out = DataOutputStream(output.buffered())
        if (bitmap == null) {
            out.writeInt(0)
            out.writeInt(0)
            out.flush()
            return
        }
        SecurityLimits.requirePixels(bitmap.width, bitmap.height)
        out.writeInt(bitmap.width); out.writeInt(bitmap.height)
        val row = IntArray(bitmap.width)
        val bytes = ByteArray(row.size * 4)
        val pixels = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).asIntBuffer()
        for (y in 0 until bitmap.height) {
            if (y % 16 == 0) checkActive()
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            pixels.position(0)
            pixels.put(row)
            out.write(bytes)
        }
        out.flush()
    }
    fun read(input: InputStream, requireEnd: Boolean = false,
             maxBytes: Long = SecurityLimits.MAX_RENDER_PIXELS * 4, checkActive: () -> Unit = {}): Bitmap? {
        val stream = DataInputStream(input)
        val width = stream.readInt(); val height = stream.readInt()
        if (width == 0 && height == 0) {
            if (requireEnd) require(stream.read() == -1) { "Unexpected empty frame payload" }
            return null
        }
        SecurityLimits.requirePixels(width, height)
        require(width.toLong() * height * 4 <= maxBytes) { "Frame exceeds its reservation" }
        val bitmap = createBitmap(width, height)
        try {
            val row = IntArray(width)
            val bytes = ByteArray(width * 4)
            val pixels = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN).asIntBuffer()
            for (y in 0 until height) {
                if (y % 16 == 0) checkActive()
                stream.readFully(bytes)
                pixels.position(0)
                pixels.get(row)
                bitmap.setPixels(row, 0, width, 0, y, width, 1)
            }
            if (requireEnd) require(stream.read() == -1) { "Unexpected trailing pixel data" }
            return bitmap
        } catch (e: Exception) { bitmap.recycle(); throw e }
    }
}
