package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipInputStream

@RunWith(AndroidJUnit4::class)
class OfficeExportEngineTest {

    private lateinit var context: Context
    private lateinit var samplePdfFile: File
    private lateinit var samplePdfUri: Uri

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)

        // Create a real multi-page PDF document
        samplePdfFile = File(context.cacheDir, "sample_report.pdf")
        val doc = PDDocument()

        // Page 1
        val page1 = PDPage()
        doc.addPage(page1)
        PDPageContentStream(doc, page1).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
            cs.newLineAtOffset(50f, 750f)
            cs.showText("Quarterly Financial Report")
            cs.endText()

            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Revenue, Expenses, Profit")
            cs.newLineAtOffset(0f, -20f)
            cs.showText("100000, 45000, 55000")
            cs.endText()
        }

        // Page 2
        val page2 = PDPage()
        doc.addPage(page2)
        PDPageContentStream(doc, page2).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA_BOLD, 14f)
            cs.newLineAtOffset(50f, 750f)
            cs.showText("Key Conclusions")
            cs.endText()

            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("All targets were achieved successfully.")
            cs.endText()
        }

        FileOutputStream(samplePdfFile).use { out ->
            doc.save(out)
        }
        doc.close()

        samplePdfUri = Uri.fromFile(samplePdfFile)
    }

    @Test
    fun testExportToWordDocx_generatesValidOpenXmlZip() = runBlocking {
        val destDocx = File(context.cacheDir, "output.docx")
        val destUri = Uri.fromFile(destDocx)

        val result = OfficeExportEngine.exportToWord(context, samplePdfUri, destUri)
        assertTrue("Export to Word should succeed", result.isSuccess)

        val report = result.getOrThrow()
        assertEquals(OfficeFormat.WORD, report.format)
        assertEquals(2, report.pageCount)
        assertTrue("Output docx should have size > 0", destDocx.length() > 0)

        // Verify ZIP archive entries
        val entries = mutableListOf<String>()
        ZipInputStream(FileInputStream(destDocx)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries.add(entry.name)
                entry = zip.nextEntry
            }
        }

        assertTrue("Must contain [Content_Types].xml", entries.contains("[Content_Types].xml"))
        assertTrue("Must contain word/document.xml", entries.contains("word/document.xml"))
        assertTrue("Must contain word/styles.xml", entries.contains("word/styles.xml"))
    }

    @Test
    fun wordPreservesEditableParagraphsStylesAndPageOrientation() = runBlocking {
        val source = File.createTempFile("styled_word_", ".pdf", context.cacheDir)
        val output = File.createTempFile("styled_word_", ".docx", context.cacheDir)
        try {
            PDDocument().use { document ->
                val portrait = PDPage().also(document::addPage)
                val landscape = PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle(792f, 612f))
                    .also(document::addPage)
                PDPageContentStream(document, portrait).use { stream ->
                    stream.beginText()
                    stream.newLineAtOffset(50f, 740f)
                    stream.setFont(PDType1Font.HELVETICA_BOLD, 20f)
                    stream.showText("Editable heading")
                    stream.newLineAtOffset(0f, -50f)
                    stream.setFont(PDType1Font.HELVETICA, 12f)
                    stream.showText("The first line continues")
                    stream.newLineAtOffset(0f, -14f)
                    stream.showText("on the ")
                    stream.setFont(PDType1Font.HELVETICA_OBLIQUE, 12f)
                    stream.showText("second line.")
                    stream.endText()
                }
                PDPageContentStream(document, landscape).use { stream ->
                    stream.beginText()
                    stream.newLineAtOffset(50f, 550f)
                    stream.setFont(PDType1Font.HELVETICA, 12f)
                    stream.showText("The landscape page has a separate section.")
                    stream.endText()
                }
                document.save(source)
            }
            val report = OfficeExportEngine.exportToWord(context, Uri.fromFile(source), Uri.fromFile(output)).getOrThrow()
            assertEquals(3, report.itemsExtracted)
            val namespace = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
            java.util.zip.ZipFile(output).use { archive ->
                val builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                }.newDocumentBuilder()
                val doc = archive.getInputStream(archive.getEntry("word/document.xml")).use(builder::parse)
                val paragraphs = doc.getElementsByTagNameNS(namespace, "p")
                assertEquals("Editable heading", paragraphs.item(0).textContent)
                assertEquals("The first line continues on the second line.", paragraphs.item(1).textContent)
                assertEquals("The landscape page has a separate section.", paragraphs.item(2).textContent)
                val style = doc.getElementsByTagNameNS(namespace, "pStyle").item(0) as org.w3c.dom.Element
                assertEquals("Heading1", style.getAttributeNS(namespace, "val"))
                assertEquals(1, doc.getElementsByTagNameNS(namespace, "b").length)
                val italic = doc.getElementsByTagNameNS(namespace, "i").item(0)
                assertTrue(italic.parentNode.parentNode.textContent.contains("second"))
                val sizes = doc.getElementsByTagNameNS(namespace, "pgSz")
                assertEquals(2, sizes.length)
                val landscape = sizes.item(1) as org.w3c.dom.Element
                assertEquals("landscape", landscape.getAttributeNS(namespace, "orient"))
                assertEquals("15840", landscape.getAttributeNS(namespace, "w"))
                assertEquals("12240", landscape.getAttributeNS(namespace, "h"))
            }
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test
    fun testExportToExcelXlsx_generatesValidSpreadsheetZip() = runBlocking {
        val destXlsx = File(context.cacheDir, "output.xlsx")
        val destUri = Uri.fromFile(destXlsx)

        val result = OfficeExportEngine.exportToExcel(context, samplePdfUri, destUri)
        assertTrue("Export to Excel should succeed", result.isSuccess)

        val report = result.getOrThrow()
        assertEquals(OfficeFormat.EXCEL, report.format)
        assertEquals(2, report.pageCount)
        assertTrue("Output xlsx should have size > 0", destXlsx.length() > 0)

        // Verify ZIP archive entries
        val entries = mutableListOf<String>()
        ZipInputStream(FileInputStream(destXlsx)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries.add(entry.name)
                entry = zip.nextEntry
            }
        }

        assertTrue("Must contain [Content_Types].xml", entries.contains("[Content_Types].xml"))
        assertTrue("Must contain xl/workbook.xml", entries.contains("xl/workbook.xml"))
        assertTrue("Must contain xl/worksheets/sheet1.xml", entries.contains("xl/worksheets/sheet1.xml"))
    }

    @Test
    fun excelPreservesMissingCellsIdentifiersAndDecimalScale() = runBlocking {
        val source = File.createTempFile("positioned_table_", ".pdf", context.cacheDir)
        val output = File.createTempFile("positioned_table_", ".xlsx", context.cacheDir)
        try {
            PDDocument().use { document ->
                val page = PDPage().also(document::addPage)
                PDPageContentStream(document, page).use { stream ->
                    fun cell(text: String, x: Float, y: Float, rightAligned: Boolean = false) {
                        val font = PDType1Font.HELVETICA
                        val left = if (rightAligned) x - font.getStringWidth(text) * .012f else x
                        stream.beginText()
                        stream.setFont(font, 12f)
                        stream.newLineAtOffset(left, y)
                        stream.showText(text)
                        stream.endText()
                    }
                    cell("Identifier", 50f, 730f)
                    cell("Status", 202f, 730f)
                    cell("Amount", 410f, 730f, rightAligned = true)
                    cell("00123", 50f, 705f)
                    cell("12.30", 410f, 705f, rightAligned = true)
                    cell("1234567890123456", 50f, 680f)
                    cell("Open", 202f, 680f)
                    cell("-3.50", 410f, 680f, rightAligned = true)
                    cell("Closed", 202f, 655f)
                    cell("100", 410f, 655f, rightAligned = true)
                }
                document.save(source)
            }
            val report = OfficeExportEngine.exportToExcel(context, Uri.fromFile(source), Uri.fromFile(output)).getOrThrow()
            assertEquals(10, report.itemsExtracted)
            val namespace = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            java.util.zip.ZipFile(output).use { archive ->
                val builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                }.newDocumentBuilder()
                val sheet = archive.getInputStream(archive.getEntry("xl/worksheets/sheet1.xml")).use(builder::parse)
                val nodes = sheet.getElementsByTagNameNS(namespace, "c")
                val cells = (0 until nodes.length).associate {
                    val cell = nodes.item(it) as org.w3c.dom.Element
                    cell.getAttribute("r") to cell
                }
                assertEquals("00123", cells.getValue("A2").textContent)
                assertEquals("inlineStr", cells.getValue("A2").getAttribute("t"))
                assertFalse("The missing status should leave B2 empty", cells.containsKey("B2"))
                assertEquals("12.30", cells.getValue("C2").textContent)
                assertEquals("n", cells.getValue("C2").getAttribute("t"))
                assertEquals("2", cells.getValue("C2").getAttribute("s"))
                assertEquals("1234567890123456", cells.getValue("A3").textContent)
                assertEquals("inlineStr", cells.getValue("A3").getAttribute("t"))
                assertFalse("The missing identifier should leave A4 empty", cells.containsKey("A4"))
                assertEquals("Closed", cells.getValue("B4").textContent)
                assertEquals("100", cells.getValue("C4").textContent)

                val styles = archive.getInputStream(archive.getEntry("xl/styles.xml")).use(builder::parse)
                val formats = styles.getElementsByTagNameNS(namespace, "numFmt")
                assertEquals("0.00", (formats.item(1) as org.w3c.dom.Element).getAttribute("formatCode"))
            }
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test
    fun powerpointEditableModeUsesTextBoxesAndFallsBackForGraphicPages() = runBlocking {
        val source = File.createTempFile("editable_presentation_", ".pdf", context.cacheDir)
        val output = File.createTempFile("editable_presentation_", ".pptx", context.cacheDir)
        try {
            PDDocument.load(samplePdfFile).use { document ->
                document.addPage(PDPage())
                val graphicsPage = PDPage().also(document::addPage)
                PDPageContentStream(document, graphicsPage).use { stream ->
                    stream.addRect(50f, 50f, 200f, 300f)
                    stream.fill()
                }
                val closingPage = PDPage().also(document::addPage)
                PDPageContentStream(document, closingPage).use { stream ->
                    stream.beginText()
                    stream.newLineAtOffset(50f, 740f)
                    stream.setFont(PDType1Font.HELVETICA, 12f)
                    stream.showText("Last slide after graphic pages")
                    stream.endText()
                }
                document.save(source)
            }

            val report = OfficeExportEngine.exportToPowerPoint(
                context, Uri.fromFile(source), Uri.fromFile(output), editableText = true
            ).getOrThrow()
            assertEquals(5, report.pageCount)

            val presentation = "http://schemas.openxmlformats.org/presentationml/2006/main"
            val drawing = "http://schemas.openxmlformats.org/drawingml/2006/main"
            java.util.zip.ZipFile(output).use { archive ->
                val builder = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply {
                    isNamespaceAware = true
                }.newDocumentBuilder()
                fun slide(page: Int) = archive.getInputStream(archive.getEntry("ppt/slides/slide$page.xml")).use(builder::parse)
                val first = slide(1)
                assertEquals(3, first.getElementsByTagNameNS(presentation, "sp").length)
                val box = first.getElementsByTagNameNS(presentation, "cNvSpPr").item(0) as org.w3c.dom.Element
                assertEquals("1", box.getAttribute("txBox"))
                assertEquals("Quarterly Financial Report", first.getElementsByTagNameNS(drawing, "t").item(0).textContent)
                assertEquals(0, first.getElementsByTagNameNS(presentation, "pic").length)
                assertNull(archive.getEntry("ppt/media/image1.jpeg"))
                for (page in listOf(3, 4)) {
                    assertEquals(1, slide(page).getElementsByTagNameNS(presentation, "pic").length)
                    assertNotNull(archive.getEntry("ppt/media/image$page.jpeg"))
                }
                assertEquals("Last slide after graphic pages",
                    slide(5).getElementsByTagNameNS(drawing, "t").item(0).textContent)
            }
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test
    fun testExportToPowerPointPptx_generatesValidPresentationZip() = runBlocking {
        val destPptx = File(context.cacheDir, "output.pptx")
        val destUri = Uri.fromFile(destPptx)

        val result = OfficeExportEngine.exportToPowerPoint(context, samplePdfUri, destUri)
        assertTrue("Export to PowerPoint should succeed", result.isSuccess)

        val report = result.getOrThrow()
        assertEquals(OfficeFormat.POWERPOINT, report.format)
        assertEquals(2, report.pageCount)
        assertTrue("Output pptx should have size > 0", destPptx.length() > 0)

        // Verify ZIP archive entries
        val entries = mutableListOf<String>()
        ZipInputStream(FileInputStream(destPptx)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                entries.add(entry.name)
                entry = zip.nextEntry
            }
        }

        assertTrue("Must contain [Content_Types].xml", entries.contains("[Content_Types].xml"))
        assertTrue("Must contain ppt/presentation.xml", entries.contains("ppt/presentation.xml"))
        assertTrue("Must contain ppt/slides/slide1.xml", entries.contains("ppt/slides/slide1.xml"))
        assertTrue("Must contain ppt/slides/slide2.xml", entries.contains("ppt/slides/slide2.xml"))
        java.util.zip.ZipFile(destPptx).use { zip ->
            for (page in 1..2) {
                val xml = zip.getInputStream(zip.getEntry("ppt/slides/slide$page.xml")).use { it.readBytes() }
                val document = javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                    .newDocumentBuilder().parse(xml.inputStream())
                assertEquals("Each page must be visible as a picture, not just stored in the ZIP", 1,
                    document.getElementsByTagNameNS("http://schemas.openxmlformats.org/presentationml/2006/main", "pic").length)
                assertEquals(1, document.getElementsByTagNameNS("http://schemas.openxmlformats.org/drawingml/2006/main", "blip").length)
            }
        }
    }
}
