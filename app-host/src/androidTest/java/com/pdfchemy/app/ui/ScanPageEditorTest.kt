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
    fun exportFiltersUseOriginalPixelsWithoutRecyclingTheDraft() {
        val source = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888)
        val color = Color.rgb(100, 50, 25)
        source.setPixel(0, 0, color)
        source.setPixel(1, 0, Color.BLACK)
        try {
            assertSame(source, applyScanFilter(source, ScanFilterMode.ORIGINAL))
            for (filter in listOf(ScanFilterMode.MAGIC_COLOR, ScanFilterMode.BLACK_AND_WHITE, ScanFilterMode.GRAYSCALE)) {
                val result = applyScanFilter(source, filter)
                try {
                    val pixel = result.getPixel(0, 0)
                    when (filter) {
                        ScanFilterMode.MAGIC_COLOR -> assertEquals(Color.rgb(110, 50, 20), pixel)
                        ScanFilterMode.BLACK_AND_WHITE -> {
                            assertTrue(Color.red(pixel) in 102..103)
                            assertEquals(Color.BLACK, result.getPixel(1, 0))
                        }
                        ScanFilterMode.GRAYSCALE -> {
                            assertEquals(Color.red(pixel), Color.green(pixel))
                            assertEquals(Color.red(pixel), Color.blue(pixel))
                            assertTrue(Color.red(pixel) in 58..60)
                        }
                        else -> error("Unexpected filter")
                    }
                } finally {
                    result.recycle()
                }
                assertEquals(color, source.getPixel(0, 0))
            }
        } finally {
            source.recycle()
        }
    }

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
    fun largePagePreviewIsBoundedAndFailedEditsLeaveTheDraftUntouched() {
        val page = Bitmap.createBitmap(2400, 1200, Bitmap.Config.ARGB_8888)
        try {
            page.eraseColor(Color.BLUE)
            val preview = ScanPageEditor.preview(page, ScanPageEditor.CropMargins(left = .25f), 90)
            try {
                assertEquals(384, preview.width)
                assertEquals(576, preview.height)
                assertEquals(Color.BLUE, preview.getPixel(0, 0))
            } finally { preview.recycle() }
            assertTrue(runCatching { ScanPageEditor.preview(page, ScanPageEditor.CropMargins(top = .7f), 90) }.isFailure)
            assertEquals(2400, page.width)
            assertEquals(Color.BLUE, page.getPixel(0, 0))
        } finally { page.recycle() }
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
