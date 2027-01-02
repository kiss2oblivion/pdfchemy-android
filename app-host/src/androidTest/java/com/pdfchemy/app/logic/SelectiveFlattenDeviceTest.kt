package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationRubberStamp
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDAcroForm
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDTextField
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class SelectiveFlattenDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun fixture(file: File, withAppearance: Boolean) {
        PDFBoxResourceLoader.init(context)
        PDDocument().use { pdf ->
            val page = PDPage(PDRectangle(10f, 20f, 400f, 500f)).also(pdf::addPage)
            page.cropBox = PDRectangle(25f, 40f, 360f, 420f)
            page.rotation = 90
            PDPageContentStream(pdf, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(70f, 360f)
                cs.showText("Selectable body")
                cs.endText()
                cs.addRect(80f, 120f, 80f, 20f)
                cs.fill()
            }
            val form = PDAcroForm(pdf)
            pdf.documentCatalog.acroForm = form
            form.defaultResources = PDResources().apply {
                put(COSName.getPDFName("Helv"), PDType1Font.HELVETICA)
            }
            form.defaultAppearance = "/Helv 12 Tf 0 g"
            val field = PDTextField(form)
            field.partialName = "Sample"
            form.fields.add(field)
            val widget = field.widgets.single()
            widget.rectangle = PDRectangle(80f, 170f, 120f, 25f)
            widget.page = page
            widget.isPrinted = true
            page.annotations.add(widget)
            field.value = "Editable"
            val stamp = PDAnnotationRubberStamp()
            stamp.rectangle = PDRectangle(80f, 250f, 100f, 50f)
            stamp.isPrinted = true
            stamp.page = page
            if (withAppearance) {
                val appearance = PDAppearanceStream(pdf)
                appearance.bBox = PDRectangle(5f, 10f, 20f, 10f)
                appearance.resources = PDResources()
                PDPageContentStream(pdf, appearance).use { cs ->
                    cs.setNonStrokingColor(1f, 0f, 0f)
                    cs.addRect(5f, 10f, 20f, 10f)
                    cs.fill()
                }
                stamp.appearance = PDAppearanceDictionary().apply { setNormalAppearance(appearance) }
            }
            page.annotations.add(stamp)
            pdf.save(file)
        }
    }

    // PDFTextStripper can break a rotated line into single-character lines.
    // Read the same unrotated coordinate system for the original and the output
    // on test-owned in-memory documents. Rotation itself is asserted separately.
    private fun bodyText(pdf: PDDocument): String {
        val page = pdf.getPage(0)
        val rotation = page.rotation
        return try {
            page.rotation = 0
            PDFTextStripper().getText(pdf)
        } finally { page.rotation = rotation }
    }

    private fun exercise(forms: Boolean, annotations: Boolean, withAppearance: Boolean = true) = runBlocking<Unit> {
        val source = File.createTempFile("flatten_before_", ".pdf", context.cacheDir)
        val output = File.createTempFile("flatten_after_", ".pdf", context.cacheDir)
        try {
            fixture(source, withAppearance)
            val original = source.readBytes()
            val originalBody = PDDocument.load(original).use { before ->
                val rotated = PDFTextStripper().getText(before)
                val unrotated = bodyText(before)
                assertTrue(unrotated.contains("Selectable body"))
                if (!rotated.contains("Selectable body")) {
                    android.util.Log.i("UiEvidence", "source-only rotated line split, unrotated intact")
                }
                unrotated.trim()
            }
            val result = PdfFlattenEngine.flattenPdf(context, Uri.fromFile(source), Uri.fromFile(output), forms, annotations)
            assertArrayEquals(original, source.readBytes())
            if (!withAppearance) {
                assertTrue(result.isFailure)
                assertEquals(0L, output.length())
                return@runBlocking
            }
            assertTrue(result.getOrThrow())
            PDDocument.load(output).use { pdf ->
                val page = pdf.getPage(0)
                assertEquals(90, page.rotation)
                assertEquals(10f, page.mediaBox.lowerLeftX, 0f)
                assertEquals(40f, page.cropBox.lowerLeftY, 0f)
                assertEquals(360f, page.cropBox.width, 0f)
                val extracted = bodyText(pdf)
                assertTrue(extracted.contains("Selectable body"))
                assertTrue(extracted.contains(originalBody))
                if (forms) assertEquals(1, Regex("Editable").findAll(extracted).count())
                assertEquals(if (annotations) 0 else 1, page.annotations.count { it !is PDAnnotationWidget })
                assertEquals(if (forms) 0 else 1, page.annotations.count { it is PDAnnotationWidget })
                val field = pdf.documentCatalog.acroForm?.getField("Sample")
                if (forms) assertNull(field) else {
                    assertEquals("Editable", requireNotNull(field).valueAsString)
                    field.setValue("Updated")
                    assertEquals("Updated", field.valueAsString)
                }
            }
            if (annotations) {
                val bitmap = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(output), 0, 840))
                try {
                    // After 90 degrees, displayed coordinates are (y - cropBottom, x - cropLeft).
                    val pixel = bitmap.getPixel(bitmap.width * 235 / 420, bitmap.height * 105 / 360)
                    assertTrue(android.graphics.Color.red(pixel) > 220 && android.graphics.Color.green(pixel) < 30)
                } finally { bitmap.recycle() }
            }
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test fun inspectionCountsTerminalFieldsAndRefusesCertifiedRewrite() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("certified_", ".pdf", context.cacheDir)
        val output = File.createTempFile("unchanged_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                pdf.addPage(PDPage())
                val form = PDAcroForm(pdf)
                pdf.documentCatalog.acroForm = form
                val root = com.tom_roush.pdfbox.pdmodel.interactive.form.PDNonTerminalField(form)
                root.partialName = "Group"
                form.fields.add(root)
                root.children = List(2) { index ->
                    PDTextField(form).apply {
                        partialName = "Child$index"
                        cosObject.setItem(COSName.PARENT, root)
                    }
                }
                val permissions = com.tom_roush.pdfbox.cos.COSDictionary()
                permissions.setItem(COSName.getPDFName("DocMDP"), com.tom_roush.pdfbox.cos.COSDictionary())
                pdf.documentCatalog.cosObject.setItem(COSName.getPDFName("Perms"), permissions)
                pdf.save(source)
            }
            val original = source.readBytes()
            val uri = Uri.fromFile(source)
            val info = PdfFlattenEngine.inspectFlattenElements(context, uri).getOrThrow()
            assertEquals(2, info.fieldCount)
            assertTrue(info.hasSignatures)
            assertTrue(PdfFlattenEngine.flattenPdf(context, uri, Uri.fromFile(output)).isFailure)
            assertEquals(0L, output.length())
            assertArrayEquals(original, source.readBytes())
        } finally {
            source.delete()
            output.delete()
        }
    }

    private fun markup(missing: Boolean) = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val input = File.createTempFile("markup_before_", ".pdf", context.cacheDir)
        val output = File.createTempFile("markup_after_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                val page = PDPage(PDRectangle(200f, 200f)).also(pdf::addPage)
                PDPageContentStream(pdf, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 10f)
                    cs.newLineAtOffset(20f, 175f)
                    cs.showText("Keep selectable")
                    cs.endText()
                }
                fun mark(type: String, bottom: Float, commands: String) {
                    val mark = PDAnnotationRubberStamp()
                    mark.cosObject.setName(COSName.SUBTYPE, type)
                    mark.rectangle = PDRectangle(50f, bottom, 100f, 40f)
                    mark.isPrinted = true
                    mark.page = page
                    val ap = PDAppearanceStream(pdf)
                    ap.bBox = PDRectangle(40f, 50f)
                    ap.resources = PDResources()
                    ap.cosObject.setItem(COSName.MATRIX, com.tom_roush.pdfbox.cos.COSArray().apply {
                        setFloatArray(floatArrayOf(0f, 1f, -1f, 0f, 50f, 0f))
                    })
                    ap.cosObject.createOutputStream().use { it.write(commands.toByteArray(Charsets.US_ASCII)) }
                    mark.appearance = PDAppearanceDictionary().apply { setNormalAppearance(ap) }
                    page.annotations.add(mark)
                }
                mark("Highlight", 110f, "1 1 0 rg -10 25 60 40 re f\n")
                mark("Ink", 30f, if (missing) "/Missing Do\n" else "0 0 1 RG 6 w 20 -10 m 20 60 l S\n")
                pdf.save(input)
            }
            val original = input.readBytes()
            val result = PdfFlattenEngine.flattenPdf(context, Uri.fromFile(input), Uri.fromFile(output), false, true)
            assertArrayEquals(original, input.readBytes())
            if (missing) {
                assertTrue(result.isFailure)
                assertEquals(0L, output.length())
                return@runBlocking
            }
            assertTrue(result.getOrThrow())
            PDDocument.load(output).use {
                assertTrue(it.getPage(0).annotations.isEmpty())
                assertTrue(PDFTextStripper().getText(it).contains("Keep selectable"))
            }
            val image = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(output), 0, 400))
            try {
                fun pixel(x: Int, y: Int) = image.getPixel(x * 2, (200 - y) * 2)
                assertEquals(android.graphics.Color.YELLOW, pixel(75, 130))
                assertEquals(android.graphics.Color.WHITE, pixel(125, 130))
                assertEquals(android.graphics.Color.WHITE, pixel(40, 130))
                assertEquals(android.graphics.Color.BLUE, pixel(100, 50))
                assertEquals(android.graphics.Color.WHITE, pixel(160, 50))
            } finally { image.recycle() }
        } finally {
            input.delete()
            output.delete()
        }
    }

    @Test fun rotatedInkAndHighlightStayInsideAppearanceBounds() = markup(false)
    @Test fun missingAppearanceResourceCannotBePublishedAsFlattened() = markup(true)

    @Test fun annotationsOnlyRetainsLiveWidgetAndText() = exercise(false, true)
    @Test fun formsOnlyRetainsStampAndText() = exercise(true, false)
    @Test fun bothPaintOnceAndRetainText() = exercise(true, true)
    @Test fun neitherPreservesBoth() = exercise(false, false)
    @Test fun missingAppearanceProducesNoExport() = exercise(false, true, false)
}
