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
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipFile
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

    @Test
    fun wordExportPreservesMixedGeometryHeadingsUnicodeAndImages() = runBlocking {
        val source = File(context.cacheDir, "mixed_layout.docx.source.pdf")
        PDDocument().use { document ->
            val first = PDPage(PDRectangle(400f, 600f))
            val second = PDPage(PDRectangle(700f, 400f))
            document.addPage(first)
            document.addPage(second)
            val font = PDFBoxResourceLoader.getStream("com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf").use {
                PDType0Font.load(document, it, true)
            }
            PDPageContentStream(document, first).use { content ->
                content.beginText()
                content.setFont(font, 22f)
                content.newLineAtOffset(40f, 550f)
                content.showText("Mixed Layout")
                content.endText()
                content.beginText()
                content.setFont(font, 10f)
                content.newLineAtOffset(40f, 510f)
                content.showText("Română și русский текст.")
                content.endText()
            }
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.CYAN)
            val image = LosslessFactory.createFromImage(document, bitmap)
            bitmap.recycle()
            PDPageContentStream(document, first, PDPageContentStream.AppendMode.APPEND, true).use {
                it.drawImage(image, 40f, 420f, 40f, 40f)
            }
            PDPageContentStream(document, second).use { content ->
                content.beginText()
                content.setFont(font, 10f)
                content.newLineAtOffset(40f, 300f)
                content.showText("Second page")
                content.endText()
            }
            FileOutputStream(source).use { document.save(it) }
        }
        val output = File(context.cacheDir, "mixed_layout.docx")
        val result = OfficeExportEngine.exportToWord(context, Uri.fromFile(source), Uri.fromFile(output))
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        ZipFile(output).use { zip ->
            val wordNamespace = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
            val document = readOpenXml(zip, "word/document.xml")
            val sizes = document.getElementsByTagNameNS(wordNamespace, "pgSz")
            assertEquals(2, sizes.length)
            assertEquals("8000", (sizes.item(0) as org.w3c.dom.Element).getAttributeNS(wordNamespace, "w"))
            assertEquals("12000", (sizes.item(0) as org.w3c.dom.Element).getAttributeNS(wordNamespace, "h"))
            assertEquals("14000", (sizes.item(1) as org.w3c.dom.Element).getAttributeNS(wordNamespace, "w"))
            assertEquals("8000", (sizes.item(1) as org.w3c.dom.Element).getAttributeNS(wordNamespace, "h"))
            val styles = document.getElementsByTagNameNS(wordNamespace, "pStyle")
            assertTrue((0 until styles.length).any {
                (styles.item(it) as org.w3c.dom.Element).getAttributeNS(wordNamespace, "val") == "Heading1"
            })
            val texts = document.getElementsByTagNameNS(wordNamespace, "t")
            assertTrue((0 until texts.length).any { texts.item(it).textContent.contains("Română și русский текст.") })
            assertEquals(1, document.getElementsByTagNameNS(wordNamespace, "drawing").length)
            assertNotNull(zip.getEntry("word/media/image_1.png"))
            val relationships = readOpenXml(zip, "word/_rels/document.xml.rels")
            assertEquals(1, relationships.getElementsByTagNameNS("http://schemas.openxmlformats.org/package/2006/relationships", "Relationship").let { nodes ->
                (0 until nodes.length).count { (nodes.item(it) as org.w3c.dom.Element).getAttribute("Target") == "media/image_1.png" }
            })
        }
    }

    @Test
    fun excelExportUsesSpatialColumnsSeparateSheetsAndSafeCells() = runBlocking {
        val source = File(context.cacheDir, "spatial_table.pdf")
        PDDocument().use { document ->
            val first = PDPage()
            val second = PDPage()
            document.addPage(first)
            document.addPage(second)
            PDPageContentStream(document, first).use { content ->
                fun row(y: Float, values: List<Pair<Float, String>>) {
                    for ((x, value) in values) {
                        content.beginText()
                        content.setFont(PDType1Font.HELVETICA, 10f)
                        content.newLineAtOffset(x, y)
                        content.showText(value)
                        content.endText()
                    }
                }
                row(700f, listOf(50f to "Name", 200f to "Quantity", 350f to "Unit price"))
                row(680f, listOf(50f to "Widget", 200f to "2", 350f to "3.5"))
                row(660f, listOf(50f to "Unsafe", 200f to "1", 350f to "=2+2"))
            }
            PDPageContentStream(document, second).use { content ->
                content.beginText()
                content.setFont(PDType1Font.HELVETICA, 10f)
                content.newLineAtOffset(50f, 700f)
                content.showText("Second")
                content.endText()
                content.beginText()
                content.setFont(PDType1Font.HELVETICA, 10f)
                content.newLineAtOffset(200f, 700f)
                content.showText("42")
                content.endText()
            }
            FileOutputStream(source).use { document.save(it) }
        }
        val output = File(context.cacheDir, "spatial_table.xlsx")
        val result = OfficeExportEngine.exportToExcel(context, Uri.fromFile(source), Uri.fromFile(output))
        assertTrue(result.exceptionOrNull()?.stackTraceToString(), result.isSuccess)
        ZipFile(output).use { zip ->
            assertNotNull(zip.getEntry("xl/worksheets/sheet1.xml"))
            assertNotNull(zip.getEntry("xl/worksheets/sheet2.xml"))
            val spreadsheetNamespace = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
            val workbook = readOpenXml(zip, "xl/workbook.xml")
            assertEquals(2, workbook.getElementsByTagNameNS(spreadsheetNamespace, "sheet").length)
            val first = cellsByReference(readOpenXml(zip, "xl/worksheets/sheet1.xml"))
            assertEquals("Name", first.getValue("A1").textContent)
            assertEquals("Quantity", first.getValue("B1").textContent)
            assertEquals("Unit price", first.getValue("C1").textContent)
            assertEquals("Widget", first.getValue("A2").textContent)
            assertEquals("2", first.getValue("B2").textContent)
            assertEquals("3.5", first.getValue("C2").textContent)
            assertEquals("n", first.getValue("C2").getAttribute("t"))
            assertEquals("'=2+2", first.getValue("C3").textContent)
            assertEquals("inlineStr", first.getValue("C3").getAttribute("t"))
            val second = cellsByReference(readOpenXml(zip, "xl/worksheets/sheet2.xml"))
            assertEquals("Second", second.getValue("A1").textContent)
            assertEquals("42", second.getValue("B1").textContent)
        }
    }

    private fun readOpenXml(zip: ZipFile, name: String): org.w3c.dom.Document {
        val bytes = zip.getInputStream(zip.getEntry(name) ?: throw AssertionError("Missing $name")).use { it.readBytes() }
        return javax.xml.parsers.DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(bytes.inputStream())
    }

    private fun cellsByReference(document: org.w3c.dom.Document): Map<String, org.w3c.dom.Element> {
        val cells = document.getElementsByTagNameNS("http://schemas.openxmlformats.org/spreadsheetml/2006/main", "c")
        return (0 until cells.length).associate { index ->
            val cell = cells.item(index) as org.w3c.dom.Element
            cell.getAttribute("r") to cell
        }
    }
}
