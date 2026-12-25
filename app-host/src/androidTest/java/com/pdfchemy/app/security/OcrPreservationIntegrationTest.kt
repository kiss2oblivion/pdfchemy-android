package com.pdfchemy.app.security

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pdfchemy.app.jail.OcrOptions
import com.pdfchemy.app.logic.PdfGateway
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class OcrPreservationIntegrationTest {
    @Test(timeout = 180_000)
    fun selectedRangePreservesUnselectedContentAndOriginalPageImages() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("ocr_preserve_source_", ".pdf", context.cacheDir)
        val output = File.createTempFile("ocr_preserve_output_", ".pdf", context.cacheDir)
        val scan = textBitmap("LOCAL DOCUMENT", 86f)
        try {
            PDDocument().use { document ->
                val vectorPage = PDPage(PDRectangle.LETTER)
                document.addPage(vectorPage)
                PDPageContentStream(document, vectorPage).use { content ->
                    content.setNonStrokingColor(0.1f, 0.4f, 0.8f)
                    content.addRect(40f, 600f, 200f, 100f)
                    content.fill()
                    content.beginText()
                    content.setFont(PDType1Font.HELVETICA, 24f)
                    content.newLineAtOffset(40f, 550f)
                    content.showText("ORIGINAL VECTOR CONTENT")
                    content.endText()
                }
                addScanPage(document, scan)

                document.save(source)
            }

            val contract = PdfGateway.executeOcr(
                context,
                Uri.fromFile(source),
                Uri.fromFile(output),
                OcrOptions(pageRange = "2")
            ) {}
            assertTrue(contract.success)

            PDDocument.load(source).use { before ->
                PDDocument.load(output).use { after ->
                    assertEquals(2, after.numberOfPages)
                    assertArrayEquals(
                        "Unselected page content must remain byte-equivalent after decoding",
                        before.getPage(0).contents.use { it.readBytes() },
                        after.getPage(0).contents.use { it.readBytes() }
                    )
                    assertEquals(1, imageCount(before.getPage(1)))
                    assertEquals("OCR must not add a replacement page raster", 1, imageCount(after.getPage(1)))
                    val firstPageText = PDFTextStripper().apply { startPage = 1; endPage = 1 }.getText(after)
                    assertTrue(firstPageText.contains("ORIGINAL VECTOR CONTENT"))
                    val secondPageText = PDFTextStripper().apply { startPage = 2; endPage = 2 }.getText(after)
                    assertTrue(secondPageText.uppercase().contains("LOCAL DOCUMENT"))
                }
            }
        } finally {
            scan.recycle()
            source.delete()
            output.delete()
        }
    }

    @Test(timeout = 180_000)
    fun russianOcrRetainsUnicodeSearchableText() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("ocr_unicode_source_", ".pdf", context.cacheDir)
        val output = File.createTempFile("ocr_unicode_output_", ".pdf", context.cacheDir)
        val scan = textBitmap("ПРИВЕТ МИР", 92f)
        try {
            PDDocument().use { document ->
                addScanPage(document, scan)
                document.save(source)
            }
            val contract = PdfGateway.executeOcr(
                context,
                Uri.fromFile(source),
                Uri.fromFile(output),
                OcrOptions(language = "rus")
            ) {}
            assertTrue(contract.success)
            PDDocument.load(output).use { document ->
                val text = PDFTextStripper().getText(document)
                assertTrue("Recognized Cyrillic must survive the embedded text layer: $text", text.contains("ПРИВЕТ"))
            }
        } finally {
            scan.recycle()
            source.delete()
            output.delete()
        }
    }

    private fun textBitmap(text: String, textSize: Float): Bitmap =
        Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888).also { bitmap ->
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                drawText(text, 50f, 400f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    this.textSize = textSize
                    typeface = Typeface.DEFAULT_BOLD
                })
            }
        }

    private fun addScanPage(document: PDDocument, bitmap: Bitmap) {
        val page = PDPage(PDRectangle(600f, 400f))
        document.addPage(page)
        val image = JPEGFactory.createFromImage(document, bitmap, 0.95f)
        PDPageContentStream(document, page).use { it.drawImage(image, 0f, 0f, 600f, 400f) }
    }

    private fun imageCount(page: PDPage): Int = page.resources.xObjectNames.count {
        page.resources.getXObject(it) is PDImageXObject
    }
}
