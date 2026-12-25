package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class PdfToEpubEngineTest {

    private lateinit var context: Context
    private lateinit var samplePdfFile: File
    private lateinit var samplePdfUri: Uri

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)

        samplePdfFile = File(context.cacheDir, "sample_for_epub.pdf")
        val doc = PDDocument()
        val page1 = PDPage()
        val page2 = PDPage()
        doc.addPage(page1)
        doc.addPage(page2)

        PDPageContentStream(doc, page1).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Chapter 1: The Beginning of Digital Publishing.")
            cs.endText()
        }

        PDPageContentStream(doc, page2).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Chapter 2: The Future of E-Books and Reflow.")
            cs.endText()
        }

        val outline = PDDocumentOutline()
        outline.addLast(PDOutlineItem().apply { title = "Opening"; destination = PDPageFitDestination().apply { page = page1 } })
        outline.addLast(PDOutlineItem().apply { title = "Future"; destination = PDPageFitDestination().apply { page = page2 } })
        doc.documentCatalog.documentOutline = outline

        doc.save(samplePdfFile)
        doc.close()
        samplePdfUri = Uri.fromFile(samplePdfFile)
    }

    @Test
    fun testPdfToEpub_createsCompliantEpubPackage() = runBlocking {
        val destEpubFile = File(context.cacheDir, "output_book.epub")
        val destEpubUri = Uri.fromFile(destEpubFile)

        val result = PdfToEpubEngine.pdfToEpub(
            context = context,
            inputStream = FileInputStream(samplePdfFile),
            outputStream = FileOutputStream(destEpubFile),
            bookTitle = "Sample E-Book",
            authorName = "Author Name"
        )

        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        assertTrue(destEpubFile.exists() && destEpubFile.length() > 0)

        // Verify valid EPUB / ZIP container structure
        val zip = ZipFile(destEpubFile)
        assertNotNull("Must contain mimetype", zip.getEntry("mimetype"))
        assertNotNull("Must contain META-INF/container.xml", zip.getEntry("META-INF/container.xml"))
        assertNotNull("Must contain OEBPS/content.opf", zip.getEntry("OEBPS/content.opf"))
        assertNotNull("Must contain OEBPS/nav.xhtml", zip.getEntry("OEBPS/nav.xhtml"))
        assertNotNull("Must contain chapter 1", zip.getEntry("OEBPS/chapter_1.xhtml"))
        assertNotNull("Must contain chapter 2", zip.getEntry("OEBPS/chapter_2.xhtml"))
        zip.close()
    }

    @Test
    fun pdfEpubPdfRoundTripCompletesBothOutputPipes() = runBlocking {
        val epub = java.io.ByteArrayOutputStream()
        FileInputStream(samplePdfFile).use { input ->
            val result = PdfToEpubEngine.pdfToEpub(context, input, epub, "Round trip", "Fixture")
            assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        }
        val pdf = java.io.ByteArrayOutputStream()
        val result = PdfToEpubEngine.epubToPdf(context, java.io.ByteArrayInputStream(epub.toByteArray()), pdf)
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        PDDocument.load(pdf.toByteArray()).use { document ->
            assertTrue(document.numberOfPages > 0)
            val text = com.tom_roush.pdfbox.text.PDFTextStripper().getText(document)
            assertTrue(text.contains("The Beginning of Digital Publishing"))
            assertTrue(text.contains("The Future of E-Books and Reflow"))
        }
    }

    @Test
    fun pdfToEpubPreservesRichContentAndGroupsByOutline() = runBlocking {
        val source = File(context.cacheDir, "rich_epub_source.pdf")
        PDDocument().use { document ->
            val first = PDPage()
            val second = PDPage()
            document.addPage(first)
            document.addPage(second)
            val unicode = PDFBoxResourceLoader.getStream("com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf").use {
                PDType0Font.load(document, it, true)
            }
            PDPageContentStream(document, first).use { content ->
                content.beginText()
                content.setFont(unicode, 18f)
                content.newLineAtOffset(50f, 740f)
                content.showText("Introduction")
                content.endText()
                content.beginText()
                content.setFont(unicode, 11f)
                content.newLineAtOffset(50f, 700f)
                content.showText("Română și русский текст.")
                content.endText()
            }
            first.annotations.add(PDAnnotationLink().apply {
                rectangle = PDRectangle(50f, 695f, 180f, 16f)
                action = PDActionURI().apply { uri = "https://example.com/rich" }
            })
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.rgb(20, 120, 200))
            val image = LosslessFactory.createFromImage(document, bitmap)
            bitmap.recycle()
            PDPageContentStream(document, first, PDPageContentStream.AppendMode.APPEND, true).use {
                it.drawImage(image, 50f, 600f, 40f, 40f)
            }
            PDPageContentStream(document, second).use { content ->
                content.beginText()
                content.setFont(unicode, 11f)
                content.newLineAtOffset(50f, 700f)
                content.showText("Second chapter body")
                content.endText()
            }
            document.documentCatalog.documentOutline = PDDocumentOutline().apply {
                addLast(PDOutlineItem().apply { title = "Opening"; destination = PDPageFitDestination().apply { page = first } })
                addLast(PDOutlineItem().apply { title = "Second"; destination = PDPageFitDestination().apply { page = second } })
            }
            FileOutputStream(source).use(document::save)
        }

        val output = File(context.cacheDir, "rich_output.epub")
        val result = PdfToEpubEngine.pdfToEpub(context, FileInputStream(source), FileOutputStream(output), "Rich", "Fixture")
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        ZipFile(output).use { zip ->
            val first = zip.readText("OEBPS/chapter_1.xhtml")
            val second = zip.readText("OEBPS/chapter_2.xhtml")
            assertTrue(first.contains("Română și русский текст."))
            assertTrue(Regex("<h[12][^>]*>Introduction</h[12]>").containsMatchIn(first))
            assertTrue(first.contains("href=\"https://example.com/rich\""))
            assertTrue(first.contains("<img src=\"images/image_1."))
            assertTrue(second.contains("Second chapter body"))
            assertNull(zip.getEntry("OEBPS/chapter_3.xhtml"))
            val opf = zip.readText("OEBPS/content.opf")
            assertTrue(opf.contains("media_image_1"))
            assertFalse(opf.contains("2026-08-25T12:00:00Z"))
        }
    }

    @Test
    fun epubToPdfPreservesUnicodeImagesTablesAndLinks() = runBlocking {
        val epub = File(context.cacheDir, "third_party_unicode.epub")
        writeThirdPartyEpub(epub, "Русский текст", "Română: ș și ț")
        val output = ByteArrayOutputStream()
        val result = PdfToEpubEngine.epubToPdf(context, FileInputStream(epub), output)
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        PDDocument.load(output.toByteArray()).use { document ->
            val text = com.tom_roush.pdfbox.text.PDFTextStripper().getText(document)
            assertTrue(text.contains("Română: ș și ț"))
            assertTrue(text.contains("Русский текст"))
            assertTrue(text.contains("Name"))
            assertTrue(text.contains("3.14"))
            assertTrue(document.pages.any { page ->
                page.annotations.filterIsInstance<PDAnnotationLink>().any {
                    (it.action as? PDActionURI)?.uri == "https://example.com/epub"
                }
            })
            assertTrue(document.pages.any { page ->
                page.resources.xObjectNames.any { page.resources.getXObject(it) is PDImageXObject }
            })
        }
    }

    @Test
    fun epubToPdfFailsInsteadOfDroppingUnsupportedGlyphs() = runBlocking {
        val epub = File(context.cacheDir, "unsupported_glyph.epub")
        writeThirdPartyEpub(epub, "中文", "Unsupported glyph fixture")
        val result = PdfToEpubEngine.epubToPdf(context, FileInputStream(epub), ByteArrayOutputStream())
        assertTrue("Unsupported glyphs must be reported, not silently discarded", result.isFailure)
    }

    @Test
    fun epubToPdfRejectsResourcesEscapingArchiveRoot() = runBlocking {
        val epub = File(context.cacheDir, "traversal.epub")
        writeThirdPartyEpub(epub, "Text", "Heading", chapterHref = "../../outside.xhtml")
        val result = PdfToEpubEngine.epubToPdf(context, FileInputStream(epub), ByteArrayOutputStream())
        assertTrue(result.isFailure)
    }

    private fun writeThirdPartyEpub(
        file: File,
        bodyText: String,
        heading: String,
        chapterHref: String = "text/chapter.xhtml"
    ) {
        val png = ByteArrayOutputStream()
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(Color.MAGENTA)
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)
        bitmap.recycle()
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            fun entry(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            entry("mimetype", "application/epub+zip")
            entry("META-INF/container.xml", """<?xml version="1.0"?><container xmlns="urn:oasis:names:tc:opendocument:xmlns:container" version="1.0"><rootfiles><rootfile media-type="application/oebps-package+xml" full-path="OEBPS/package.opf"/></rootfiles></container>""")
            entry("OEBPS/package.opf", """<?xml version="1.0"?><opf:package xmlns:opf="http://www.idpf.org/2007/opf" xmlns:dc="http://purl.org/dc/elements/1.1/" version="3.0" unique-identifier="id"><opf:metadata><dc:title>Cărți и книги</dc:title><dc:language>ro</dc:language></opf:metadata><opf:manifest><opf:item media-type="application/xhtml+xml" href="$chapterHref" id="chapter"/><opf:item properties="nav" media-type="application/xhtml+xml" href="navigation.xhtml" id="nav"/><opf:item media-type="image/png" href="images/pixel.png" id="pixel"/></opf:manifest><opf:spine><opf:itemref idref="chapter"/></opf:spine></opf:package>""")
            entry("OEBPS/navigation.xhtml", """<html xmlns="http://www.w3.org/1999/xhtml"><body><nav>Navigation must not enter the spine implicitly</nav></body></html>""")
            if (!chapterHref.contains("..")) entry("OEBPS/text/chapter.xhtml", """<?xml version="1.0"?><html xmlns="http://www.w3.org/1999/xhtml"><head><title>Fixture</title></head><body><h2>$heading</h2><p><a href="https://example.com/epub">$bodyText</a></p><table><tr><th>Name</th><th>Value</th></tr><tr><td>Pi</td><td>3.14</td></tr></table><figure><img src="../images/pixel.png" alt="Magenta pixel"/></figure></body></html>""")
            zip.putNextEntry(ZipEntry("OEBPS/images/pixel.png"))
            zip.write(png.toByteArray())
            zip.closeEntry()
        }
    }

    private fun ZipFile.readText(name: String): String {
        val entry = getEntry(name) ?: throw AssertionError("Missing ZIP entry $name")
        return getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
    }
}
