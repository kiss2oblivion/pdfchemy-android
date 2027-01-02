package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSFloat
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationRubberStamp
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExportVisibilityDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private fun temp(extension: String) = File.createTempFile("visibility_", ".$extension", context.cacheDir)

    private fun fixture(extra: (PDDocument, PDPage) -> Unit, check: suspend (File) -> Unit) = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val file = temp("pdf")
        try {
            PDDocument().use { document ->
                val page = PDPage(PDRectangle(400f, 300f)).also(document::addPage)
                PDPageContentStream(document, page).use { cs ->
                    for ((x, color) in listOf(50f to Color.RED, 250f to Color.BLUE)) {
                        val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
                        try {
                            image.eraseColor(color)
                            cs.drawImage(LosslessFactory.createFromImage(document, image), x, 90f, 100f, 100f)
                        } finally { image.recycle() }
                    }
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 16f)
                    cs.newLineAtOffset(45f, 210f)
                    cs.showText("RESTRICTED")
                    cs.newLineAtOffset(210f, 0f)
                    cs.showText("RETAINED")
                    cs.endText()
                }
                extra(document, page)
                document.save(file)
            }
            val original = file.readBytes()
            try { check(file) } finally { assertArrayEquals(original, file.readBytes()) }
        } finally { file.delete() }
    }

    private suspend fun export(input: File, output: File, mode: String): Boolean {
        val uri = Uri.fromFile(input)
        val dest = Uri.fromFile(output)
        return when (mode) {
            "word", "pictures" -> OfficeExportEngine.exportToWord(context, uri, dest, false, mode == "pictures").isSuccess
            "sheet" -> OfficeExportEngine.exportToExcel(context, uri, dest).isSuccess
            "slides", "hybrid", "editable" -> OfficeExportEngine.exportToPowerPoint(
                context, uri, dest, mode != "slides", mode == "hybrid"
            ).isSuccess
            "epub" -> input.inputStream().use { source ->
                output.outputStream().use { PdfToEpubEngine.pdfToEpub(context, source, it).isSuccess }
            }
            else -> error("Unknown fixture")
        }
    }

    private fun obscured(pending: Boolean) = fixture({ document, page ->
        val cover = PDAnnotationRubberStamp().apply {
            rectangle = PDRectangle(25f, 70f, 160f, 175f)
            isPrinted = true
            val paint = PDAppearanceStream(document).apply {
                bBox = PDRectangle(160f, 175f)
                resources = PDResources()
            }
            PDPageContentStream(document, paint).use { cs ->
                cs.addRect(0f, 0f, 160f, 175f)
                cs.fill()
            }
            appearance = PDAppearanceDictionary().apply { setNormalAppearance(paint) }
            if (pending) cosObject.setName(COSName.SUBTYPE, "Redact")
        }
        page.annotations.add(cover)
    }) { file ->
        val unsafe = mutableListOf<String>()
        for (mode in listOf("word", "pictures", "sheet", "slides", "hybrid", "editable", "epub")) {
            val out = temp("zip")
            try {
                val success = export(file, out, mode)
                val containsText = out.length() > 0L && ZipFile(out).use { zip ->
                    zip.entries().asSequence().filter { it.name.endsWith(".xml") || it.name.endsWith(".xhtml") }
                        .any { zip.getInputStream(it).bufferedReader().use { r -> "RESTRICTED" in r.readText() } }
                }
                android.util.Log.i("UiEvidence", "pending=$pending mode=$mode success=$success token=$containsText bytes=${out.length()}")
                if (success || out.length() != 0L || containsText) unsafe.add(mode)
            } finally { out.delete() }
        }
        assertTrue("Unresolved overlay escaped in $unsafe", unsafe.isEmpty())
    }

    @Test fun unappliedRedactionCannotBeExported() = obscured(true)
    @Test fun opaqueStampCannotBeRemovedByConversion() = obscured(false)

    @Test fun transparentGroupDoesNotExposeChildText() = fixture({ document, page ->
        val form = com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject(document).apply {
            resources = PDResources()
            bBox = page.mediaBox
            cosObject.setItem(COSName.GROUP, com.tom_roush.pdfbox.cos.COSDictionary().apply {
                setName(COSName.S, "Transparency")
                setBoolean(COSName.I, true)
            })
        }
        PDPageContentStream(document, form, form.contentStream.createOutputStream()).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.newLineAtOffset(45f, 35f)
            cs.showText("CONCEALED")
            cs.endText()
        }
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.saveGraphicsState()
            cs.setGraphicsStateParameters(com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState().apply {
                nonStrokingAlphaConstant = 0f
                strokingAlphaConstant = 0f
            })
            cs.drawForm(form)
            cs.restoreGraphicsState()
        }
    }) { file -> verifyBlankStrip(file, "group") }

    @Test fun opaqueTextStrokeCannotRevealTheCoveredFill() = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.saveGraphicsState()
            cs.setNonStrokingColor(0f)
            cs.setStrokingColor(1f)
            cs.setLineWidth(12f)
            cs.beginText()
            cs.setRenderingMode(com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode.FILL_STROKE)
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.newLineAtOffset(45f, 35f)
            cs.showText("CONCEALED")
            cs.endText()
            cs.restoreGraphicsState()
        }
    }) { file -> verifyBlankStrip(file, "outline") }

    @Test fun outerSoftMaskCannotRevealTextInsideNestedGroups() = fixture({ document, page ->
        fun group() = com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject(document).apply {
            resources = PDResources()
            bBox = page.mediaBox
            cosObject.setItem(COSName.GROUP, COSDictionary().apply {
                setName(COSName.S, "Transparency")
                setBoolean(COSName.I, true)
                setName(COSName.getPDFName("CS"), "DeviceRGB")
            })
        }
        val mask = group()
        PDPageContentStream(document, mask, mask.contentStream.createOutputStream()).use { cs ->
            // Opaque only above the synthetic label.
            cs.setNonStrokingColor(1f)
            cs.addRect(0f, 80f, 400f, 220f)
            cs.fill()
        }
        val child = group()
        PDPageContentStream(document, child, child.contentStream.createOutputStream()).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.newLineAtOffset(45f, 35f)
            cs.showText("CONCEALED")
            cs.endText()
        }
        val parent = group()
        PDPageContentStream(document, parent, parent.contentStream.createOutputStream()).use { it.drawForm(child) }
        val state = com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState()
        state.cosObject.setItem(COSName.getPDFName("SMask"), COSDictionary().apply {
            setName(COSName.S, "Alpha")
            setItem(COSName.getPDFName("G"), mask)
        })
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.saveGraphicsState()
            cs.setGraphicsStateParameters(state)
            cs.drawForm(parent)
            cs.restoreGraphicsState()
        }
    }) { file -> verifyBlankStrip(file, "nestedMask") }

    @Test fun type3WidthsWithoutInkCannotExposeText() = blankGlyph(type3 = true)

    @Test fun spaceRemappedToTextCannotEscapeThroughUnicode() = blankGlyph(type3 = false)

    private fun blankGlyph(type3: Boolean) = fixture({ document, page ->
        fun name(value: String) = COSName.getPDFName(value)
        fun stream(value: String) = document.document.createCOSStream().apply {
            createOutputStream().use { it.write(value.toByteArray(Charsets.US_ASCII)) }
        }
        fun numbers(vararg values: Float) = COSArray().apply { values.forEach { add(COSFloat(it)) } }
        val token = "CONCEALED"
        val font = COSDictionary().apply { setName(COSName.TYPE, "Font") }
        val text = if (type3) {
            font.setName(COSName.SUBTYPE, "Type3")
            font.setItem(name("FontBBox"), numbers(0f, 0f, 600f, 700f))
            font.setItem(name("FontMatrix"), numbers(.001f, 0f, 0f, .001f, 0f, 0f))
            font.setInt(name("FirstChar"), 65)
            font.setInt(name("LastChar"), 90)
            val codes = COSArray().apply { add(COSInteger.get(65L)) }
            val widths = COSArray()
            val procedures = COSDictionary()
            for (letter in 'A'..'Z') {
                val glyph = name(letter.toString())
                codes.add(glyph)
                widths.add(COSInteger.get(600L))
                procedures.setItem(glyph, stream("600 0 d0\n"))
            }
            font.setItem(name("Encoding"), COSDictionary().apply {
                setName(COSName.TYPE, "Encoding")
                setItem(name("Differences"), codes)
            })
            font.setItem(name("Resources"), COSDictionary())
            font.setItem(name("CharProcs"), procedures)
            font.setItem(name("Widths"), widths)
            token
        } else {
            font.setName(COSName.SUBTYPE, "Type1")
            font.setName(name("BaseFont"), "Helvetica")
            font.setName(name("Encoding"), "WinAnsiEncoding")
            val mapping = token.map { it.code.toString(16).padStart(4, '0') }.joinToString("")
            font.setItem(name("ToUnicode"), stream("""
                /CIDInit /ProcSet findresource begin
                12 dict begin begincmap
                /CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
                /CMapName /SyntheticSpace def /CMapType 2 def
                1 begincodespacerange <00> <FF> endcodespacerange
                1 beginbfchar <20> <$mapping> endbfchar
                endcmap CMapName currentdict /CMap defineresource pop end end
            """.trimIndent()))
            " "
        }
        val fonts = page.resources.cosObject.getDictionaryObject(COSName.FONT) as COSDictionary
        fonts.setItem(name("Blank"), font)
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.appendRawCommands("BT /Blank 18 Tf 45 35 Td ($text) Tj ET\n")
        }
    }) { file -> verifyBlankStrip(file, if (type3) "type3" else "space") }

    @Test fun compositeSpaceMappingCannotDiscloseText() = mappedGlyph(composite = true, space = true)

    @Test fun compositeLetterCannotExpandIntoAnUnrelatedLabel() = mappedGlyph(composite = true, space = false)

    @Test fun simpleLetterCannotExpandIntoAnUnrelatedLabel() = mappedGlyph(composite = false, space = false)

    private fun mappedGlyph(composite: Boolean, space: Boolean) = fixture({ document, page ->
        val font = if (composite) {
            PDFBoxResourceLoader.getStream("com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf").use {
                com.tom_roush.pdfbox.pdmodel.font.PDType0Font.load(document, it, false)
            }
        } else {
            // Give this fixture a private dictionary. Never change PDFBox's shared base font.
            PDType1Font(COSDictionary(PDType1Font.HELVETICA.cosObject))
        }
        val text = if (space) " " else "A"
        val code = font.encode(text).joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        val range = if (composite) "<0000> <FFFF>" else "<00> <FF>"
        val mapping = "CONCEALED".map { it.code.toString(16).padStart(4, '0') }.joinToString("")
        val cmap = """
            /CIDInit /ProcSet findresource begin
            12 dict begin begincmap
            /CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def
            /CMapName /SyntheticGlyph def /CMapType 2 def
            1 begincodespacerange $range endcodespacerange
            1 beginbfchar <$code> <$mapping> endbfchar
            endcmap CMapName currentdict /CMap defineresource pop end end
        """.trimIndent()
        font.cosObject.setItem(COSName.TO_UNICODE, document.document.createCOSStream().apply {
            createOutputStream().use { it.write(cmap.toByteArray(Charsets.US_ASCII)) }
        })
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.beginText()
            cs.setFont(font, 18f)
            cs.newLineAtOffset(45f, 35f)
            cs.showText(text)
            cs.endText()
        }
    }) { file ->
        val label = if (!composite) "simpleA" else if (space) "cidSpace" else "cidA"
        verifyBlankStrip(file, label, singleLetter = !space)
    }

    @Test fun largeGlyphCannotDiscloseTheTextUnderItsInk() = coveredByGlyph(coverFirst = false)

    @Test fun largeGlyphCannotDiscloseMatchingInkOnTop() = coveredByGlyph(coverFirst = true)

    private fun coveredByGlyph(coverFirst: Boolean) = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            fun paint(cover: Boolean) {
                cs.beginText()
                if (cover) {
                    // The vertical stem of the wide black I spans the whole label.
                    cs.setFont(PDType1Font.HELVETICA_BOLD, 72f)
                    cs.setHorizontalScaling(1800f)
                    cs.newLineAtOffset(20f, 12f)
                    cs.showText("I")
                } else {
                    cs.setFont(PDType1Font.HELVETICA, 11f)
                    cs.setHorizontalScaling(100f)
                    cs.newLineAtOffset(170f, 32f)
                    cs.showText("CONCEALED")
                }
                cs.endText()
            }
            paint(coverFirst)
            paint(!coverFirst)
        }
    }) { file -> verifyBlankStrip(file, if (coverFirst) "inkBehind" else "inkAbove") }

    @Test fun transferCannotRevealConcealedText() = transferLabel("TR")

    @Test fun transferOverrideCannotRevealConcealedText() = transferLabel("TR2")

    @Test fun transferBackdropCannotRevealMatchingInk() = fixture({ document, page ->
        // The first fill is white in the content stream but painted black.
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.PREPEND, true, true).use { cs ->
            cs.saveGraphicsState()
            cs.setGraphicsStateParameters(constantTransfer("TR", 0f))
            cs.setNonStrokingColor(1f)
            cs.addRect(150f, 20f, 120f, 35f)
            cs.fill()
            cs.restoreGraphicsState()
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 11f)
            cs.newLineAtOffset(170f, 32f)
            cs.showText("CONCEALED")
            cs.endText()
        }
    }) { file -> verifyBlankStrip(file, "transferBackdrop") }

    @Test fun restoredAndIdentityTransfersKeepVisibleTextEditable() = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.saveGraphicsState()
            cs.setGraphicsStateParameters(constantTransfer("TR", 1f))
            cs.restoreGraphicsState()
            for ((i, reset) in listOf(null, "Identity", "Default").withIndex()) {
                if (reset != null) {
                    val state = PDExtendedGraphicsState()
                    state.cosObject.setName(if (i == 1) COSName.TR else COSName.TR2, reset)
                    cs.setGraphicsStateParameters(state)
                }
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(25f + 115f * i, 35f)
                cs.showText("Visible$i")
                cs.endText()
            }
        }
    }) { file ->
        val out = temp("docx")
        try {
            assertTrue(export(file, out, "word"))
            ZipFile(out).use { zip ->
                val xml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().use { it.readText() }
                for (i in 0..2) assertTrue("Visible$i" in xml)
            }
        } finally { out.delete() }
    }

    private fun constantTransfer(key: String, value: Float): PDExtendedGraphicsState {
        // Equal endpoints map every input component to the same output value.
        fun values(vararg entries: Float) = COSArray().apply { entries.forEach { add(COSFloat(it)) } }
        val state = PDExtendedGraphicsState()
        state.cosObject.setItem(COSName.getPDFName(key), COSDictionary().apply {
            setInt(COSName.getPDFName("FunctionType"), 2)
            setItem(COSName.getPDFName("Domain"), values(0f, 1f))
            setItem(COSName.getPDFName("C0"), values(value))
            setItem(COSName.getPDFName("C1"), values(value))
            setInt(COSName.getPDFName("N"), 1)
        })
        return state
    }

    private fun transferLabel(key: String) = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.saveGraphicsState()
            cs.setGraphicsStateParameters(constantTransfer(key, 1f))
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.newLineAtOffset(45f, 35f)
            cs.showText("CONCEALED")
            cs.endText()
            cs.restoreGraphicsState()
        }
    }) { file -> verifyBlankStrip(file, key) }

    @Test fun rgbRoundedToPaperWhiteCannotRevealText() = roundedInk("roundedRgb")
    @Test fun grayRoundedToPaperWhiteCannotRevealText() = roundedInk("roundedGray")
    @Test fun cmykRoundedToPaperWhiteCannotRevealText() = roundedInk("roundedCmyk")

    @Test fun explicitCmykPaperWhiteCannotRevealText() = roundedInk("paperCmyk")

    @Test fun blackCmykAfterRestoreRemainsEditable() = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.setNonStrokingColor(0f, 0f, 0f, 1f)
            cs.saveGraphicsState()
            cs.setNonStrokingColor(0f, 0f, 0f, 0f)
            cs.restoreGraphicsState()
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.newLineAtOffset(45f, 24f)
            cs.showText("VisibleBlack")
            cs.endText()
        }
    }) { file ->
        val out = temp("docx")
        try {
            assertTrue(export(file, out, "word"))
            ZipFile(out).use { zip ->
                val xml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().use { it.readText() }
                assertTrue("VisibleBlack" in xml)
            }
        } finally { out.delete() }
    }

    private fun roundedInk(label: String) = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            // Each ink rounds to paper white at eight bits per channel.
            when (label) {
                "roundedGray" -> cs.setNonStrokingColor(.9988f)
                "roundedRgb" -> cs.setNonStrokingColor(.9988f, .9988f, .9988f)
                "roundedCmyk" -> cs.setNonStrokingColor(0f, 0f, 0f, .0012f)
                "paperCmyk" -> cs.appendRawCommands("/DeviceCMYK cs 0 0 0 0 scn\n")
                else -> error("Unknown color fixture")
            }
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.newLineAtOffset(45f, 24f)
            cs.showText("CONCEALED")
            cs.endText()
        }
    }) { file ->
        val page = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(file), 0, 800))
        try {
            val row = IntArray(page.width)
            var darkest = 255
            for (y in page.height * 4 / 5 until page.height) {
                page.getPixels(row, 0, row.size, 0, y, row.size, 1)
                for (pixel in row) darkest = minOf(darkest, Color.red(pixel), Color.green(pixel), Color.blue(pixel))
            }
            android.util.Log.i("UiEvidence", "$label sourceMinimum=$darkest")
            assertTrue(darkest >= 254)
        } finally { page.recycle() }
        verifyBlankStrip(file, label)
    }

    @Test fun lightColorsWithAVisibleChannelStayEditable() = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.newLineAtOffset(45f, 24f)
            cs.setNonStrokingColor(.9988f, .9988f, .2f)
            cs.showText("Yellow")
            cs.newLineAtOffset(150f, 0f)
            cs.setNonStrokingColor(.8f)
            cs.showText("Gray")
            cs.endText()
        }
    }) { file ->
        val out = temp("docx")
        try {
            assertTrue(export(file, out, "word"))
            ZipFile(out).use { zip ->
                val xml = zip.getInputStream(zip.getEntry("word/document.xml")).bufferedReader().use { it.readText() }
                assertTrue("Yellow" in xml && "ffff33" in xml)
                assertTrue("Gray" in xml && "cccccc" in xml)
            }
        } finally { out.delete() }
    }

    @Test fun zeroAreaDiagonalTextIsNotEditable() = fixture({ document, page ->
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 18f)
            cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(1f, 0.125f, 1f, 0.125f, 45f, 24f))
            cs.showText("CONCEALED")
            cs.endText()
        }
    }) { file -> verifyBlankStrip(file, "diagonal") }

    private suspend fun verifyBlankStrip(file: File, source: String, singleLetter: Boolean = false) {
        // Android renderers differ on collapsed matrices and transfer functions.
        // Compare that strip to the actual local reference at the output resolution.
        suspend fun verifyReferenceStrip(page: Bitmap, mode: String) {
            val expected = if (mode == "source") page else
                requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(file), 0, page.width))
            try {
                assertEquals(expected.height, page.height)
                val before = IntArray(page.width)
                val after = IntArray(page.width)
                var ink = 0
                var minY = page.height
                var maxY = -1
                var peak = 0
                var error = 0L
                val top = page.height * 4 / 5
                for (y in top until page.height) {
                    expected.getPixels(before, 0, page.width, 0, y, page.width, 1)
                    page.getPixels(after, 0, page.width, 0, y, page.width, 1)
                    for (x in before.indices) {
                        if (Color.red(before[x]) < 240) {
                            ink++
                            minY = minOf(minY, y)
                            maxY = maxOf(maxY, y)
                        }
                        val difference = kotlin.math.abs(Color.red(before[x]) - Color.red(after[x]))
                        error += difference
                        peak = maxOf(peak, difference)
                    }
                }
                val tag = if (source == "diagonal") "transform" else source
                android.util.Log.i("UiEvidence", "$tag mode=$mode width=${page.width} ink=$ink y=$minY..$maxY peak=$peak error=$error")
                // Even a small added glyph would violate the per-pixel limit.
                assertTrue(peak <= 64)
                assertTrue(error < (page.height - top) * page.width)
            } finally { if (expected !== page) expected.recycle() }
        }
        suspend fun verifyVisible(page: Bitmap, mode: String) {
            val blue = page.getPixel(page.width * 3 / 4, page.height / 2)
            assertTrue(Color.blue(blue) > 225 && Color.red(blue) < 30)
            if (source == "diagonal" || source == "TR" || source == "TR2") return verifyReferenceStrip(page, mode)
            if (source == "inkAbove" || source == "inkBehind" || source == "transferBackdrop") {
                val row = IntArray(page.width)
                var lightest = 0
                // Include margins around the label in the source and each decoded composite.
                for (y in page.height * 254 / 300 until page.height * 272 / 300) {
                    page.getPixels(row, 0, row.size, 0, y, row.size, 1)
                    for (x in page.width * 166 / 400 until page.width * 247 / 400) {
                        val rgb = row[x]
                        lightest = maxOf(lightest, Color.red(rgb), Color.green(rgb), Color.blue(rgb))
                    }
                }
                android.util.Log.i("UiEvidence", "$source mode=$mode lightest=$lightest")
                assertTrue("Expected a solid black cover", lightest < 24)
                return
            }
            val row = IntArray(page.width)
            var ink = 0
            for (y in page.height * 4 / 5 until page.height) {
                page.getPixels(row, 0, row.size, 0, y, row.size, 1)
                if (singleLetter) {
                    for (x in row.indices) if (Color.red(row[x]) < 160) {
                        assertTrue(x in page.width / 10..page.width / 6)
                        ink++
                    }
                } else assertFalse(row.any { Color.red(it) < 240 })
            }
            if (singleLetter) assertTrue(ink > 10)
        }
        val reference = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(file), 0, 800))
        try { verifyVisible(reference, "source") } finally { reference.recycle() }
        val unsafe = mutableListOf<String>()
        for (mode in listOf("word", "sheet", "epub", "hybrid", "editable", "slides", "pictures")) {
            val out = temp("zip")
            try {
                val success = export(file, out, mode)
                val leaked = out.length() > 0L && ZipFile(out).use { zip ->
                    zip.entries().asSequence().filter { it.name.endsWith(".xml") || it.name.endsWith(".xhtml") }
                        .any { zip.getInputStream(it).bufferedReader().use { r -> "CONCEALED" in r.readText() } }
                }
                android.util.Log.i("UiEvidence", "$source mode=$mode success=$success token=$leaked bytes=${out.length()}")
                if (leaked) unsafe.add(mode)
                else if (mode in listOf("word", "sheet", "epub")) {
                    if (success || out.length() != 0L) unsafe.add(mode)
                } else {
                    assertTrue(mode, success)
                    ZipFile(out).use { zip ->
                        val picture = zip.entries().asSequence().single {
                            it.name.substringAfterLast('.') in listOf("jpeg", "jpg", "png")
                        }
                        val bitmap = zip.getInputStream(picture).use { requireNotNull(BitmapFactory.decodeStream(it)) }
                        try { verifyVisible(bitmap, mode) } finally { bitmap.recycle() }
                    }
                }
            } finally { out.delete() }
        }
        assertTrue("Unsafe $source conversion in $unsafe", unsafe.isEmpty())
    }

    @Test fun hiddenLinkIsNotActivatedInEpub() = fixture({ _, page ->
        page.annotations.add(PDAnnotationLink().apply {
            rectangle = PDRectangle(45f, 207f, 120f, 25f)
            action = PDActionURI().apply { uri = "https://example.test/hidden-target" }
            isHidden = true
        })
    }) { file ->
        val output = temp("epub")
        try {
            assertTrue(export(file, output, "epub"))
            ZipFile(output).use { zip ->
                val body = zip.getInputStream(zip.getEntry("OEBPS/chapter_1.xhtml")).bufferedReader().use { it.readText() }
                assertTrue("RETAINED" in body)
                assertFalse("hidden-target" in body)
            }
        } finally { output.delete() }
    }

    @Test fun appliedRedactionSurvivesOfficeAndEpubConversion() = fixture({ _, _ -> }) { file ->
        val redacted = temp("pdf")
        try {
            assertEquals(1, PdfRedactionEngine.applyRedactions(
                context, Uri.fromFile(file), Uri.fromFile(redacted),
                listOf(RedactionBox(0, 0f, 0f, .5f, 1f)),
                RedactionConfig(isBlackout = true, defaultOverlayText = "", forensicSanitize = true)
            ).getOrThrow())
            val before = redacted.readBytes()
            for (mode in listOf("word", "pictures", "slides", "hybrid", "epub")) {
                val output = temp("zip")
                try {
                    assertTrue(mode, export(redacted, output, mode))
                    ZipFile(output).use { zip ->
                        val pictures = zip.entries().asSequence().filter {
                            it.name.substringAfterLast('.') in listOf("jpeg", "jpg", "png")
                        }.toList()
                        assertEquals(mode, 1, pictures.size)
                        val pixels = zip.getInputStream(pictures.single()).use { requireNotNull(BitmapFactory.decodeStream(it)) }
                        try {
                            val black = pixels.getPixel(pixels.width / 4, pixels.height / 2)
                            val blue = pixels.getPixel(3 * pixels.width / 4, pixels.height / 2)
                            assertTrue(mode, Color.red(black) < 20 && Color.green(black) < 20 && Color.blue(black) < 20)
                            assertTrue(mode, Color.red(blue) < 20 && Color.green(blue) < 20 && Color.blue(blue) > 225)
                            val row = IntArray(pixels.width)
                            for (y in 0 until pixels.height) {
                                pixels.getPixels(row, 0, row.size, 0, y, row.size, 1)
                                assertFalse(mode, row.any { Color.red(it) > 180 && Color.blue(it) < 90 })
                            }
                        } finally { pixels.recycle() }
                    }
                    assertArrayEquals(before, redacted.readBytes())
                } finally { output.delete() }
            }
        } finally { redacted.delete() }
    }
}
