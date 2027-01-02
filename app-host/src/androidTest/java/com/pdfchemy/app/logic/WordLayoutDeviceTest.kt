package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.w3c.dom.Document
import org.w3c.dom.Element

// The two narrative columns share a first baseline and then have independent line spacing.
// A second pair aligns throughout but the left column continues after the right ends.
internal fun addUnevenReport(pdf: PDDocument) {
    val page = PDPage().also(pdf::addPage)
    PDPageContentStream(pdf, page).use { cs ->
        fun line(text: String, x: Float, y: Float, size: Float = 12f) {
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, size)
            cs.newLineAtOffset(x, y)
            cs.showText(text)
            cs.endText()
        }
        line("Survey results", 45f, 740f, 20f)
        line("North samples arrived before", 45f, 700f)
        line("East readings were repeated", 320f, 700f)
        line("the morning inspection and", 45f, 686f)
        line("after the second visit and", 320f, 682f)
        line("included the control group.", 45f, 672f)
        line("confirmed by the team.", 320f, 664f)
        line("Review notes for both sampling locations and the regional control group", 45f, 630f, 14f)
        line("South staff checked labels", 45f, 596f)
        line("West staff recorded two", 320f, 596f)
        line("with the supervisor and", 45f, 582f)
        line("independent measurements.", 320f, 582f)
        line("added a signed page to the", 45f, 568f)
        line("final report.", 45f, 554f)
        line("End of survey", 45f, 510f)
    }
}

