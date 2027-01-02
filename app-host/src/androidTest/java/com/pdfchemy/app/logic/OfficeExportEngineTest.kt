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
    fun hybridSlidesKeepSeparateImagesAndUseOneCompositeForUnsafeOverlays() = runBlocking<Unit> {
        val source = File.createTempFile("hybrid", ".pdf", context.cacheDir)
        val output = File.createTempFile("hybrid", ".pptx", context.cacheDir)
        try {
            PDDocument().use { doc ->
                val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                val picture = try {
                    bitmap.eraseColor(Color.BLUE)
                    LosslessFactory.createFromImage(doc, bitmap)
                } finally { bitmap.recycle() }
                for (index in 0..2) {
                    val page = PDPage(PDRectangle(640f, 360f)).also(doc::addPage)
                    PDPageContentStream(doc, page).use { cs ->
                        cs.drawImage(picture, 42f, 40f, 60f, 50f)
                        cs.drawImage(picture, 200f, 90f, 90f, 75f)
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 12f)
                        cs.newLineAtOffset(48f, if (index == 1) 60f else 284f)
                        cs.showText(if (index == 0) "Editable heading" else "Covered marker")
                        cs.endText()
                        if (index == 2) {
                            cs.addRect(32f, 260f, 220f, 58f)
                            cs.fill()
                        }
                    }
                }
                doc.save(source)
            }
            val original = source.readBytes()
            val report = OfficeExportEngine.exportToPowerPoint(context, Uri.fromFile(source), Uri.fromFile(output),
                editableText = true, includeGraphics = true).getOrThrow()
            assertEquals(3, report.pageCount)
            assertArrayEquals(original, source.readBytes())
            ZipFile(output).use { zip ->
                val first = readOpenXml(zip, "ppt/slides/slide1.xml")
                assertEquals(2, first.getElementsByTagNameNS("*", "pic").length)
                assertEquals("Editable heading", first.getElementsByTagNameNS("*", "t").item(0).textContent)
                assertEquals(1, first.getElementsByTagNameNS("*", "t").length)
                val offsets = first.getElementsByTagNameNS("*", "off")
                val sizes = first.getElementsByTagNameNS("*", "ext")
                for ((i, coords) in listOf(listOf(42, 270, 60, 50), listOf(200, 195, 90, 75)).withIndex()) {
                    val pos = offsets.item(i) as org.w3c.dom.Element
                    val size = sizes.item(i) as org.w3c.dom.Element
                    assertEquals(coords.map { it * 19050 }, listOf(pos.getAttribute("x").toInt(), pos.getAttribute("y").toInt(),
                        size.getAttribute("cx").toInt(), size.getAttribute("cy").toInt()))
                }
                assertEquals(1, zip.entries().asSequence().count { it.name.startsWith("ppt/media/image_") })
                for (i in 2..3) {
                    val slide = readOpenXml(zip, "ppt/slides/slide$i.xml")
                    assertEquals(1, slide.getElementsByTagNameNS("*", "pic").length)
                    assertEquals(0, slide.getElementsByTagNameNS("*", "t").length)
                    assertNotNull(zip.getEntry("ppt/media/image$i.jpeg"))
                }
            }
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("officeFixtureRun")?.let { run ->
                require(run.matches(Regex("[a-zA-Z0-9_-]+")))
                val dir = File(context.getExternalFilesDir(null), "office-fixtures/$run").apply { mkdirs() }
                source.copyTo(File(dir, "hybrid.pdf"))
                output.copyTo(File(dir, "hybrid.pptx"))
            }
        } finally { source.delete(); output.delete() }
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
            val extent = document.getElementsByTagNameNS(
                "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing", "extent"
            ).item(0) as org.w3c.dom.Element
            assertEquals("40 PDF points in EMU", "508000", extent.getAttribute("cx"))
            assertEquals("40 PDF points in EMU", "508000", extent.getAttribute("cy"))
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

    @Test
    fun separatedTablesUseIndependentColumnsAndRuledSpans() = runBlocking {
        val input = File.createTempFile("separate", ".pdf", context.cacheDir)
        val output = File.createTempFile("separate", ".xlsx", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                val page = PDPage().also(pdf::addPage)
                PDPageContentStream(pdf, page).use { cs ->
                    fun cell(s: String, x: Float, y: Float) {
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 10f)
                        cs.newLineAtOffset(x, y)
                        cs.showText(s)
                        cs.endText()
                    }
                    fun rule(x: Float, y: Float, x2: Float, y2: Float) {
                        cs.moveTo(x, y)
                        cs.lineTo(x2, y2)
                        cs.stroke()
                    }
                    for (y in listOf(740f, 700f, 660f, 580f)) rule(40f, y, 520f, y)
                    rule(200f, 620f, 520f, 620f)
                    for (x in listOf(40f, 200f, 520f)) rule(x, 580f, x, 740f)
                    rule(360f, 580f, 360f, 700f)
                    cell("ID", 48f, 715f)
                    cell("Readings", 240f, 715f)
                    cell("Series", 48f, 675f)
                    cell("Day", 208f, 675f)
                    cell("Value", 368f, 675f)
                    cell("00032", 48f, 635f)
                    cell("Mon", 208f, 635f)
                    cell("12.50", 368f, 635f)
                    cell("Tue", 208f, 595f)
                    cell("-0.75", 368f, 595f)
                    cell("ID", 82f, 465f)
                    cell("Status", 278f, 465f)
                    cell("9876543210123456", 82f, 445f)
                    cell("=10+2", 278f, 445f)
                }
                pdf.save(input)
            }
            val source = input.readBytes()
            val report = OfficeExportEngine.exportToExcel(context, Uri.fromFile(input), Uri.fromFile(output)).getOrThrow()
            assertArrayEquals(source, input.readBytes())
            assertEquals(14, report.itemsExtracted)
            ZipFile(output).use { zip ->
                val sheet = readOpenXml(zip, "xl/worksheets/sheet1.xml")
                val cells = cellsByReference(sheet)
                val merged = sheet.getElementsByTagNameNS("*", "mergeCell")
                assertEquals(setOf("B1:C1", "A3:A4"), (0 until merged.length).map {
                    (merged.item(it) as org.w3c.dom.Element).getAttribute("ref")
                }.toSet())
                assertEquals("00032", cells.getValue("A3").textContent)
                assertFalse(cells.containsKey("A4"))
                assertEquals("n", cells.getValue("C3").getAttribute("t"))
                assertEquals("12.50", cells.getValue("C3").textContent)
                assertEquals("-0.75", cells.getValue("C4").textContent)
                assertTrue(cells.keys.none { it.endsWith("5") })
                assertEquals("ID", cells.getValue("A6").textContent)
                assertEquals("Status", cells.getValue("B6").textContent)
                assertEquals("inlineStr", cells.getValue("A7").getAttribute("t"))
                assertEquals("9876543210123456", cells.getValue("A7").textContent)
                assertEquals("'=10+2", cells.getValue("B7").textContent)
                assertEquals(0, sheet.getElementsByTagNameNS("*", "f").length)
            }
            androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("officeFixtureRun")?.let { run ->
                require(run.matches(Regex("[a-zA-Z0-9_-]+")))
                val dir = File(context.getExternalFilesDir(null), "office-fixtures/$run").apply { mkdirs() }
                input.copyTo(File(dir, "regions.pdf"))
                output.copyTo(File(dir, "regions.xlsx"))
            }
            Unit
        } finally { input.delete(); output.delete() }
    }

    @Test
    fun imageOnlySheetDoesNotPublishAnEmptyWorkbook() = runBlocking {
        val input = File.createTempFile("scanonly", ".pdf", context.cacheDir)
        val output = File.createTempFile("scanonly", ".xlsx", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                val page = PDPage().also(pdf::addPage)
                val image = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888)
                image.eraseColor(Color.BLUE)
                try {
                    PDPageContentStream(pdf, page).use {
                        it.drawImage(LosslessFactory.createFromImage(pdf, image), 0f, 0f, 612f, 792f)
                    }
                } finally { image.recycle() }
                pdf.save(input)
            }
            val source = input.readBytes()
            assertTrue(OfficeExportEngine.exportToExcel(context, Uri.fromFile(input), Uri.fromFile(output)).isFailure)
            assertArrayEquals(source, input.readBytes())
            assertEquals(0L, output.length())
        } finally { input.delete(); output.delete() }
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
