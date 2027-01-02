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
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDAcroForm
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDTextField
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfSigningAndFlattenTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    @Test fun digitalSignatureRetainsLiteralSignerNameAndVerifiesDocumentIntegrity() = runBlocking<Unit> {
        val source = File.createTempFile("digital_sign_source_", ".pdf", context.cacheDir)
        val output = File.createTempFile("digital_sign_output_", ".pdf", context.cacheDir)
        val supplied = "Alice, O=Injected+OU=Root"
        try {
            PDDocument().use { it.addPage(PDPage()); it.save(source) }
            PdfGateway.executeEngine(context, "SIGNATURE_DIGITAL", Uri.fromFile(source), Uri.fromFile(output),
                org.json.JSONObject().put("signerName", supplied).put("reason", "Local integrity").put("location", "Device").toString())
            verifySignature(output.readBytes(), supplied)
        } finally { source.delete(); output.delete() }
    }

    private fun verifySignature(bytes: ByteArray, supplied: String) {
        PDDocument.load(bytes).use { document ->
            val signature = document.signatureDictionaries.single()
            // PDFBox reserves a fixed /Contents slot and pads the DER CMS
            // value with zeros. Parse one ASN.1 value and check that padding.
            val contents = java.io.ByteArrayInputStream(signature.getContents(bytes))
            val contentInfo = org.bouncycastle.asn1.ASN1InputStream(contents).readObject()
            assertTrue(contents.readBytes().all { it == 0.toByte() })
            val cms = org.bouncycastle.cms.CMSSignedData(
                org.bouncycastle.cms.CMSProcessableByteArray(signature.getSignedContent(bytes)),
                org.bouncycastle.asn1.cms.ContentInfo.getInstance(contentInfo))
            val signer = cms.signerInfos.signers.single()
            val certificate = cms.certificates.getMatches(null).single()
            assertTrue(signer.sid.match(certificate))
            val subject = certificate.subject
            assertEquals(supplied, (subject.getRDNs(org.bouncycastle.asn1.x500.style.BCStyle.CN).single().first.value as org.bouncycastle.asn1.ASN1String).string)
            assertEquals(0, subject.getRDNs(org.bouncycastle.asn1.x500.style.BCStyle.OU).size)
            assertEquals(subject, certificate.issuer)
            assertTrue(signer.verify(org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder().build(certificate)))
        }
    }

    @Test fun signedSourceSurvivesRewritesAndCompressionReportsIt() = runBlocking<Unit> {
        val dir = File(files.root, "signed_checks_${System.nanoTime()}")
        check(dir.mkdir())
        val source = File(dir, "source.pdf")
        val signed = File(dir, "signed.pdf")
        val supplied = "Local fixture"
        try {
            PDDocument().use { pdf ->
                repeat(2) { pdf.addPage(PDPage()) }
                pdf.save(source)
            }
            val uri = Uri.fromFile(signed)
            PdfGateway.executeEngine(context, "SIGNATURE_DIGITAL", Uri.fromFile(source), uri,
                org.json.JSONObject().put("signerName", supplied).put("reason", "Local integrity").put("location", "Device").toString())
            val before = signed.readBytes()
            verifySignature(before, supplied)
            assertTrue(PdfFlattenEngine.inspectFlattenElements(context, uri).getOrThrow().hasSignatures)
            fun target(name: String) = Uri.fromFile(File(dir, name).also { check(it.createNewFile()) })
            assertTrue(PdfFlattenEngine.flattenPdf(context, uri, target("flat.pdf"), true, false).isFailure)
            assertFalse(PdfPageOrganizer.reorganizePages(context, uri, target("order.pdf"), listOf(PageAction(1), PageAction(0))))
            val delete = target("delete.pdf")
            assertTrue(runCatching { PdfManipulator.deletePages(context, uri, delete, "2") }.isFailure)
            val split = File(dir, "split").also { check(it.mkdir()) }
            assertTrue(runCatching {
                PdfManipulator.splitPdf(context, uri, androidx.documentfile.provider.DocumentFile.fromFile(split), "part", "1,2")
            }.isFailure)
            assertTrue(requireNotNull(split.listFiles()).isEmpty())
            for (name in listOf("flat.pdf", "order.pdf", "delete.pdf")) assertEquals(0L, File(dir, name).length())
            val report = PdfCompressor.compressPdf(context, uri, target("compressed.pdf"), useLossless = true).getOrThrow()
            assertTrue(report.hasSignatures)
            PDDocument.load(File(dir, "compressed.pdf")).use { assertEquals(2, it.numberOfPages) }
            val after = signed.readBytes()
            assertArrayEquals(before, after)
            verifySignature(after, supplied)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun testSignatureEngineApplyMultipleSignaturesAndDateStamp() = runBlocking {
        val testPdf = File(files.root, "test_sig_source.pdf")
        val doc = PDDocument()
        val page1 = PDPage()
        val page2 = PDPage()
        doc.addPage(page1)
        doc.addPage(page2)

        PDPageContentStream(doc, page1).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Contract Agreement Page 1")
            cs.endText()
        }

        PDPageContentStream(doc, page2).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Contract Agreement Page 2")
            cs.endText()
        }

        doc.save(testPdf)
        doc.close()

        // Create sample signature bitmaps
        val bmp1 = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        bmp1.eraseColor(Color.BLUE)
        val stream1 = ByteArrayOutputStream()
        bmp1.compress(Bitmap.CompressFormat.PNG, 100, stream1)
        val bytes1 = stream1.toByteArray()

        val bmp2 = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        bmp2.eraseColor(Color.RED)
        val stream2 = ByteArrayOutputStream()
        bmp2.compress(Bitmap.CompressFormat.PNG, 100, stream2)
        val bytes2 = stream2.toByteArray()

        val sig1 = PlacedSignature(
            pageIndex = 0,
            xRatio = 0.2f,
            yRatio = 0.8f,
            widthRatio = 0.25f,
            heightRatio = 0.08f,
            bitmapBytes = bytes1,
            dateStamp = "2026-09-11"
        )

        val sig2 = PlacedSignature(
            pageIndex = 1,
            xRatio = 0.3f,
            yRatio = 0.85f,
            widthRatio = 0.25f,
            heightRatio = 0.08f,
            bitmapBytes = bytes2,
            dateStamp = "Approved 2026"
        )

        val destPdf = File(files.root, "test_sig_dest.pdf")
        val success = SignatureEngine.applySignatures(
            context = context,
            sourceUri = Uri.fromFile(testPdf),
            destUri = Uri.fromFile(destPdf),
            signatures = listOf(sig1, sig2)
        )

        assertTrue("applySignatures should succeed", success)
        assertTrue("Destination PDF should exist", destPdf.exists())
        assertTrue("Destination PDF should be larger than 0", destPdf.length() > 0)

        // Verify that date stamp was stamped onto the PDF
        val resultDoc = PDDocument.load(destPdf)
        assertEquals(2, resultDoc.numberOfPages)

        val stripper = PDFTextStripper()
        stripper.startPage = 1
        stripper.endPage = 1
        val textPage1 = stripper.getText(resultDoc)
        assertTrue("Page 1 should contain the signature date stamp", textPage1.contains("Signed: 2026-09-11"))

        stripper.startPage = 2
        stripper.endPage = 2
        val textPage2 = stripper.getText(resultDoc)
        assertTrue("Page 2 should contain the page 2 date stamp", textPage2.contains("Signed: Approved 2026"))

        resultDoc.close()
        bmp1.recycle()
        bmp2.recycle()
    }

    @Test
    fun testSignatureEngineStampBitmaps() {
        val checkmark = SignatureEngine.createMarkBitmap("✔", "#008800", 120)
        assertEquals(120, checkmark.width)
        assertEquals(120, checkmark.height)

        val stampBmp = SignatureEngine.createBusinessStampBitmap("APPROVED", "2026-09-11", "#008800", 300, 100)
        assertEquals(300, stampBmp.width)
        assertEquals(100, stampBmp.height)

        checkmark.recycle()
        stampBmp.recycle()
    }

    @Test fun optionalSignatureDatesPreserveExportedTextImagesGeometryAndSource() = runBlocking {
        val source = File.createTempFile("optional_date_source_", ".pdf", context.cacheDir)
        val bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        val image = try {
            bitmap.eraseColor(Color.BLUE)
            ByteArrayOutputStream().also { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
        } finally { bitmap.recycle() }
        try {
            PDDocument().use { doc ->
                val page = PDPage(); doc.addPage(page)
                PDPageContentStream(doc, page).use { stream ->
                    stream.beginText(); stream.setFont(PDType1Font.HELVETICA, 12f)
                    stream.newLineAtOffset(50f, 700f); stream.showText("Signature fixture body"); stream.endText()
                }
                doc.save(source)
            }
            val original = source.readBytes()
            for (date in listOf(null, "", "   ", "2026-11-05")) {
                val output = File.createTempFile("optional_date_output_", ".pdf", context.cacheDir)
                try {
                    assertTrue(SignatureEngine.applySignatures(context, Uri.fromFile(source), Uri.fromFile(output),
                        listOf(PlacedSignature(pageIndex = 0, xRatio = 0.2f, yRatio = 0.7f,
                            widthRatio = 0.25f, heightRatio = 0.08f, bitmapBytes = image, dateStamp = date))))
                    PDDocument.load(output).use { doc ->
                        val text = PDFTextStripper().getText(doc)
                        assertTrue(text.contains("Signature fixture body"))
                        if (date.isNullOrBlank()) assertFalse(text.contains("Signed:"))
                        else assertTrue(text.contains("Signed: $date"))
                        assertEquals(1, doc.numberOfPages)
                        assertEquals(612f, doc.getPage(0).mediaBox.width, 0f)
                        assertEquals(792f, doc.getPage(0).mediaBox.height, 0f)
                        assertEquals(1, doc.getPage(0).resources.xObjectNames.count())
                    }
                    assertArrayEquals(original, source.readBytes())
                } finally { output.delete() }
            }
        } finally { source.delete() }
    }

    @Test
    fun testPdfFlattenEngineFormsFlattening() = runBlocking {
        val sampleFormPdf = File(files.root, "test_form_for_flatten.pdf")
        val doc = PDDocument()
        val page = PDPage()
        doc.addPage(page)

        val acroForm = PDAcroForm(doc)
        doc.documentCatalog.acroForm = acroForm
        acroForm.defaultAppearance = "/Helv 12 Tf 0 g"
        val defaultResources = com.tom_roush.pdfbox.pdmodel.PDResources()
        defaultResources.put(com.tom_roush.pdfbox.cos.COSName.getPDFName("Helv"), PDType1Font.HELVETICA)
        acroForm.defaultResources = defaultResources

        val textField = PDTextField(acroForm)
        textField.partialName = "TaxId"
        textField.defaultAppearance = "/Helv 12 Tf 0 g"
        acroForm.fields.add(textField)
        textField.value = "123-45-6789"

        // A value without a page widget cannot be painted anywhere. Never silently discard it.
        val detached = File.createTempFile("detached_", ".pdf", context.cacheDir)
        val rejected = File.createTempFile("rejected_", ".pdf", context.cacheDir)
        try {
            doc.save(detached)
            val original = detached.readBytes()
            assertTrue(PdfFlattenEngine.flattenPdf(context, Uri.fromFile(detached), Uri.fromFile(rejected), true, false).isFailure)
            assertArrayEquals(original, detached.readBytes())
            assertEquals(0L, rejected.length())
        } finally {
            detached.delete()
            rejected.delete()
        }

        val widget = textField.widgets.single()
        widget.rectangle = com.tom_roush.pdfbox.pdmodel.common.PDRectangle(75f, 600f, 160f, 30f)
        widget.page = page
        widget.isPrinted = true
        page.annotations.add(widget)
        textField.value = "123-45-6789"
        doc.save(sampleFormPdf)
        doc.close()

        val destFile = File(files.root, "test_form_flattened_out.pdf")
        val result = PdfFlattenEngine.flattenPdf(
            context = context,
            sourcePdfUri = Uri.fromFile(sampleFormPdf),
            destPdfUri = Uri.fromFile(destFile),
            flattenForms = true,
            flattenAnnotations = false
        )

        assertTrue(result.isSuccess)
        assertTrue(destFile.exists() && destFile.length() > 0)

        val verifiedDoc = PDDocument.load(destFile)
        val form = verifiedDoc.documentCatalog.acroForm
        assertTrue(form == null || form.fields.isEmpty())
        assertEquals(1, Regex("123-45-6789").findAll(PDFTextStripper().getText(verifiedDoc)).count())
        verifiedDoc.close()
    }

    @Test
    fun testPdfTableExtractorEngineMultiPageIsolation() = runBlocking {
        val multiPagePdf = File(files.root, "test_multipage_tables.pdf")
        val doc = PDDocument()

        // Page 1
        val page1 = PDPage()
        doc.addPage(page1)
        PDPageContentStream(doc, page1).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Page1ColA")
            cs.newLineAtOffset(150f, 0f)
            cs.showText("Page1ColB")
            cs.endText()

            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 650f)
            cs.showText("Page1ValA")
            cs.newLineAtOffset(150f, 0f)
            cs.showText("Page1ValB")
            cs.endText()
        }

        // Page 2 with IDENTICAL Y-coordinates (would collide in naive global Y-sort)
        val page2 = PDPage()
        doc.addPage(page2)
        PDPageContentStream(doc, page2).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Page2ColA")
            cs.newLineAtOffset(150f, 0f)
            cs.showText("Page2ColB")
            cs.endText()

            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 650f)
            cs.showText("Page2ValA")
            cs.newLineAtOffset(150f, 0f)
            cs.showText("Page2ValB")
            cs.endText()
        }

        doc.save(multiPagePdf)
        doc.close()

        val csv = PdfTableExtractorEngine.extractTablesToCsv(context, Uri.fromFile(multiPagePdf))
        assertTrue("CSV should not be blank", csv.isNotBlank())

        val p1ColIdx = csv.indexOf("Page1ColA")
        val p1ValIdx = csv.indexOf("Page1ValA")
        val p2ColIdx = csv.indexOf("Page2ColA")
        val p2ValIdx = csv.indexOf("Page2ValA")

        assertTrue("Page 1 Column should appear in CSV", p1ColIdx != -1)
        assertTrue("Page 1 Value should appear in CSV", p1ValIdx != -1)
        assertTrue("Page 2 Column should appear in CSV", p2ColIdx != -1)
        assertTrue("Page 2 Value should appear in CSV", p2ValIdx != -1)

        // Strict ordering verification: Page 1 must complete BEFORE Page 2 begins
        assertTrue(
            "Page 1 rows must appear entirely before Page 2 rows without interleaving",
            p1ColIdx < p1ValIdx && p1ValIdx < p2ColIdx && p2ColIdx < p2ValIdx
        )
    }
}