@RunWith(AndroidJUnit4::class)
class WordLayoutDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun convert(
        name: String,
        build: (PDDocument) -> Unit,
        recognizeScans: Boolean = true,
        pageImages: Boolean = false,
        verify: (Document, ZipFile) -> Unit
    ) {
        PDFBoxResourceLoader.init(context)
        val input = File.createTempFile("word_layout", ".pdf", context.cacheDir)
        val output = File.createTempFile("word_layout", ".docx", context.cacheDir)
        try {
            PDDocument().use { pdf -> build(pdf); pdf.save(input) }
            runBlocking {
                val report = OfficeExportEngine.exportToWord(
                    context, Uri.fromFile(input), Uri.fromFile(output), recognizeScans, pageImages
                ).getOrThrow()
                if (pageImages) assertEquals(report.pageCount, report.itemsExtracted)
            }
            InstrumentationRegistry.getArguments().getString("wordFixtureRun")?.let { run ->
                require(run.matches(Regex("[a-zA-Z0-9_-]+")))
                val dir = File(context.getExternalFilesDir(null), "word-fixtures/$run").apply { mkdirs() }
                input.copyTo(File(dir, "$name.pdf"))
                output.copyTo(File(dir, "$name.docx"))
            }
            ZipFile(output).use { zip ->
                val xml = zip.getInputStream(zip.getEntry("word/document.xml")).use {
                    DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it)
                }
                verify(xml, zip)
            }
        } finally {
            input.delete()
            output.delete()
        }
    }

    private fun PDPageContentStream.label(text: String, x: Float, y: Float, font: PDType1Font = PDType1Font.HELVETICA, size: Float = 12f) {
        beginText()
        setFont(font, size)
        newLineAtOffset(x, y)
        showText(text)
        endText()
    }

    private fun PDDocument.image(color: Int) = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).let {
        it.eraseColor(color)
        try { LosslessFactory.createFromImage(this, it) } finally { it.recycle() }
    }

    private fun Document.elements(name: String) = getElementsByTagName(name).let { list ->
        List(list.length) { list.item(it) as Element }
    }

    @Test fun repeatedReportLinesBecomeRunningHeadersAndLivePageNumbers() {
        convert("report-margins", { pdf ->
            for (p in 1..3) {
                val page = PDPage(PDRectangle.LETTER).also(pdf::addPage)
                PDPageContentStream(pdf, page).use { cs ->
                    cs.setNonStrokingColor(0f, .25f, .5f)
                    cs.label("Study & follow-up", 54f, 767f, PDType1Font.HELVETICA_BOLD, 10f)
                    cs.setNonStrokingColor(0f, 0f, 0f)
                    cs.label("Section $p", 54f, 706f, PDType1Font.HELVETICA_BOLD, 16f)
                    cs.label("Synthetic report body for visit $p", 54f, 670f)
                    cs.label("Page $p of 3", 281f, 22f, size = 10f)
                }
            }
        }) { doc, zip ->
            val sections = doc.elements("w:sectPr")
            assertEquals(3, sections.size)
            val text = doc.elements("w:t").joinToString(" ") { it.textContent }
            for (p in 1..3) assertTrue("Synthetic report body for visit $p" in text)
            assertFalse("Study & follow-up" in text)
            assertFalse("Page " in text)
            fun part(name: String): Document = zip.getInputStream(requireNotNull(zip.getEntry(name))).use {
                DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(it)
            }
            val links = part("word/_rels/document.xml.rels").elements("Relationship")
                .associate { it.getAttribute("Id") to it.getAttribute("Target") }
            val types = part("[Content_Types].xml").elements("Override").associate {
                it.getAttribute("PartName") to it.getAttribute("ContentType")
            }
            for (kind in listOf("header", "footer")) {
                val targets = sections.map { section ->
                    val ref = section.getElementsByTagName("w:${kind}Reference")
                    assertEquals(1, ref.length)
                    val el = ref.item(0) as Element
                    assertEquals("default", el.getAttribute("w:type"))
                    links.getValue(el.getAttribute("r:id"))
                }
                val path = "word/" + targets.distinct().single()
                assertTrue(types.getValue("/$path").endsWith(".$kind+xml"))
                val part = part(path)
                if (kind == "header") {
                    assertEquals("Study & follow-up", part.elements("w:t").single().textContent)
                    assertEquals("004080", part.elements("w:color").single().getAttribute("w:val"))
                    assertEquals(1, part.elements("w:b").size)
                } else {
                    assertEquals(listOf("PAGE", "NUMPAGES"), part.elements("w:fldSimple").map {
                        it.getAttribute("w:instr").trim()
                    })
                    assertEquals("Page 1 of 3", part.elements("w:t").joinToString("") { it.textContent })
                }
            }
        }
    }

    @Test fun changingIdentifiersAndInteriorRepetitionsStayInTheBody() {
        convert("report-identifiers", { pdf ->
            for (p in 1..3) {
                val page = PDPage(PDRectangle.LETTER).also(pdf::addPage)
                PDPageContentStream(pdf, page).use { cs ->
                    cs.label("Record 00$p", 54f, 767f, size = 10f)
                    cs.label("Repeated interior label", 54f, 676f)
                    cs.label("Synthetic record $p", 54f, 640f)
                    cs.label("Page 0$p of 03", 281f, 22f, size = 10f)
                }
            }
        }) { doc, zip ->
            val text = doc.elements("w:t").map { it.textContent }
            for (p in 1..3) {
                assertTrue("Record 00$p" in text)
                assertTrue("Page 0$p of 03" in text)
            }
            assertEquals(3, text.count { it == "Repeated interior label" })
            assertTrue(doc.elements("w:fldSimple").isEmpty())
            assertFalse(zip.entries().asSequence().any {
                it.name.startsWith("word/header") || it.name.startsWith("word/footer")
            })
        }
    }

    @Test fun clinicalStatusColorsFollowRunsAndRestoreAfterForms() {
        convert("status-colors", { pdf ->
            val page = PDPage(PDRectangle(360f, 480f)).also(pdf::addPage)
            val note = PDFormXObject(pdf).apply {
                resources = PDResources()
                bBox = page.mediaBox
                cosObject.setItem(com.tom_roush.pdfbox.cos.COSName.GROUP, com.tom_roush.pdfbox.cos.COSDictionary().apply {
                    setName(com.tom_roush.pdfbox.cos.COSName.S, "Transparency")
                })
            }
            PDPageContentStream(pdf, note, note.contentStream.createOutputStream()).use { form ->
                form.setNonStrokingColor(0f, .5f, 0f)
                form.label("Stable", 45f, 320f)
            }
            PDPageContentStream(pdf, page).use { cs ->
                cs.setNonStrokingColor(0f, 0f, .8f)
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(45f, 400f)
                cs.showText("Result ")
                cs.setNonStrokingColor(.8f, 0f, 0f)
                cs.showText("High")
                cs.endText()
                cs.saveGraphicsState()
                cs.setNonStrokingColor(.4f)
                cs.label("Reference", 45f, 360f)
                cs.restoreGraphicsState()
                cs.drawForm(note)
                cs.label("Review", 45f, 280f)
            }
        }, recognizeScans = false) { doc, _ ->
            val colors = doc.elements("w:r").associate { run ->
                val color = run.getElementsByTagName("w:color").item(0) as? Element
                run.textContent.trim() to color?.getAttribute("w:val")
            }
            assertEquals("0000cc", colors["Result"])
            assertEquals("cc0000", colors["High"])
            assertEquals("666666", colors["Reference"])
            assertEquals("008000", colors["Stable"])
            assertEquals("cc0000", colors["Review"])
            assertTrue(doc.elements("w:drawing").isEmpty())
        }
    }

    @Test fun vectorChartsStayVisibleBetweenEditableParagraphsAndOnDrawingOnlyPages() {
        convert("charts", { pdf ->
            val page = PDPage(PDRectangle(360f, 480f)).also(pdf::addPage)
            PDPageContentStream(pdf, page).use { cs ->
                cs.label("Activity report", 50f, 430f)
                cs.saveGraphicsState()
                cs.addRect(44f, 212f, 220f, 145f)
                cs.clip()
                cs.setNonStrokingColor(0, 0, 255)
                cs.addRect(60f, 220f, 40f, 45f)
                cs.addRect(120f, 220f, 40f, 85f)
                cs.addRect(180f, 220f, 40f, 170f)
                cs.fill()
                cs.restoreGraphicsState()
                cs.setLineWidth(2f)
                cs.rule(45f, 215f, 245f, 215f)
                cs.stroke()
                cs.label("End of report", 50f, 155f)
            }
            val drawing = PDPage(PDRectangle(320f, 400f)).apply {
                cropBox = PDRectangle(30f, 40f, 200f, 300f)
                rotation = 90
            }.also(pdf::addPage)
            PDPageContentStream(pdf, drawing).use { cs ->
                cs.setNonStrokingColor(0, 0, 255)
                cs.moveTo(55f, 85f)
                cs.lineTo(180f, 85f)
                cs.curveTo(180f, 135f, 145f, 200f, 55f, 210f)
                cs.closePath()
                cs.fill()
            }
        }, recognizeScans = false) { doc, zip ->
            assertEquals(listOf("Activity report", "End of report"), doc.elements("w:t").map { it.textContent })
            assertEquals(2, doc.elements("wp:anchor").size)
            val charts = zip.entries().asSequence().filter { it.name.startsWith("word/media/") }.toList()
            assertEquals(2, charts.size)
            for (part in charts) {
                val bitmap = zip.getInputStream(part).use { requireNotNull(android.graphics.BitmapFactory.decodeStream(it)) }
                try {
                    var blue = 0
                    for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                        val color = bitmap.getPixel(x, y)
                        if (Color.alpha(color) > 200 && Color.blue(color) > 200 && Color.red(color) < 40) blue++
                    }
                    assertTrue("Chart missing from displayed region", blue > 4_000)
                } finally { bitmap.recycle() }
            }
        }
    }

    @Test fun consecutiveListsRemainEditableAndKeepLiteralIdentifiers() {
        convert("lists", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { cs ->
                cs.label("Visit plan", 55f, 732f, PDType1Font.HELVETICA_BOLD, 18f)
                cs.label("3. Confirm date", 55f, 692f)
                cs.label("4. Print report", 55f, 676f)
                cs.label("5. File copy", 55f, 660f)
                cs.label("\u2022 Review", 60f, 610f)
                cs.label("\u2022 Discuss", 60f, 594f)
                cs.label("1) Morning", 55f, 546f)
                cs.label("2) Evening", 55f, 530f)
                cs.label("01. Literal identifier", 55f, 490f)
                cs.label("02. Another identifier", 55f, 474f)
                cs.label("12. Single note", 55f, 435f)
                cs.label("3.25 litres", 55f, 400f)
            }
        }) { doc, zip ->
            val items = doc.elements("w:p").filter { it.getElementsByTagName("w:numPr").length == 1 }
            assertEquals(listOf("Confirm date", "Print report", "File copy", "Review", "Discuss",
                "Morning", "Evening"), items.map { it.textContent })
            val groups = doc.elements("w:numId").map { it.getAttribute("w:val") }
            assertEquals(listOf(3, 2, 2), groups.groupingBy { it }.eachCount().values.toList())
            assertTrue(doc.documentElement.textContent.contains("01. Literal identifier"))
            assertTrue(doc.documentElement.textContent.contains("02. Another identifier"))
            assertTrue(doc.documentElement.textContent.contains("12. Single note"))
            assertTrue(doc.documentElement.textContent.contains("3.25 litres"))
            val numbers = zip.getInputStream(requireNotNull(zip.getEntry("word/numbering.xml"))).use {
                DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it)
            }
            assertEquals(listOf("3", "1", "1"), numbers.elements("w:startOverride").map { it.getAttribute("w:val") })
            assertTrue(numbers.elements("w:lvlText").map { it.getAttribute("w:val") }.containsAll(listOf("%1.", "%1)", "\u2022")))
            for (file in listOf("[Content_Types].xml", "word/_rels/document.xml.rels")) {
                assertTrue(zip.getInputStream(zip.getEntry(file)).bufferedReader().use { "numbering.xml" in it.readText() })
            }
        }
    }

    @Test fun rtlTextUsesLogicalOrderAndRomanianRemainsLeftToRight() {
        convert("bidi", { pdf ->
            val page = PDPage().also(pdf::addPage)
            val font = PDFBoxResourceLoader.getStream("com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf").use {
                com.tom_roush.pdfbox.pdmodel.font.PDType0Font.load(pdf, it, true)
            }
            PDPageContentStream(pdf, page).use { cs ->
                // The PDF paints the Hebrew glyphs in visual order from left to right.
                cs.beginText()
                cs.setFont(font, 16f)
                cs.newLineAtOffset(460f, 680f)
                cs.showText("\u05dd\u05d5\u05dc\u05e9")
                cs.newLineAtOffset(-400f, -72f)
                cs.showText("Raport: \u0103 \u00e2 \u00ee \u0219 \u021b")
                cs.endText()
            }
        }) { doc, _ ->
            val paragraphs = doc.elements("w:p").filter { it.textContent.isNotBlank() }
            assertEquals(listOf("\u05e9\u05dc\u05d5\u05dd", "Raport: \u0103 \u00e2 \u00ee \u0219 \u021b"),
                paragraphs.map { it.textContent })
            val ind = paragraphs.first().getElementsByTagName("w:ind").item(0) as Element
            assertEquals(1617.0, ind.getAttribute("w:start").toDouble(), 2.0)
            assertEquals("start", (paragraphs.first().getElementsByTagName("w:jc").item(0) as Element).getAttribute("w:val"))
            for (tag in listOf("w:bidi", "w:rtl")) {
                assertEquals(1, paragraphs.first().getElementsByTagName(tag).length)
                assertEquals(0, paragraphs.last().getElementsByTagName(tag).length)
            }
        }
    }

    @Test fun pagePicturesKeepVectorMarksAndExcludeCoveredTextAndUnusedObjects() {
        convert("display", { pdf ->
            val page = PDPage(PDRectangle(320f, 450f)).also(pdf::addPage)
            page.resources = PDResources().apply { add(pdf.image(Color.RED)) }
            PDPageContentStream(pdf, page).use { cs ->
                cs.label("Covered example", 44f, 360f)
                cs.setNonStrokingColor(0, 0, 0)
                cs.addRect(30f, 350f, 200f, 40f)
                cs.fill()
                cs.label("Visible label", 50f, 290f)
                cs.setNonStrokingColor(0, 0, 255)
                cs.moveTo(50f, 50f)
                cs.lineTo(150f, 50f)
                cs.lineTo(50f, 150f)
                cs.closePath()
                cs.fill()
            }
            val landscape = PDPage(PDRectangle(400f, 500f)).apply {
                cropBox = PDRectangle(30f, 40f, 280f, 410f)
                rotation = 90
            }.also(pdf::addPage)
            PDPageContentStream(pdf, landscape).use { cs ->
                cs.setNonStrokingColor(0, 255, 0)
                cs.addRect(60f, 100f, 55f, 70f)
                cs.fill()
            }
            pdf.addPage(PDPage(PDRectangle(320f, 450f)))
        }, pageImages = true) { doc, zip ->
            assertTrue(doc.elements("w:t").isEmpty())
            assertEquals(3, doc.elements("wp:anchor").size)
            assertEquals(listOf("6400", "8200", "6400"), doc.elements("w:pgSz").map { it.getAttribute("w:w") })
            assertEquals(listOf("9000", "5600", "9000"), doc.elements("w:pgSz").map { it.getAttribute("w:h") })
            assertEquals(listOf("4064000", "5207000", "4064000"), doc.elements("wp:extent").map { it.getAttribute("cx") })
            assertTrue(doc.elements("wp:posOffset").all { it.textContent == "0" })
            val media = zip.entries().asSequence().filter { it.name.startsWith("word/media/") }.toList()
            assertEquals(3, media.size)
            var foundBlue = false
            var foundGreen = false
            var foundBlank = false
            for (file in media) {
                val image = zip.getInputStream(file).use { requireNotNull(android.graphics.BitmapFactory.decodeStream(it)) }
                try {
                    var ink = 0
                    for (y in 0 until image.height step 4) for (x in 0 until image.width step 4) {
                        val rgb = image.getPixel(x, y)
                        val r = Color.red(rgb)
                        val g = Color.green(rgb)
                        val b = Color.blue(rgb)
                        assertFalse("Unused red object", r > 230 && g < 30 && b < 30)
                        if (minOf(r, g, b) < 200) ink++
                    }
                    if (image.width > image.height) {
                        foundGreen = Color.green(image.getPixel(180, 110)) > 225 &&
                            Color.red(image.getPixel(180, 110)) < 30
                    } else if (ink == 0) {
                        foundBlank = true
                    } else {
                        val blue = image.getPixel(140, 760)
                        foundBlue = Color.blue(blue) > 225 && Color.red(blue) < 30
                        assertTrue(Color.red(image.getPixel(100, 160)) < 15)
                    }
                } finally { image.recycle() }
            }
            assertTrue(foundBlue && foundGreen && foundBlank)
            for (entry in zip.entries().asSequence().filter { it.name.endsWith(".xml") }) {
                val xml = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                assertFalse(xml.contains("Covered example"))
                assertFalse(xml.contains("Visible label"))
            }
        }
    }

    @Test fun repeatedDrawsKeepPhysicalSizeAndReadingOrderWithoutUnusedResources() {
        convert("placements", { pdf ->
            val page = PDPage().also(pdf::addPage)
            val logo = pdf.image(Color.BLUE)
            page.resources = PDResources().apply { add(pdf.image(Color.RED)) }
            PDPageContentStream(pdf, page).use {
                it.label("Before", 50f, 740f)
                it.drawImage(logo, 50f, 650f, 40f, 40f)
                it.label("Middle", 50f, 610f)
                it.drawImage(logo, 100f, 540f, 80f, 30f)
                it.label("After", 50f, 510f)
            }
        }) { doc, zip ->
            val drawings = doc.elements("wp:extent")
            assertEquals(listOf("508000", "1016000"), drawings.map { it.getAttribute("cx") })
            assertEquals(listOf("508000", "381000"), drawings.map { it.getAttribute("cy") })
            assertEquals(listOf("508000", "1016000"), doc.elements("a:ext").map { it.getAttribute("cx") })
            assertEquals(listOf("Before", "", "Middle", "", "After"), doc.elements("w:p").map { it.textContent })
            assertEquals(1, zip.entries().asSequence().count { it.name.startsWith("word/media/") })
            assertEquals(1, doc.elements("a:blip").map { it.getAttribute("r:embed") }.distinct().size)
            assertEquals(2, doc.elements("wp:docPr").map { it.getAttribute("id") }.distinct().size)
            assertEquals("1280", doc.elements("w:ind")[3].getAttribute("w:left"))
            assertTrue(doc.elements("w:spacing")[1].getAttribute("w:before").toInt() > 0)
        }
    }

    @Test fun rotatedPageRespectsRepeatedFormTransformsAndCrop() {
        convert("rotation", { pdf ->
            val page = PDPage().apply { rotation = 90 }.also(pdf::addPage)
            val form = PDFormXObject(pdf).apply { resources = PDResources(); bBox = PDRectangle(120f, 90f) }
            PDPageContentStream(pdf, form, form.contentStream.createOutputStream()).use {
                it.drawImage(pdf.image(Color.BLUE), 0f, 0f, 50f, 20f)
            }
            PDPageContentStream(pdf, page).use {
                it.label("Rotated", 30f, 750f)
                it.saveGraphicsState()
                it.transform(Matrix(2f, 0f, 0f, 2f, 70f, 100f))
                it.drawForm(form)
                it.restoreGraphicsState()
                it.transform(Matrix.getTranslateInstance(260f, 100f))
                it.drawForm(form)
                it.drawImage(pdf.image(Color.YELLOW), 600f, 20f, 30f, 30f)
            }
        }) { doc, _ ->
            val drawings = doc.elements("wp:extent")
            assertEquals(listOf("508000", "254000"), drawings.map { it.getAttribute("cx") })
            assertEquals(listOf("1270000", "635000"), drawings.map { it.getAttribute("cy") })
            assertEquals("landscape", doc.elements("w:pgSz").single().getAttribute("w:orient"))
        }
    }

    @Test fun editableTableRetainsHeadingLevelsAndFontFamilies() {
        convert("table", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                stream.label("Annual report", 50f, 740f, PDType1Font.TIMES_BOLD, 24f)
                stream.label("Sales", 50f, 700f, PDType1Font.TIMES_BOLD_ITALIC, 17f)
                listOf(listOf("Item", "Units", "Cost"), listOf("Paper", "12", "24.50"), listOf("Ink", "3", "7.20")).forEachIndexed { row, cells ->
                    cells.forEachIndexed { col, value ->
                        stream.label(value, 50f + 150f * col, 640f - 22f * row, PDType1Font.COURIER)
                    }
                }
                stream.label("These are the final totals.", 50f, 540f)
            }
        }) { doc, _ ->
            assertEquals(1, doc.elements("w:tbl").size)
            assertEquals(3, doc.elements("w:tr").size)
            assertEquals(listOf("Item", "Units", "Cost", "Paper", "12", "24.50", "Ink", "3", "7.20"), doc.elements("w:tc").map { it.textContent })
            assertEquals(listOf("Heading1", "Heading2"), doc.elements("w:pStyle").map { it.getAttribute("w:val") })
            val families = doc.elements("w:rFonts").map { it.getAttribute("w:ascii") }
            assertTrue("Times family missing: $families", "Times New Roman" in families)
            assertTrue("Courier family missing: $families", "Courier New" in families)
            assertTrue(doc.documentElement.textContent.endsWith("These are the final totals."))
        }
    }

    @Test fun changingBaselinesAndUnequalLengthsStayInTheCorrectColumns() {
        convert("uneven", ::addUnevenReport) { doc, _ ->
            val cells = doc.elements("w:tc").map { it.textContent }
            assertEquals(4, cells.size)
            val markers = listOf("North" to "control group.", "East" to "the team.",
                "South" to "final report.", "West" to "measurements.")
            markers.forEachIndexed { index, (first, last) ->
                assertTrue(cells[index].startsWith(first))
                assertTrue(cells[index].endsWith(last))
            }
            val tables = doc.elements("w:tbl")
            assertEquals(2, tables.size)
            assertTrue(tables[0].nextSibling.textContent.startsWith("Review notes"))
            assertEquals("End of survey", tables[1].nextSibling.textContent)
            val heights = doc.elements("w:trHeight")
            assertEquals(listOf("1020", "1140"), heights.map { it.getAttribute("w:val") })
            assertTrue(heights.all { it.getAttribute("w:hRule") == "atLeast" })
            assertEquals(0, doc.elements("w:tblBorders").size)
            assertEquals(0, doc.elements("w:drawing").size)
        }
    }

    @Test fun longMeasurementNamesStayPairedWithTheirValues() {
        val pairs = listOf("Observed temperature" to "18.5", "Estimated air pressure" to "1012",
            "Total minutes elapsed" to "35", "Reading identifier" to "00042")
        convert("measurements", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                pairs.forEachIndexed { index, (label, value) ->
                    val y = 700f - index * 18f
                    stream.label(label, 45f, y)
                    stream.label(value, 340f, y)
                }
            }
        }) { doc, _ ->
            assertEquals(pairs.size, doc.elements("w:tr").size)
            assertEquals(pairs.flatMap { listOf(it.first, it.second) }, doc.elements("w:tc").map { it.textContent })
        }
    }

    @Test fun twoColumnProseReadsDownEachColumnBeforeContinuingAcross() {
        convert("columns", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                stream.label("A shared heading", 45f, 735f, PDType1Font.HELVETICA_BOLD, 20f)
                stream.label("Left column starts with this", 45f, 680f)
                stream.label("Right column starts here", 320f, 680f)
                stream.label("sentence and finishes here.", 45f, 666f)
                stream.label("and ends in the second column.", 320f, 666f)
                stream.label("Closing note", 45f, 580f)
            }
        }) { doc, _ ->
            val text = doc.documentElement.textContent
            assertTrue(text, text.contains("Left column starts with this sentence and finishes here."))
            assertTrue(text, text.contains("Right column starts here and ends in the second column."))
            assertTrue(text.indexOf("finishes here") < text.indexOf("Right column"))
            assertTrue(text.endsWith("Closing note"))
        }
    }

    @Test fun clippedImageDoesNotEmbedPixelsOutsideItsVisibleRectangle() {
        convert("clipped", { pdf ->
            val page = PDPage().also(pdf::addPage)
            val bitmap = Bitmap.createBitmap(100, 40, Bitmap.Config.ARGB_8888)
            val image = try {
                bitmap.eraseColor(Color.BLUE)
                Canvas(bitmap).drawRect(50f, 0f, 100f, 40f, Paint().apply { color = Color.RED })
                LosslessFactory.createFromImage(pdf, bitmap)
            } finally { bitmap.recycle() }
            PDPageContentStream(pdf, page).use {
                it.saveGraphicsState()
                it.addRect(80f, 480f, 50f, 40f)
                it.clip()
                it.drawImage(image, 80f, 480f, 100f, 40f)
                it.restoreGraphicsState()
            }
        }) { doc, zip ->
            assertEquals("635000", doc.elements("wp:extent").single().getAttribute("cx"))
            val media = zip.entries().asSequence().single { it.name.startsWith("word/media/") }
            val bitmap = zip.getInputStream(media).use { android.graphics.BitmapFactory.decodeStream(it) }
            try {
                val sampled = bitmap.getPixel(bitmap.width * 3 / 4, bitmap.height / 2)
                assertTrue(Color.blue(sampled) > 240 && Color.red(sampled) < 10)
            } finally { bitmap.recycle() }
        }
    }

    @Test fun disabledOcrPreservesTheOriginalScan() {
        convert("scan-off", { pdf -> addScan(pdf) }, recognizeScans = false) { doc, zip ->
            assertEquals(1, doc.elements("w:drawing").size)
            assertTrue(doc.elements("w:t").isEmpty())
            assertEquals(1, zip.entries().asSequence().count { it.name.startsWith("word/media/") })
        }
    }

    @Test fun unrecognizedScanStaysVisibleAndBlankPageSurvives() {
        convert("scan-empty", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use {
                it.drawImage(pdf.image(Color.WHITE), 0f, 0f, 612f, 792f)
            }
            pdf.addPage(PDPage())
        }) { doc, _ ->
            assertEquals(1, doc.elements("w:drawing").size)
            assertEquals(2, doc.elements("w:sectPr").size)
        }
    }

    @Test fun staggeredColumnsDoNotAlternateAndSparseRowsKeepAnEmptyCell() {
        convert("staggered", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                stream.label("First column with a line", 45f, 720f)
                stream.label("the left side continues.", 45f, 706f)
                stream.label("Second column starts here", 320f, 714f)
                stream.label("the right side continues.", 320f, 700f)
                stream.label("Part", 45f, 600f)
                stream.label("Qty", 190f, 600f)
                stream.label("Price", 290f, 600f)
                stream.label("Ink", 45f, 577f)
                stream.label("3.25", 290f, 577f)
                stream.label("Paper", 45f, 554f)
                stream.label("5", 190f, 554f)
                stream.label("6.75", 290f, 554f)
            }
        }) { doc, _ ->
            val text = doc.documentElement.textContent
            assertTrue(text, text.indexOf("left side") < text.indexOf("Second column"))
            assertTrue(text, text.indexOf("right side") < text.indexOf("Part"))
            val tables = doc.elements("w:tbl")
            assertEquals(2, tables.size)
            assertEquals("Word merges adjacent tables without a paragraph", "w:p", tables[0].nextSibling.nodeName)
            // The first table carries the two columns, the second is the sparse data grid.
            fun heights(table: Element): List<String> {
                val nodes = table.getElementsByTagName("w:trHeight")
                return List(nodes.length) { (nodes.item(it) as Element).getAttribute("w:val") }
            }
            assertEquals(listOf("460", "460"), heights(tables[1]))
            assertEquals(listOf("700"), heights(tables[0]))
            // Desktop Word ignores a per-cell top margin for this offset.
            val spacing = tables[0].getElementsByTagName("w:spacing")
            assertEquals(listOf("0", "120"), List(spacing.length) {
                (spacing.item(it) as Element).getAttribute("w:before")
            })
            assertEquals(0, tables[0].getElementsByTagName("w:tcMar").length)
            val cells = doc.elements("w:tc").takeLast(9).map { it.textContent }
            assertEquals(listOf("Part", "Qty", "Price", "Ink", "", "3.25", "Paper", "5", "6.75"), cells)
        }
    }

    @Test fun invoiceKeepsRightAlignedAmountsAndTrailingSparseRow() {
        convert("invoice", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                fun amount(value: String, edge: Float, y: Float) {
                    val font = PDType1Font.HELVETICA
                    stream.label(value, edge - font.getStringWidth(value) * .012f, y, font)
                }
                stream.label("Service", 50f, 740f)
                amount("Quantity", 310f, 740f)
                amount("Amount", 500f, 740f)
                stream.label("Hosting", 50f, 716f)
                amount("9", 310f, 716f)
                amount("8.50", 500f, 716f)
                stream.label("Storage", 50f, 692f)
                amount("12000", 310f, 692f)
                amount("12,345.00", 500f, 692f)
                stream.label("Total", 50f, 668f)
                amount("12,353.50", 500f, 668f)
                stream.label("Payment due on receipt.", 50f, 644f)
            }
        }) { doc, _ ->
            assertEquals(1, doc.elements("w:tbl").size)
            assertEquals(4, doc.elements("w:tr").size)
            assertEquals(listOf("Service", "Quantity", "Amount", "Hosting", "9", "8.50",
                "Storage", "12000", "12,345.00", "Total", "", "12,353.50"),
                doc.elements("w:tc").map { it.textContent })
            assertEquals(7, doc.elements("w:jc").count { it.getAttribute("w:val") == "right" })
            assertTrue(doc.documentElement.textContent.endsWith("Payment due on receipt."))
        }
    }

    @Test fun wrappedDescriptionStaysInItsCell() {
        convert("wrapped", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                stream.label("Description", 45f, 735f)
                stream.label("Units", 310f, 735f)
                stream.label("Price", 440f, 735f)
                stream.label("Long description for", 45f, 710f)
                stream.label("monthly maintenance", 45f, 696f)
                stream.label("2", 310f, 710f)
                stream.label("500.00", 440f, 710f)
                stream.label("Support", 45f, 670f)
                stream.label("1", 310f, 670f)
                stream.label("10.00", 440f, 670f)
            }
        }) { doc, _ ->
            assertEquals(3, doc.elements("w:tr").size)
            assertEquals(listOf("Description", "Units", "Price", "Long description for monthly maintenance",
                "2", "500.00", "Support", "1", "10.00"), doc.elements("w:tc").map { it.textContent })
        }
    }

    @Test fun parallelImagesKeepPagePositionsWithoutPushingTextDown() {
        convert("parallel", { pdf ->
            val page = PDPage().also(pdf::addPage)
            val logo = pdf.image(Color.BLUE)
            PDPageContentStream(pdf, page).use {
                it.drawImage(logo, 45f, 652f, 110f, 80f)
                it.drawImage(logo, 365f, 652f, 110f, 80f)
                it.label("Between", 210f, 685f)
                it.label("Below both images", 45f, 620f)
            }
        }) { doc, zip ->
            assertEquals(2, doc.elements("wp:anchor").size)
            assertEquals(listOf("571500", "762000", "4635500", "762000"),
                doc.elements("wp:posOffset").map { it.textContent })
            assertEquals(1, zip.entries().asSequence().count { it.name.startsWith("word/media/") })
            assertEquals(listOf("Between", "Below both images"), doc.elements("w:t").map { it.textContent })
        }
    }

    @Test fun scanRetainsArtworkWithoutDuplicatingRecognizedText() {
        convert("illustrated", { pdf -> addScan(pdf, artwork = true) }) { doc, zip ->
            assertEquals(1, Regex("PROJECT REPORT", RegexOption.IGNORE_CASE).findAll(doc.documentElement.textContent).count())
            assertEquals("1", doc.elements("wp:anchor").single().getAttribute("behindDoc"))
            val entry = zip.entries().asSequence().single { it.name.startsWith("word/media/") }
            val image = zip.getInputStream(entry).use { android.graphics.BitmapFactory.decodeStream(it) }
            try {
                val blue = image.getPixel(image.width / 2, image.height * 3 / 4)
                assertTrue(Color.blue(blue) > 220 && Color.red(blue) < 30)
                for (y in image.height / 3..image.height / 2 step 2) {
                    for (x in 0 until image.width step 2) {
                        assertTrue("Source lettering left behind", Color.red(image.getPixel(x, y)) > 220)
                    }
                }
            } finally { image.recycle() }
        }
    }

    private fun addColoredScan(pdf: PDDocument, stripe: Boolean = false) {
        val page = PDPage(PDRectangle(600f, 400f)).also(pdf::addPage)
        val bitmap = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.rgb(248, 226, 182))
                if (stripe) drawRect(40f, 343f, 1150f, 348f, Paint().apply { color = Color.rgb(235, 82, 88) })
                drawText("PROJECT REPORT", 100f, 380f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = 100f
                    typeface = Typeface.DEFAULT_BOLD
                    color = Color.rgb(18, 54, 105)
                })
            }
            PDPageContentStream(pdf, page).use {
                it.drawImage(LosslessFactory.createFromImage(pdf, bitmap), 0f, 0f, 600f, 400f)
            }
        } finally { bitmap.recycle() }
    }

    private fun ZipFile.checkBackground(check: (Bitmap) -> Unit) {
        val entry = entries().asSequence().single { it.name.startsWith("word/media/") }
        val bitmap = getInputStream(entry).use { android.graphics.BitmapFactory.decodeStream(it) }
        try { check(bitmap) } finally { bitmap.recycle() }
    }

    @Test fun coloredScanKeepsPaperWithoutWhiteWordBoxes() {
        convert("paper", { addColoredScan(it) }) { doc, zip ->
            assertTrue(doc.documentElement.textContent.contains("PROJECT REPORT", ignoreCase = true))
            zip.checkBackground { image ->
                val paper = image.getPixel(10, 10)
                var defects = 0
                var samples = 0
                for (y in image.height * 37 / 100..image.height * 49 / 100) {
                    for (x in image.width / 12..image.width * 4 / 5) {
                        val color = image.getPixel(x, y)
                        if (kotlin.math.abs(Color.blue(color) - Color.blue(paper)) > 18 ||
                            kotlin.math.abs(Color.red(color) - Color.red(paper)) > 18) defects++
                        samples++
                    }
                }
                assertTrue("Background changed in $defects of $samples pixels", defects * 100 < samples)
            }
        }
    }

    @Test fun coloredRuleThroughScannedLettersSurvivesRecognition() {
        convert("stripe", { addColoredScan(it, stripe = true) }) { doc, zip ->
            assertTrue(doc.documentElement.textContent.contains("PROJECT REPORT", ignoreCase = true))
            zip.checkBackground { image ->
                val stripe = (image.height * 42 / 100..image.height * 44 / 100).maxOf { y ->
                    (image.width / 10 until image.width * 3 / 4).count { x ->
                        val color = image.getPixel(x, y)
                        Color.red(color) > 190 && Color.green(color) < 150
                    }
                }
                assertTrue("Line under lettering was erased: $stripe", stripe > image.width * .42f)
            }
        }
    }

    @Test fun scanHeadingUsesEstimatedInkSizeAndBoldFace() {
        convert("type", { addColoredScan(it) }) { doc, _ ->
            assertTrue(doc.documentElement.textContent.contains("PROJECT REPORT", ignoreCase = true))
            assertTrue(doc.elements("w:b").isNotEmpty())
            assertEquals("Arial", doc.elements("w:rFonts").first().getAttribute("w:ascii"))
            val rgb = Color.parseColor("#" + doc.elements("w:color").first().getAttribute("w:val"))
            assertTrue(Color.red(rgb) < 40 && Color.blue(rgb) in 85..125)
            assertTrue(doc.elements("w:sz").first().getAttribute("w:val").toInt() in 90..110)
        }
    }

    private fun PDPageContentStream.rule(x: Float, y: Float, endX: Float, endY: Float) {
        moveTo(x, y)
        lineTo(endX, endY)
    }

    @Test fun ruledGridKeepsMergedHeadingsAndGroups() {
        convert("merged", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                stream.label("Regional sales", 52f, 746f)
                stream.addRect(50f, 560f, 480f, 160f)
                stream.rule(210f, 560f, 210f, 720f)
                stream.rule(370f, 560f, 370f, 680f)
                stream.rule(50f, 680f, 530f, 680f)
                stream.rule(50f, 640f, 530f, 640f)
                stream.rule(210f, 600f, 530f, 600f)
                stream.stroke()
                stream.label("Region", 62f, 695f)
                stream.label("Quarterly results", 318f, 695f)
                stream.label("Area", 62f, 655f)
                stream.label("Spring", 222f, 655f)
                stream.label("Summer", 382f, 655f)
                stream.label("North", 62f, 593f)
                stream.label("10", 222f, 615f)
                stream.label("40", 382f, 615f)
                stream.label("20", 222f, 575f)
                stream.label("50", 382f, 575f)
                stream.label("End of report", 50f, 530f)
            }
        }) { doc, _ ->
            assertEquals(1, doc.elements("w:tbl").size)
            assertEquals(4, doc.elements("w:tr").size)
            assertEquals("2", doc.elements("w:gridSpan").single().getAttribute("w:val"))
            val cells = doc.elements("w:tc")
            val indent = cells.first().getElementsByTagName("w:ind").item(0) as Element
            assertEquals("240", indent.getAttribute("w:left"))
            val alignment = cells[1].getElementsByTagName("w:jc").item(0) as Element
            assertEquals("center", alignment.getAttribute("w:val"))
            assertEquals(listOf("restart", "continue"), doc.elements("w:vMerge").map { it.getAttribute("w:val") })
            assertEquals(listOf("Region", "Quarterly results", "Area", "Spring", "Summer",
                "North", "10", "40", "", "20", "50"), doc.elements("w:tc").map { it.textContent })
            assertEquals(listOf("3200", "3200", "3200"), doc.elements("w:gridCol").map { it.getAttribute("w:w") })
            assertTrue(doc.documentElement.textContent.startsWith("Regional sales"))
            assertTrue(doc.documentElement.textContent.endsWith("End of report"))
        }
    }

    @Test fun filledRulesRetainBlankRowsAndColumns() {
        convert("blank-grid", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                for (x in listOf(50f, 210f, 370f, 530f)) stream.addRect(x, 560f, 1f, 160f)
                for (y in listOf(560f, 600f, 640f, 680f, 720f)) stream.addRect(50f, y, 480f, 1f)
                stream.fill()
                stream.label("Item", 60f, 695f)
                stream.label("Value", 380f, 695f)
                stream.label("One", 60f, 655f)
                stream.label("3", 380f, 655f)
                stream.label("Two", 60f, 575f)
                stream.label("6", 380f, 575f)
            }
        }) { doc, _ ->
            assertEquals(4, doc.elements("w:tr").size)
            assertEquals(listOf("Item", "", "Value", "One", "", "3", "", "", "", "Two", "", "6"),
                doc.elements("w:tc").map { it.textContent })
            assertTrue(doc.elements("w:gridSpan").isEmpty())
            assertTrue(doc.elements("w:vMerge").isEmpty())
        }
    }

    @Test fun decorativeFrameAndUnpaintedRulesDoNotCreateATable() {
        convert("frame", { pdf ->
            val page = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, page).use { stream ->
                stream.addRect(50f, 560f, 480f, 160f)
                stream.stroke()
                stream.label("This is an ordinary paragraph.", 60f, 690f)
                stream.label("The second paragraph is here.", 320f, 610f)
                stream.rule(290f, 560f, 290f, 720f)
                stream.rule(50f, 640f, 530f, 640f)
                stream.clip()
            }
        }) { doc, _ ->
            assertTrue(doc.elements("w:tbl").isEmpty())
            assertEquals(2, doc.elements("w:t").size)
        }
    }

    private fun addScan(pdf: PDDocument, artwork: Boolean = false) {
        val scan = PDPage(PDRectangle(600f, 400f)).also(pdf::addPage)
        val bitmap = Bitmap.createBitmap(1200, 800, Bitmap.Config.ARGB_8888)
        try {
            Canvas(bitmap).apply {
                drawColor(Color.WHITE)
                if (artwork) drawRect(300f, 540f, 900f, 670f, Paint().apply { color = Color.BLUE })
                drawText("PROJECT REPORT", 60f, 380f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    textSize = 100f
                    typeface = Typeface.DEFAULT_BOLD
                    color = Color.BLACK
                })
            }
            PDPageContentStream(pdf, scan).use {
                it.drawImage(LosslessFactory.createFromImage(pdf, bitmap), 0f, 0f, 600f, 400f)
            }
        } finally { bitmap.recycle() }
    }

    @Test fun scansProduceEditableTextAndNativePagesAreNotDuplicated() {
        convert("scan", { pdf ->
            val native = PDPage().also(pdf::addPage)
            PDPageContentStream(pdf, native).use { it.label("Digital only", 40f, 700f) }
            addScan(pdf)
        }) { doc, _ ->
            val text = doc.elements("w:t").joinToString(" ") { it.textContent }
            assertEquals(1, Regex("Digital only").findAll(text).count())
            assertTrue("No editable scan text: $text", text.contains("PROJECT REPORT", ignoreCase = true))
            assertEquals(2, doc.elements("w:sectPr").size)
        }
    }
}
