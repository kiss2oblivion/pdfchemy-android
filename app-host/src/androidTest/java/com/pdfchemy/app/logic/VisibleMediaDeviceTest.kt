package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class VisibleMediaDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test fun epubUsesPaintedInstancesAndExcludesCoveredPixels() = checkMedia(word = false)
    @Test fun wordUsesPaintedInstancesAndExcludesCoveredPixels() = checkMedia(word = true)

    @Test fun epubKeepsChartBetweenEditableLinesAlongsideRasterLogo() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val input = File.createTempFile("mixed_artwork_", ".pdf", context.cacheDir)
        val output = File.createTempFile("mixed_artwork_", ".epub", context.cacheDir)
        val logo = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            logo.eraseColor(Color.GREEN)
            PDDocument().use { document ->
                val page = PDPage(PDRectangle(360f, 520f)).also(document::addPage)
                val image = LosslessFactory.createFromImage(document, logo)
                PDPageContentStream(document, page).use { cs ->
                    fun label(text: String, y: Float) {
                        cs.beginText()
                        cs.setNonStrokingColor(0f, 0f, 0f)
                        cs.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 14f)
                        cs.newLineAtOffset(45f, y)
                        cs.showText(text)
                        cs.endText()
                    }
                    cs.drawImage(image, 45f, 440f, 44f, 44f)
                    label("Above the chart", 380f)
                    cs.setNonStrokingColor(0f, 0f, 1f)
                    cs.addRect(45f, 180f, 40f, 80f)
                    cs.addRect(100f, 180f, 40f, 145f)
                    cs.fill()
                    label("Below the chart", 100f)
                }
                document.save(input)
            }
            val original = input.readBytes()
            input.inputStream().use { source ->
                output.outputStream().use { target -> PdfToEpubEngine.pdfToEpub(context, source, target).getOrThrow() }
            }
            assertArrayEquals(original, input.readBytes())
            ZipFile(output).use { zip ->
                val chapter = zip.getInputStream(zip.getEntry("OEBPS/chapter_1.xhtml")).bufferedReader().use { it.readText() }
                val above = chapter.indexOf("Above the chart")
                val below = chapter.indexOf("Below the chart")
                val images = Regex("<img[^>]+src=\"([^\"]+)\"").findAll(chapter).toList()
                assertEquals(2, images.size)
                assertTrue(images[0].range.last < above && above < images[1].range.first && images[1].range.last < below)
                fun read(i: Int, verify: (Bitmap) -> Unit) {
                    val entry = requireNotNull(zip.getEntry("OEBPS/" + images[i].groupValues[1]))
                    val bitmap = zip.getInputStream(entry).use { requireNotNull(BitmapFactory.decodeStream(it)) }
                    try { verify(bitmap) } finally { bitmap.recycle() }
                }
                read(0) { assertTrue(Color.green(it.getPixel(it.width / 2, it.height / 2)) > 200) }
                read(1) {
                    fun blue(x: Int, y: Int): Boolean {
                        val sample = it.getPixel(it.width * x / 4, it.height * y / 4)
                        return Color.alpha(sample) > 200 && Color.blue(sample) > 200 && Color.red(sample) < 30
                    }
                    assertTrue(blue(1, 3) && blue(3, 1) && !blue(1, 1))
                }
            }
        } finally {
            logo.recycle()
            input.delete()
            output.delete()
        }
    }

    @Test fun croppedImageOccurrencesUseDisplayedCoordinates() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val input = File.createTempFile("regions_", ".pdf", context.cacheDir)
        val word = File.createTempFile("regions_", ".docx", context.cacheDir)
        val epub = File.createTempFile("regions_", ".epub", context.cacheDir)
        val bitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        try {
            PDDocument().use { document ->
                val colors = listOf(Color.BLUE, Color.GREEN, Color.CYAN, Color.MAGENTA)
                for ((i, color) in colors.withIndex()) {
                    val page = PDPage(PDRectangle(320f, 400f)).apply {
                        cropBox = PDRectangle(30f, 40f, 200f, 300f)
                        rotation = i * 90
                    }
                    document.addPage(page)
                    bitmap.eraseColor(color)
                    val mark = LosslessFactory.createFromImage(document, bitmap)
                    PDPageContentStream(document, page).use { cs ->
                        cs.drawImage(mark, 65f, 90f, 45f, 50f)
                    }
                }
                document.save(input)
            }
            val original = input.readBytes()
            OfficeExportEngine.exportToWord(context, Uri.fromFile(input), Uri.fromFile(word), false).getOrThrow()
            input.inputStream().use { source ->
                epub.outputStream().use { target -> PdfToEpubEngine.pdfToEpub(context, source, target).getOrThrow() }
            }
            assertArrayEquals(original, input.readBytes())
            for (file in listOf(word, epub)) ZipFile(file).use { zip ->
                val prefix = if (file == word) "word/media/" else "OEBPS/images/"
                val colors = zip.entries().asSequence().filter { it.name.startsWith(prefix) && !it.isDirectory }
                    .mapIndexed { i, entry ->
                        val pixels = zip.getInputStream(entry).use { requireNotNull(BitmapFactory.decodeStream(it)) }
                        try {
                            val center = pixels.getPixel(pixels.width / 2, pixels.height / 2)
                            if (file == epub && i != 0) {
                                // Rotated EPUB pages use a complete, noneditable page image.
                                // The mark's center in the original crop is (57.5, 75) from bottom left.
                                assertEquals(Color.WHITE, center)
                                val width = if (i == 2) 200 else 300
                                val height = 500 - width
                                assertEquals(2 * width, pixels.width)
                                assertEquals(2 * height, pixels.height)
                                when (i) {
                                    1 -> pixels.getPixel(150, 115)
                                    2 -> pixels.getPixel(285, 150)
                                    3 -> pixels.getPixel(450, 285)
                                    else -> error("Extra page image")
                                }
                            } else center
                        } finally { pixels.recycle() }
                    }.toList()
                assertEquals(4, colors.size)
                assertEquals(listOf(Color.BLUE, Color.GREEN, Color.CYAN, Color.MAGENTA), colors)
            }
        } finally {
            bitmap.recycle()
            input.delete()
            word.delete()
            epub.delete()
        }
    }

    @Test fun concealedTextCannotReappearInEditableExports() =
        checkHiddenText(listOf(Cover.LATER_FILL, Cover.INVISIBLE_MODE))

    @Test fun sameColorTextOnOpaqueBackgroundStaysConcealed() =
        checkHiddenText(listOf(Cover.EARLIER_FILL))

    private enum class Cover { LATER_FILL, INVISIBLE_MODE, EARLIER_FILL }

    private fun checkHiddenText(cases: List<Cover>) = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        for (cover in cases) {
            val input = File.createTempFile("covered_", ".pdf", context.cacheDir)
            val word = File.createTempFile("covered_", ".docx", context.cacheDir)
            val sheet = File.createTempFile("covered_", ".xlsx", context.cacheDir)
            val epub = File.createTempFile("covered_", ".epub", context.cacheDir)
            try {
                PDDocument().use { document ->
                    val page = PDPage().also(document::addPage)
                    PDPageContentStream(document, page).use { cs ->
                        if (cover == Cover.EARLIER_FILL) {
                            cs.addRect(44f, 580f, 180f, 28f)
                            cs.fill()
                        }
                        cs.beginText()
                        cs.setFont(com.tom_roush.pdfbox.pdmodel.font.PDType1Font.HELVETICA, 12f)
                        cs.newLineAtOffset(58f, 662f)
                        cs.showText("Visible row")
                        cs.newLineAtOffset(0f, -72f)
                        if (cover == Cover.INVISIBLE_MODE) cs.setRenderingMode(com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode.NEITHER)
                        cs.showText("Hidden value")
                        cs.endText()
                        if (cover == Cover.LATER_FILL) {
                            cs.addRect(44f, 580f, 180f, 28f)
                            cs.fill()
                        }
                    }
                    document.save(input)
                }
                val bytes = input.readBytes()
                val original = Uri.fromFile(input)
                val rejectedWord = OfficeExportEngine.exportToWord(context, original, Uri.fromFile(word), false).isFailure
                val rejectedSheet = OfficeExportEngine.exportToExcel(context, original, Uri.fromFile(sheet)).isFailure
                val rejectedBook = input.inputStream().use { source ->
                    epub.outputStream().use { output ->
                        PdfToEpubEngine.pdfToEpub(context, source, output).isFailure
                    }
                }
                assertArrayEquals(bytes, input.readBytes())
                for (file in listOf(word, sheet, epub)) {
                    val leaked = file.length() > 0L && ZipFile(file).use { zip ->
                        zip.entries().asSequence().filter { it.name.endsWith(".xml") || it.name.endsWith(".xhtml") }
                            .any { zip.getInputStream(it).bufferedReader().use { r -> "Hidden value" in r.readText() } }
                    }
                    android.util.Log.i("UiEvidence", "cover=$cover type=${file.extension} token=$leaked bytes=${file.length()}")
                }
                assertTrue(rejectedWord)
                assertTrue(rejectedSheet)
                assertTrue(rejectedBook)
                for (file in listOf(word, sheet, epub)) assertEquals(0L, file.length())
            } finally {
                input.delete()
                word.delete()
                sheet.delete()
                epub.delete()
            }
        }
    }

    @Test fun conditionalAndCyclicFormsCannotLeakThroughAnExport() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        for (cycle in listOf(false, true)) {
            val input = File.createTempFile("conditional_", ".pdf", context.cacheDir)
            val word = File.createTempFile("rejected_", ".docx", context.cacheDir)
            val epub = File.createTempFile("rejected_", ".epub", context.cacheDir)
            try {
                PDDocument().use { document ->
                    val page = PDPage().also(document::addPage)
                    val form = PDFormXObject(document).apply {
                        resources = PDResources()
                        bBox = PDRectangle(60f, 60f)
                    }
                    PDPageContentStream(document, form, form.contentStream.createOutputStream()).use { stream ->
                        if (cycle) stream.drawForm(form) else {
                            form.cosObject.setItem(com.tom_roush.pdfbox.cos.COSName.OC,
                                com.tom_roush.pdfbox.cos.COSDictionary())
                            val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                            try {
                                bitmap.eraseColor(Color.RED)
                                stream.drawImage(LosslessFactory.createFromImage(document, bitmap), 0f, 0f, 60f, 60f)
                            } finally { bitmap.recycle() }
                        }
                    }
                    PDPageContentStream(document, page).use { it.drawForm(form) }
                    document.save(input)
                }
                val bytes = input.readBytes()
                assertTrue(OfficeExportEngine.exportToWord(context, Uri.fromFile(input), Uri.fromFile(word), false).isFailure)
                input.inputStream().use { source ->
                    epub.outputStream().use { target ->
                        assertTrue(PdfToEpubEngine.pdfToEpub(context, source, target).isFailure)
                    }
                }
                assertArrayEquals(bytes, input.readBytes())
                assertEquals(0L, word.length())
                assertEquals(0L, epub.length())
            } finally {
                input.delete()
                word.delete()
                epub.delete()
            }
        }
    }

    private fun checkMedia(word: Boolean) {
        PDFBoxResourceLoader.init(context)
        val input = File.createTempFile("visible", ".pdf", context.cacheDir)
        val output = File.createTempFile("painted", if (word) ".docx" else ".epub", context.cacheDir)
        try {
            PDDocument().use { document ->
                val page = PDPage(PDRectangle(360f, 480f)).also(document::addPage)
                fun image(color: Int) = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).let {
                    it.eraseColor(color)
                    try { LosslessFactory.createFromImage(document, it) } finally { it.recycle() }
                }
                page.resources = PDResources().apply { add(image(Color.RED)) }
                val form = PDFormXObject(document).apply {
                    resources = PDResources()
                    bBox = PDRectangle(60f, 60f)
                }
                PDPageContentStream(document, form, form.contentStream.createOutputStream()).use {
                    it.drawImage(image(Color.BLUE), 0f, 0f, 60f, 60f)
                }
                PDPageContentStream(document, page).use { stream ->
                    for (top in listOf(330f, 210f)) {
                        stream.saveGraphicsState()
                        stream.transform(Matrix.getTranslateInstance(80f, top))
                        stream.drawForm(form)
                        stream.restoreGraphicsState()
                    }
                    // A later opaque fill covers the right half of the green image.
                    // Neither the unused red resource nor the covered green pixels may escape.
                    stream.drawImage(image(Color.GREEN), 80f, 90f, 60f, 60f)
                    stream.setNonStrokingColor(0, 0, 0)
                    stream.addRect(110f, 90f, 30f, 60f)
                    stream.fill()
                }
                document.save(input)
            }
            val original = input.readBytes()
            runBlocking {
                if (word) OfficeExportEngine.exportToWord(context, Uri.fromFile(input), Uri.fromFile(output), false).getOrThrow()
                else input.inputStream().use { source ->
                    output.outputStream().use { target ->
                        PdfToEpubEngine.pdfToEpub(context, source, target).getOrThrow()
                    }
                }
            }
            assertArrayEquals(original, input.readBytes())
            ZipFile(output).use { zip ->
                val body = if (word) "word/document.xml" else "OEBPS/chapter_1.xhtml"
                val xml = zip.getInputStream(zip.getEntry(body)).use {
                    DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it)
                }
                assertEquals(3, xml.getElementsByTagName(if (word) "w:drawing" else "img").length)
                val prefix = if (word) "word/media/" else "OEBPS/images/"
                val pixels = zip.entries().asSequence().filter { it.name.startsWith(prefix) && !it.isDirectory }.map { entry ->
                    val bitmap = zip.getInputStream(entry).use { requireNotNull(BitmapFactory.decodeStream(it)) }
                    try {
                        bitmap.getPixel(bitmap.width / 4, bitmap.height / 2) to
                            bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height / 2)
                    } finally { bitmap.recycle() }
                }.toList()
                assertFalse("Unused resource", pixels.any { Color.red(it.first) > 180 })
                assertTrue("Painted form missing", pixels.any { Color.blue(it.first) > 180 })
                val covered = pixels.single { Color.green(it.first) > 180 }
                assertTrue("Covered pixels recovered from archive", Color.green(covered.second) < 20)
            }
        } finally {
            input.delete()
            output.delete()
        }
    }
}
