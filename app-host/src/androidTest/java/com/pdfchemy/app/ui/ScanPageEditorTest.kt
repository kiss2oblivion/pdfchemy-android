package com.pdfchemy.app.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScanPageEditorTest {
    @Test
    fun cropAndQuarterTurnPreserveExpectedGeometryAndPixels() {
        val source = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.RED)
        for (x in 50 until 100) for (y in 0 until 80) source.setPixel(x, y, Color.BLUE)
        var cropped: Bitmap? = null
        var rotated: Bitmap? = null
        try {
            cropped = ScanPageEditor.transform(
                source,
                ScanPageEditor.CropMargins(left = 0.1f, top = 0.25f, right = 0.2f, bottom = 0.25f)
            )
            assertEquals(70, cropped.width)
            assertEquals(40, cropped.height)
            assertEquals(Color.RED, cropped.getPixel(0, 0))
            assertEquals(Color.BLUE, cropped.getPixel(cropped.width - 1, cropped.height - 1))

            rotated = ScanPageEditor.transform(cropped, ScanPageEditor.CropMargins(), 90)
            assertEquals(40, rotated.width)
            assertEquals(70, rotated.height)
            assertEquals(Color.BLUE, rotated.getPixel(0, rotated.height - 1))
        } finally {
            rotated?.recycle()
            cropped?.recycle()
            source.recycle()
        }
    }

    @Test
    fun identityEditDoesNotAllocateAndInvalidMarginsFail() {
        val source = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888)
        try {
            assertSame(source, ScanPageEditor.transform(source, ScanPageEditor.CropMargins()))
            val invalid = listOf(
                ScanPageEditor.CropMargins(left = 0.5f),
                ScanPageEditor.CropMargins(top = Float.NaN),
                ScanPageEditor.CropMargins(right = -0.1f)
            )
            invalid.forEach { margins ->
                val failure = runCatching { ScanPageEditor.transform(source, margins) }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException)
            }
        } finally {
            source.recycle()
        }
    }
}
