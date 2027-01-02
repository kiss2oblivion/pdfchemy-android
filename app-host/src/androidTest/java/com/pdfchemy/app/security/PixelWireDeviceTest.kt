package com.pdfchemy.app.security

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PixelWireDeviceTest {
    @Test fun bigEndianRowsAreCompatibleAndConsecutiveFramesStaySeparate() {
        val bitmap = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888)
        try {
            val row = intArrayOf(Color.RED, Color.BLUE, Color.GREEN, Color.WHITE, Color.BLACK, Color.TRANSPARENT)
            bitmap.setPixels(row, 0, 3, 0, 0, 3, 2)
            val bytes = ByteArrayOutputStream()
            PixelWire.write(bitmap, bytes)
            val frame = bytes.toByteArray()
            DataInputStream(frame.inputStream()).use {
                assertEquals(3, it.readInt())
                assertEquals(2, it.readInt())
                row.forEach { color -> assertEquals(color, it.readInt()) }
                assertEquals(-1, it.read())
            }
            PixelWire.write(null, bytes)
            PixelWire.write(bitmap, bytes)
            bytes.toByteArray().inputStream().use { input ->
                val first = requireNotNull(PixelWire.read(input))
                try { assertTrue(bitmap.sameAs(first)) } finally { first.recycle() }
                assertNull(PixelWire.read(input))
                val last = requireNotNull(PixelWire.read(input, requireEnd = true))
                try { assertTrue(bitmap.sameAs(last)) } finally { last.recycle() }
            }
            assertThrows(EOFException::class.java) {
                PixelWire.read(frame.copyOf(frame.size - 1).inputStream(), requireEnd = true)
            }
            assertThrows(IllegalArgumentException::class.java) {
                PixelWire.read(bytes.toByteArray().inputStream(), requireEnd = true)
            }
        } finally { bitmap.recycle() }
    }
}
