package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class PdfCompressorTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    @Test
    fun testCompressPdfDeduplicatesSharedImagesOnAndroid() = runBlocking {
        val sourceFile = File(files.root, "shared_source.pdf")
        val doc = PDDocument()
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.RED)
        val pdImage = LosslessFactory.createFromImage(doc, bitmap)

        for (i in 1..3) {
            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.drawImage(pdImage, 50f, 50f, 200f, 200f)
            }
        }
        FileOutputStream(sourceFile).use { doc.save(it) }
        doc.close()
        bitmap.recycle()

        val destFile = File(files.root, "shared_compressed.pdf")

        val result = PdfCompressor.compressPdf(
            context,
            Uri.fromFile(sourceFile),
            Uri.fromFile(destFile),
            quality = 0.5f
        )

        assertTrue(result.isSuccess)
        assertTrue(destFile.exists() && destFile.length() > 0)
        PDDocument.load(destFile).use { cDoc ->
            org.junit.Assert.assertEquals(3, cDoc.numberOfPages)
            val p0Cos = cDoc.getPage(0).resources.xObjectNames.map { cDoc.getPage(0).resources.getXObject(it).cosObject }
            val p1Cos = cDoc.getPage(1).resources.xObjectNames.map { cDoc.getPage(1).resources.getXObject(it).cosObject }
            org.junit.Assert.assertEquals("Shared image COS object should be identical across pages", p0Cos, p1Cos)
        }
    }

    @Test
    fun testAdvancedCompressionOptions() = runBlocking<Unit> {
        val sourceFile = File(files.root, "source_adv.pdf")
        val destFile = File(files.root, "dest_adv.pdf")
        PDDocument().use { document ->
            document.documentInformation.apply {
                title = "Synthetic title"
                author = "Synthetic author"
            }
            val page = PDPage().also(document::addPage)
            val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.BLUE)
                val image = LosslessFactory.createFromImage(document, bitmap)
                PDPageContentStream(document, page).use { it.drawImage(image, 50f, 50f, 200f, 200f) }
                document.save(sourceFile)
            } finally {
                bitmap.recycle()
            }
        }

        val result = PdfCompressor.compressPdf(
            context,
            Uri.fromFile(sourceFile),
            Uri.fromFile(destFile),
            quality = 0.5f,
            useGrayscale = true,
            useLossless = true,
            stripMetadata = true
        )

        assertTrue("Advanced compression should be successful", result.isSuccess)
        assertTrue("Destination file should exist", destFile.exists())
        assertTrue("Destination file should have content", destFile.length() > 0)

        PDDocument.load(destFile).use { doc ->
            assertTrue("Title should be stripped", doc.documentInformation.title.isNullOrEmpty())
            assertTrue("Author should be stripped", doc.documentInformation.author.isNullOrEmpty())
        }
    }
}
