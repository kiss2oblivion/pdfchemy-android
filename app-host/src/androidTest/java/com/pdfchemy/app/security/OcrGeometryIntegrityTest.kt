package com.pdfchemy.app.security

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pdfchemy.app.logic.PdfGateway
import com.pdfchemy.app.logic.OcrLanguage
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class OcrGeometryIntegrityTest {
    @Test fun mixedDocumentKeepsDigitalContentAndMakesTheScannedPageSearchable() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("ocr_mixed_source_", ".pdf", context.cacheDir)
        val output = File.createTempFile("ocr_mixed_output_", ".pdf", context.cacheDir)
        val scan = Bitmap.createBitmap(768, 300, Bitmap.Config.ARGB_8888)
        try {
            Canvas(scan).apply {
                drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK; textSize = 64f; typeface = Typeface.DEFAULT_BOLD
                }
                drawText("SCANNED PAGE", 50f, 175f, paint)
            }
            PDDocument().use { doc ->
                doc.addPage(PDPage()) // No content stream, so subsequent page indices must stay aligned.
                val digital = PDPage().also(doc::addPage)
                PDPageContentStream(doc, digital).use { stream ->
                    stream.beginText()
                    stream.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 14f)
                    stream.newLineAtOffset(30f, 700f)
                    stream.showText("A precise digital heading.")
                    stream.endText()
                }
                val scanned = PDPage(PDRectangle(384f, 150f)).also(doc::addPage)
                PDPageContentStream(doc, scanned).use {
                    it.drawImage(JPEGFactory.createFromImage(doc, scan), 0f, 0f, 384f, 150f)
                }
                doc.save(source)
            }
            val uri = Uri.fromFile(source)
            val originalBytes = source.readBytes()
            PdfGateway.executeEngine(context, "OCR_PROCESS", uri, Uri.fromFile(output), "{}")
            assertArrayEquals(originalBytes, source.readBytes())
            PDDocument.load(source).use { original ->
                PDDocument.load(output).use { result ->
                    assertEquals(3, result.numberOfPages)
                    assertFalse(result.getPage(0).hasContents())
                    assertArrayEquals(
                        original.getPage(1).contents.use { it.readBytes() },
                        result.getPage(1).contents.use { it.readBytes() }
                    )
                    assertEquals(
                        1, result.getPage(2).resources.xObjectNames.count()
                    )
                    fun text(page: Int) = PDFTextStripper().apply {
                        startPage = page
                        endPage = page
                    }.getText(result)
                    assertEquals("A precise digital heading.", text(2).trim())
                    assertTrue(text(3).contains("SCANNED"))
                }
            }

            val reflow = com.pdfchemy.app.logic.PdfOutlineReader.loadReflowDocument(context, uri, ocrMissingText = true)
            assertEquals(listOf(1, 2, 3), reflow.sections.map { it.pageNumber })
            assertTrue(reflow.sections[0].paragraphs.isEmpty())
            assertEquals(listOf("A precise digital heading."), reflow.sections[1].paragraphs)
            assertTrue(reflow.sections[2].paragraphs.any { it.contains("SCANNED") })
        } finally {
            scan.recycle()
            source.delete()
            output.delete()
        }
    }

    @Test fun eachNewLanguageRecognizesAccentsThroughTheProgressApi() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("ocr_language_source_", ".pdf", context.cacheDir)
        val output = File.createTempFile("ocr_language_output_", ".pdf", context.cacheDir)
        val scan = Bitmap.createBitmap(1200, 300, Bitmap.Config.ARGB_8888)
        try {
            val cases = mapOf(
                OcrLanguage.FRENCH to "\u00c9cole fran\u00e7aise",
                OcrLanguage.GERMAN to "Gr\u00fc\u00dfe aus K\u00f6ln",
                OcrLanguage.ROMANIAN to "\u00cenv\u0103\u021bare rom\u00e2neasc\u0103",
                OcrLanguage.SPANISH to "Canci\u00f3n espa\u00f1ola"
            )
            for ((language, phrase) in cases) {
                Canvas(scan).apply {
                    drawColor(Color.WHITE)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.BLACK; textSize = 78f; typeface = Typeface.DEFAULT_BOLD
                    }
                    drawText(phrase, 55f, 177f, paint)
                }
                PDDocument().use { doc ->
                    val page = PDPage(PDRectangle(600f, 150f)).also(doc::addPage)
                    PDPageContentStream(doc, page).use {
                        it.drawImage(JPEGFactory.createFromImage(doc, scan), 0f, 0f, 600f, 150f)
                    }
                    doc.save(source)
                }
                val response = PdfGateway.executeOcr(context, Uri.fromFile(source), Uri.fromFile(output), language) {}
                assertTrue(response.success)
                PDDocument.load(output).use { result ->
                    val text = PDFTextStripper().getText(result).trim()
                    assertEquals("Recognition and Unicode layer for " + language.model, phrase, text)
                }
            }
        } finally {
            scan.recycle()
            source.delete()
            output.delete()
        }
    }

    @Test fun hybridKeepsDigitalHeaderAndExistingOcrWithoutDuplicatingWords() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val files = List(4) { File.createTempFile("ocr_mixed_", ".pdf", context.cacheDir) }
        val (source, normal, hybrid, again) = files
        val scan = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        try {
            Canvas(scan).apply {
                drawColor(Color.WHITE)
                drawText("LOCAL DOCUMENT", 75f, 420f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 92f
                    typeface = Typeface.DEFAULT_BOLD
                })
            }
            PDDocument().use { document ->
                val picture = JPEGFactory.createFromImage(document, scan, .98f)
                val page = PDPage(PDRectangle(660f, 500f)).apply { cropBox = PDRectangle(25f, 40f, 600f, 400f) }
                document.addPage(page)
                PDPageContentStream(document, page).use { stream ->
                    stream.drawImage(picture, 25f, 40f, 600f, 400f)
                    stream.beginText()
                    stream.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA_BOLD, 26f)
                    stream.newLineAtOffset(58f, 380f)
                    stream.showText("DIGITAL HEADER")
                    stream.endText()
                }
                document.addPage(PDPage())
                val unselected = PDPage(PDRectangle(600f, 400f))
                document.addPage(unselected)
                PDPageContentStream(document, unselected).use { it.drawImage(picture, 0f, 0f, 600f, 400f) }
                document.save(source)
            }
            val original = source.readBytes()
            suspend fun recognize(input: File, output: File, mixed: Boolean) = PdfGateway.executeOcr(
                context, Uri.fromFile(input), Uri.fromFile(output),
                com.pdfchemy.app.jail.OcrOptions(pageRange = "1-2", includeMixedPages = mixed, renderScale = 3f)
            ) {}
            fun text(file: File) = PDDocument.load(file).use { PDFTextStripper().getText(it).uppercase() }
            assertEquals("ENS", recognize(source, normal, false).pageResults)
            assertFalse(text(normal).contains("LOCAL"))
            assertEquals("ANS", recognize(source, hybrid, true).pageResults)
            assertEquals("ENS", recognize(hybrid, again, true).pageResults)
            assertArrayEquals(original, source.readBytes())
            fun raster(file: File, index: Int) = PdfRenderer(
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            ).use { renderer ->
                renderer.openPage(index).use { page ->
                    Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888).also {
                        it.eraseColor(Color.WHITE)
                        page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    }
                }
            }
            for (file in listOf(hybrid, again)) {
                val words = text(file)
                for (key in listOf("DIGITAL", "HEADER", "LOCAL", "DOCUMENT")) {
                    assertEquals(key, 1, Regex(key).findAll(words).count())
                }
                for (index in 0..2) {
                    val before = raster(source, index)
                    val after = raster(file, index)
                    try { assertTrue("Visual change on page $index", before.sameAs(after)) }
                    finally { before.recycle(); after.recycle() }
                }
            }
        } finally {
            scan.recycle()
            files.forEach { it.delete() }
        }
    }

    @Test fun ocrDoesNotRecoverPixelsOutsideTheCrop() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val input = File.createTempFile("ocr_crop_", ".pdf", context.cacheDir)
        val output = File.createTempFile("ocr_crop_", ".pdf", context.cacheDir)
        val bitmap = Bitmap.createBitmap(1200, 1000, Bitmap.Config.ARGB_8888)
        try {
            val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textSize = 84f
                typeface = Typeface.DEFAULT_BOLD
            }
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                drawText("LOCAL VISIBLE", 120f, 530f, ink)
                drawText("SECRET OUTSIDE", 120f, 925f, ink)
            }
            PDDocument().use { document ->
                val page = PDPage(PDRectangle(600f, 500f)).apply {
                    cropBox = PDRectangle(0f, 100f, 600f, 400f)
                }
                document.addPage(page)
                PDPageContentStream(document, page).use { cs ->
                    cs.drawImage(JPEGFactory.createFromImage(document, bitmap, .98f), 0f, 0f, 600f, 500f)
                }
                document.save(input)
            }
            val original = input.readBytes()
            val result = PdfGateway.executeOcr(context, Uri.fromFile(input), Uri.fromFile(output),
                com.pdfchemy.app.jail.OcrOptions()) {}
            assertArrayEquals(original, input.readBytes())
            assertEquals("A", result.pageResults)
            val words = PDDocument.load(output).use { PDFTextStripper().getText(it).uppercase() }
            assertTrue(words.contains("LOCAL") && words.contains("VISIBLE"))
            assertFalse("Search layer contains cropped text", words.contains("SECRET") || words.contains("OUTSIDE"))
        } finally {
            bitmap.recycle()
            input.delete()
            output.delete()
        }
    }

    @Test fun highDetailOcrFindsSmallTextAboveAndBelowTheBandBoundary() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("fine_print_", ".pdf", context.cacheDir)
        val output = File.createTempFile("fine_print_", ".pdf", context.cacheDir)
        val scan = Bitmap.createBitmap(900, 3300, Bitmap.Config.ARGB_8888)
        try {
            Canvas(scan).apply {
                drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.BLACK
                    textSize = 32f
                    typeface = Typeface.DEFAULT_BOLD
                }
                for ((i, word) in listOf("FIRST", "SECOND", "THIRD").withIndex()) {
                    val y = listOf(640f, 2045f, 2700f)[i]
                    drawText("$word DOCUMENT REPORT", 60f, y, paint)
                    drawText("LOCAL SAMPLE RECORD", 60f, y + 44f, paint)
                }
            }
            PDDocument().use { document ->
                val page = PDPage(PDRectangle(300f, 1100f))
                document.addPage(page)
                val image = JPEGFactory.createFromImage(document, scan, .99f)
                PDPageContentStream(document, page).use { it.drawImage(image, 0f, 0f, 300f, 1100f) }
                document.save(source)
            }
            val result = PdfGateway.executeOcr(context, Uri.fromFile(source), Uri.fromFile(output),
                com.pdfchemy.app.jail.OcrOptions(renderScale = 3f)) {}
            assertEquals("A", result.pageResults)
            PDDocument.load(output).use { document ->
                val extractor = object : PDFTextStripper() {
                    val baselines = mutableListOf<Float>()
                    override fun processTextPosition(text: com.tom_roush.pdfbox.text.TextPosition) {
                        baselines.add(text.y)
                        super.processTextPosition(text)
                    }
                }
                val text = extractor.getText(document).uppercase()
                for (word in listOf("FIRST", "SECOND", "THIRD")) {
                    assertEquals(word, 1, Regex(word).findAll(text).count())
                }
                for (y in listOf(640f, 2045f, 2700f)) {
                    assertTrue(extractor.baselines.any { kotlin.math.abs(it - y / 3f) < 6f })
                }
            }
        } finally { scan.recycle(); source.delete(); output.delete() }
    }

    @Test fun actualOcrExportPreservesFractionalBoxesCropRotationAndPixels() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("ocr_geometry_source_", ".pdf", context.cacheDir)
        val output = File.createTempFile("ocr_geometry_output_", ".pdf", context.cacheDir)
        val bitmap = Bitmap.createBitmap(600, 400, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                val paint = Paint().apply { color = Color.BLUE }
                drawRect(0f, 0f, 55f, 55f, paint)
                paint.color = Color.RED; drawRect(545f, 345f, 600f, 400f, paint)
                paint.color = Color.BLACK; paint.textSize = 48f
                paint.typeface = Typeface.DEFAULT_BOLD; paint.isAntiAlias = true
                drawText("LOCAL DOCUMENT", 45f, 220f, paint)
            }
            PDDocument().use { doc ->
                val image = JPEGFactory.createFromImage(doc, bitmap, 0.98f)
                val pages = listOf(
                    PDPage(PDRectangle(300f, 200f)),
                    PDPage(PDRectangle(595.28f, 841.89f)),
                    PDPage(PDRectangle.LETTER).apply { rotation = 180 },
                    PDPage(PDRectangle(300f, 200f)).apply { cropBox = PDRectangle(30f, 20f, 240f, 160f); rotation = 90 },
                    PDPage(PDRectangle(300f, 200f)).apply { cropBox = PDRectangle(30f, 20f, 240f, 160f); rotation = 270 },
                    PDPage(PDRectangle(-20.125f, 10.875f, 360.655f, 240.875f)).apply {
                        cropBox = PDRectangle(10.125f, 30.25f, 280.375f, 190.625f)
                        cosObject.setFloat(COSName.USER_UNIT, 1.25f)
                    }
                )
                pages.forEach { page ->
                    doc.addPage(page)
                    val box = page.mediaBox
                    PDPageContentStream(doc, page).use {
                        it.drawImage(image, box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                    }
                }
                doc.save(source)
            }
            val originalBytes = source.readBytes()
            PdfGateway.executeEngine(context, "OCR_PROCESS", Uri.fromFile(source), Uri.fromFile(output), "{}")
            assertArrayEquals("OCR must preserve its input", originalBytes, source.readBytes())
            PDDocument.load(source).use { original -> PDDocument.load(output).use { result ->
                assertEquals(6, result.numberOfPages)
                for (i in 0 until 6) {
                    val before = original.getPage(i); val after = result.getPage(i)
                    fun equalBox(label: String, left: PDRectangle, right: PDRectangle) {
                        assertArrayEquals("Page $i $label", floatArrayOf(left.lowerLeftX,left.lowerLeftY,left.upperRightX,left.upperRightY),
                            floatArrayOf(right.lowerLeftX,right.lowerLeftY,right.upperRightX,right.upperRightY), 0f)
                    }
                    equalBox("MediaBox", before.mediaBox, after.mediaBox)
                    equalBox("CropBox", before.cropBox, after.cropBox)
                    assertEquals("Page $i rotation", before.rotation, after.rotation)
                    assertEquals("Page $i UserUnit", before.cosObject.getFloat(COSName.USER_UNIT, 1f),
                        after.cosObject.getFloat(COSName.USER_UNIT, 1f), 0f)
                }
                assertTrue("Output needs an actual searchable text layer", PDFTextStripper().getText(result).contains("LOCAL"))
            } }
            fun renderer(file: File) = PdfRenderer(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY))
            renderer(source).use { original -> renderer(output).use { result ->
                for (i in 0 until 6) {
                    fun render(renderer: PdfRenderer): Bitmap = renderer.openPage(i).use { page ->
                        val scale = 800f / maxOf(page.width, page.height)
                        Bitmap.createBitmap((page.width*scale).toInt().coerceAtLeast(1), (page.height*scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).also {
                            it.eraseColor(Color.WHITE); page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        }
                    }
                    val a = render(original); val b = render(result)
                    try {
                        assertEquals(a.width,b.width); assertEquals(a.height,b.height)
                        val left = IntArray(a.width*a.height); val right = IntArray(left.size)
                        a.getPixels(left,0,a.width,0,0,a.width,a.height); b.getPixels(right,0,b.width,0,0,b.width,b.height)
                        var error = 0L
                        for (n in left.indices) for (shift in intArrayOf(0,8,16))
                            error += kotlin.math.abs(((left[n] ushr shift) and 255)-((right[n] ushr shift) and 255))
                        assertTrue("Page $i raster placement changed", error.toDouble()/(left.size*3) < 8.0)
                    } finally { a.recycle(); b.recycle() }
                }
            } }
        } finally { bitmap.recycle(); source.delete(); output.delete() }
    }
}
