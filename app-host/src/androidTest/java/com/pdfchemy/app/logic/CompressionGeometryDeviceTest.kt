package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class CompressionGeometryDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val unused = COSName.getPDFName("Unused")

    private fun image(pdf: PDDocument, alpha: Boolean): PDImageXObject {
        val bitmap = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.setHasAlpha(alpha)
            val rng = java.util.Random(27)
            val row = IntArray(bitmap.width)
            for (y in 0 until bitmap.height) {
                for (i in row.indices) {
                    val a = if (alpha && i < 800) 128 else 255
                    row[i] = Color.argb(a, 200 + rng.nextInt(56), rng.nextInt(50), rng.nextInt(50))
                }
                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
            LosslessFactory.createFromImage(pdf, bitmap)
        } finally { bitmap.recycle() }
    }

    private fun fixture(file: File, alpha: Boolean) {
        PDFBoxResourceLoader.init(context)
        PDDocument().use { pdf ->
            val shared = image(pdf, alpha)
            val first = PDPage(PDRectangle.A4).also(pdf::addPage)
            first.resources = PDResources().apply { put(unused, image(pdf, false)) }
            PDPageContentStream(pdf, first).use { cs ->
                cs.drawImage(shared, 44f, 60f, 72f, 36f)
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 18f)
                cs.newLineAtOffset(50f, 200f)
                cs.showText("Kept text")
                cs.endText()
            }
            val second = PDPage(PDRectangle(1400f, 1200f)).also(pdf::addPage)
            PDPageContentStream(pdf, second).use { cs ->
                // The long side is vertical. The large occurrence needs 600 samples at 150 dpi.
                cs.transform(Matrix(0f, 1f, -1f, 0f, 650f, 200f))
                cs.drawImage(shared, 0f, 0f, 288f, 144f)
            }
            pdf.save(file)
        }
    }

    private fun painted(page: PDPage): PDImageXObject {
        val resources = page.resources
        return resources.getXObject(resources.xObjectNames.single { it != unused }) as PDImageXObject
    }

    private fun exercise(lossless: Boolean) = runBlocking<Unit> {
        val source = File.createTempFile("geometry_", ".pdf", context.cacheDir)
        val output = File.createTempFile("smaller_", ".pdf", context.cacheDir)
        try {
            fixture(source, lossless)
            val original = source.readBytes()
            val result = PdfCompressor.compressPdf(context, Uri.fromFile(source), Uri.fromFile(output),
                useLossless = lossless, targetMb = 0.001f).getOrThrow()
            assertArrayEquals(original, source.readBytes())
            assertEquals(1, result.imagesProcessed)
            assertTrue(result.targetMissed)
            assertEquals(output.length(), result.achievedBytes)
            if (!lossless) assertTrue(output.length() < source.length())
            PDDocument.load(output).use { pdf ->
                assertEquals(2, pdf.numberOfPages)
                assertEquals("Kept text", PDFTextStripper().getText(pdf).trim())
                assertEquals(1400f, pdf.getPage(1).mediaBox.width, 0f)
                val image = painted(pdf.getPage(0))
                assertSame(image.cosObject, painted(pdf.getPage(1)).cosObject)
                assertEquals(if (lossless) 1600 else 600, image.width)
                assertEquals(if (lossless) 800 else 300, image.height)
                PDDocument.load(source).use { input ->
                    val oldUnused = input.getPage(0).resources.getXObject(unused) as PDImageXObject
                    val newUnused = pdf.getPage(0).resources.getXObject(unused) as PDImageXObject
                    assertArrayEquals(oldUnused.cosObject.createRawInputStream().use { it.readBytes() },
                        newUnused.cosObject.createRawInputStream().use { it.readBytes() })
                    if (lossless) {
                        val before = painted(input.getPage(0))
                        for ((a,b) in listOf(before to image, requireNotNull(before.softMask) to requireNotNull(image.softMask))) {
                            assertEquals(a.bitsPerComponent, b.bitsPerComponent)
                            assertEquals(a.colorSpace.name, b.colorSpace.name)
                            assertArrayEquals(a.cosObject.createInputStream().use { it.readBytes() },
                                b.cosObject.createInputStream().use { it.readBytes() })
                        }
                    }
                }
            }
            val before = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(source), 1, 700))
            try {
                val after = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(output), 1, 700))
                try {
                    assertEquals(before.width, after.width)
                    assertEquals(before.height, after.height)
                    if (lossless) assertTrue(before.sameAs(after))
                    for (bitmap in listOf(before, after)) {
                        val inside = bitmap.getPixel(270, 420)
                        assertTrue(Color.red(inside) - Color.blue(inside) > 85)
                        assertEquals(Color.WHITE, bitmap.getPixel(200, 420))
                    }
                } finally { after.recycle() }
            } finally { before.recycle() }
            android.util.Log.i("UiEvidence", "lossless=$lossless originalBytes=${source.length()} achievedBytes=${result.achievedBytes}")
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test fun losslessOptimizesUnfilteredHighDepthAndPaletteSamplesInPlace() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("palette_", ".pdf", context.cacheDir)
        val output = File.createTempFile("deflated_", ".pdf", context.cacheDir)
        val lut = byteArrayOf(0, 0, -1, -1, 0, 0)
        val rows = listOf(ByteArray(128 * 128 * 2) { (it % 256).toByte() }, ByteArray(128 * 16) { 0x55 })
        try {
            PDDocument().use { pdf ->
                rows.forEachIndexed { index, bytes ->
                    val page = PDPage().also(pdf::addPage)
                    val image = PDImageXObject(pdf).apply {
                        width = 128
                        height = 128
                        bitsPerComponent = if (index == 0) 16 else 1
                        if (index == 0) {
                            cosObject.setItem(COSName.COLORSPACE, COSName.DEVICEGRAY)
                        } else {
                            val spec = com.tom_roush.pdfbox.cos.COSArray()
                            spec.add(COSName.getPDFName("Indexed"))
                            spec.add(COSName.DEVICERGB)
                            spec.add(com.tom_roush.pdfbox.cos.COSInteger.ONE)
                            spec.add(com.tom_roush.pdfbox.cos.COSString(lut))
                            cosObject.setItem(COSName.COLORSPACE, spec)
                        }
                        cosObject.createRawOutputStream().use { it.write(bytes) }
                    }
                    PDPageContentStream(pdf, page).use { it.drawImage(image, 30f, 130f, 300f, 300f) }
                }
                pdf.save(source)
            }
            val original = source.readBytes()
            val result = PdfCompressor.compressPdf(context, Uri.fromFile(source), Uri.fromFile(output),
                useLossless = true).getOrThrow()
            assertArrayEquals(original, source.readBytes())
            assertEquals(2, result.imagesProcessed)
            assertTrue(output.length() < source.length())
            PDDocument.load(output).use { pdf ->
                for ((i, bytes) in rows.withIndex()) {
                    val image = painted(pdf.getPage(i))
                    assertEquals(128, image.width)
                    assertEquals(128, image.height)
                    assertEquals(if (i == 0) 16 else 1, image.bitsPerComponent)
                    assertEquals(COSName.FLATE_DECODE, image.cosObject.getDictionaryObject(COSName.FILTER))
                    assertArrayEquals(bytes, image.cosObject.createInputStream().use { it.readBytes() })
                    val space = image.cosObject.getDictionaryObject(COSName.COLORSPACE)
                    if (i == 0) assertEquals(COSName.DEVICEGRAY, space)
                    else {
                        val spec = space as com.tom_roush.pdfbox.cos.COSArray
                        assertEquals(COSName.getPDFName("Indexed"), spec.getObject(0))
                        assertArrayEquals(lut, (spec.getObject(3) as com.tom_roush.pdfbox.cos.COSString).bytes)
                    }
                }
            }
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test fun rotatedLargestUseSetsResolutionAndUnusedImageIsUntouched() = exercise(false)
    @Test fun losslessRetainsSamplesAndAlphaWithoutResizing() = exercise(true)
}
