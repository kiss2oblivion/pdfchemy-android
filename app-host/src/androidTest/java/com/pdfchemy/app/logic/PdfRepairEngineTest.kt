package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

@RunWith(AndroidJUnit4::class)
class PdfRepairEngineTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    @Test
    fun testDiagnoseAndRepairPdf() = runBlocking {
        // Create valid PDF and intentionally truncate EOF to simulate corruption
        val validFile = File(context.cacheDir, "sample_valid.pdf")
        val doc = PDDocument()
        doc.addPage(PDPage())
        doc.save(validFile)
        doc.close()

        val validBytes = validFile.readBytes()
        // Truncate the last 20 bytes (strips %%EOF)
        val corruptedFile = File(context.cacheDir, "corrupted_test.pdf")
        val truncatedBytes = validBytes.copyOfRange(0, validBytes.size - 20)
        FileOutputStream(corruptedFile).use { it.write(truncatedBytes) }

        val corruptedUri = Uri.fromFile(corruptedFile)

        // Diagnose
        val diagResult = PdfRepairEngine.diagnosePdf(context, corruptedUri)
        assertTrue(diagResult.isSuccess)
        val diag = diagResult.getOrThrow()
        assertFalse("Truncated PDF should be detected as missing EOF", diag.hasValidEof)
        assertTrue(diag.pageTreeReadable)
        assertTrue(diag.stageSummary.contains("EOF missing"))

        // Repair
        val destFile = File(context.cacheDir, "repaired_test_out.pdf")
        val destUri = Uri.fromFile(destFile)

        val repairResult = PdfRepairEngine.repairPdf(context, corruptedUri, destUri)
        assertTrue(repairResult.isSuccess)
        val repaired = repairResult.getOrThrow()
        assertEquals(1, repaired.sourcePages)
        assertEquals(1, repaired.recoveredPages)
        assertFalse(repaired.headerRestored)
        assertTrue(repaired.eofRestored)
        assertTrue(repaired.rebuildVerified)
        assertEquals("R", repaired.pageChecks)
        assertFalse(repaired.partial)
        assertTrue(destFile.exists() && destFile.length() > 0)

        // Verify repaired file loads cleanly
        val repairedDoc = PDDocument.load(destFile)
        assertTrue(repairedDoc.numberOfPages >= 1)
        repairedDoc.close()
    }

    @Test
    fun missingImageReferenceIsReportedEvenWhenTheTreeReopens() = runBlocking<Unit> {
        val source = File.createTempFile("missing_resource_", ".pdf", context.cacheDir)
        val output = File.createTempFile("rebuilt_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                pdf.addPage(PDPage())
                val page = PDPage().also(pdf::addPage)
                page.resources = com.tom_roush.pdfbox.pdmodel.PDResources()
                val stream = com.tom_roush.pdfbox.pdmodel.common.PDStream(pdf)
                stream.createOutputStream().use { it.write("q 100 0 0 100 50 50 cm /Absent Do Q".toByteArray()) }
                page.setContents(stream)
                pdf.save(source)
            }
            val original = source.readBytes()
            val result = PdfRepairEngine.repairPdf(context, Uri.fromFile(source), Uri.fromFile(output)).getOrThrow()
            assertTrue(result.partial)
            assertEquals(2, result.recoveredPages)
            assertEquals('R', result.pageChecks.first())
            assertTrue(result.pageChecks.last() in "DF")
            PDDocument.load(output).use { assertEquals(2, it.numberOfPages) }
            org.junit.Assert.assertArrayEquals(original, source.readBytes())
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test
    fun damagedStreamsAndFontsDoNotPassAsReadablePages() = runBlocking<Unit> {
        val input = File.createTempFile("mixed_streams_", ".pdf", context.cacheDir)
        val output = File.createTempFile("mixed_repair_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                fun add(commands: String, badFilter: Boolean = false) {
                    val page = PDPage().also(pdf::addPage)
                    page.resources = PDResources()
                    val data = PDStream(pdf)
                    data.createOutputStream().use { it.write(commands.toByteArray(Charsets.US_ASCII)) }
                    if (badFilter) data.cosObject.setItem(COSName.FILTER, COSName.FLATE_DECODE)
                    page.setContents(data)
                }
                add("0 0 1 rg 40 40 160 160 re f\n")
                add("BT /MissingFont 14 Tf 50 50 Td (Unresolved) Tj ET\n")
                add("invalid compressed stream\n", badFilter = true)
                add("q 1 0 0 rg 40 40 160 160 re f\n")
                add("BT 12 0 Td\n")
                add("0 0 1 rg 40 40 160 160 re f\n")
                pdf.save(input)
            }
            val original = input.readBytes()
            val report = PdfRepairEngine.repairPdf(context, Uri.fromFile(input), Uri.fromFile(output)).getOrThrow()
            assertArrayEquals(original, input.readBytes())
            assertTrue(report.partial)
            assertEquals(6, report.sourcePages)
            assertEquals(6, report.recoveredPages)
            assertEquals('R', report.pageChecks.first())
            assertEquals('R', report.pageChecks.last())
            android.util.Log.i("UiEvidence", "synthetic repair statuses=${report.pageChecks}")
            for (index in 1..4) {
                assertTrue("Unexpected diagnostic for page ${index + 1}: ${report.pageChecks}", report.pageChecks[index] in "DF")
            }
            PDDocument.load(output).use { assertEquals(6, it.numberOfPages) }
            for (i in listOf(0, 5)) {
                val bmp = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(output), i, 612))
                try {
                    assertEquals(android.graphics.Color.BLUE, bmp.getPixel(110, bmp.height - 110))
                } finally { bmp.recycle() }
            }
        } finally { input.delete(); output.delete() }
    }

    @Test
    fun badStartXrefPreservesSelectableTextAndVisiblePage() = runBlocking<Unit> {
        val input = File.createTempFile("xref_before_", ".pdf", context.cacheDir)
        val output = File.createTempFile("xref_after_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                val page = PDPage().also(pdf::addPage)
                PDPageContentStream(pdf, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 18f)
                    cs.newLineAtOffset(45f, 600f)
                    cs.showText("Visible after rebuild")
                    cs.endText()
                    cs.setNonStrokingColor(0f, 0f, 1f)
                    cs.addRect(80f, 80f, 160f, 160f)
                    cs.fill()
                }
                pdf.save(input)
            }
            val bytes = input.readBytes()
            val damaged = String(bytes, Charsets.ISO_8859_1)
                .replace(Regex("startxref\\s+[0-9]+"), "startxref\n1").toByteArray(Charsets.ISO_8859_1)
            assertFalse(damaged.contentEquals(bytes))
            input.writeBytes(damaged)
            val report = PdfRepairEngine.repairPdf(context, Uri.fromFile(input), Uri.fromFile(output)).getOrThrow()
            assertArrayEquals(damaged, input.readBytes())
            assertEquals(1, report.recoveredPages)
            assertEquals("R", report.pageChecks)
            PDDocument.load(output).use {
                assertTrue(PDFTextStripper().getText(it).contains("Visible after rebuild"))
            }
            val bmp = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(output), 0, 612))
            try {
                assertEquals(android.graphics.Color.BLUE, bmp.getPixel(120, bmp.height - 120))
            } finally { bmp.recycle() }
        } finally { input.delete(); output.delete() }
    }

    @Test
    fun passwordProtectedRepairLeavesOriginalAndNoPublishedCopy() = runBlocking<Unit> {
        val input = File.createTempFile("locked_before_", ".pdf", context.cacheDir)
        val output = File.createTempFile("locked_after_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                pdf.addPage(PDPage())
                pdf.protect(StandardProtectionPolicy("fixture-owner", "fixture-read", AccessPermission()).apply {
                    encryptionKeyLength = 128
                })
                pdf.save(input)
            }
            val original = input.readBytes()
            assertTrue(PdfRepairEngine.repairPdf(context, Uri.fromFile(input), Uri.fromFile(output)).isFailure)
            assertArrayEquals(original, input.readBytes())
            assertEquals(0L, output.length())
            PDDocument.load(input, "fixture-read").use { assertEquals(1, it.numberOfPages) }
        } finally { input.delete(); output.delete() }
    }

    @Test
    fun largeTreeReportsItsActualSampleCoverage() = runBlocking<Unit> {
        val source = File.createTempFile("sampled_", ".pdf", context.cacheDir)
        val output = File.createTempFile("rebuilt_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                repeat(100) { pdf.addPage(PDPage()) }
                pdf.save(source)
            }
            val result = PdfRepairEngine.repairPdf(context, Uri.fromFile(source), Uri.fromFile(output)).getOrThrow()
            assertEquals(100, result.recoveredPages)
            assertEquals(32, result.readable)
            assertEquals(68, result.unverified)
            assertEquals('R', result.pageChecks.first())
            assertEquals('R', result.pageChecks.last())
            assertTrue(result.partial)
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test
    fun unrecoverableInputFailsWithoutOutput() = runBlocking {
        val source = File(context.cacheDir, "unrecoverable_repair.pdf")
        source.writeBytes("not a PDF and has no recoverable objects".toByteArray())
        val output = File(context.cacheDir, "unrecoverable_repair_output.pdf")
        output.delete()

        val diagnostic = PdfRepairEngine.diagnosePdf(context, Uri.fromFile(source)).getOrThrow()
        assertFalse(diagnostic.pageTreeReadable)
        assertEquals(0, diagnostic.recoveredPages)
        assertFalse(diagnostic.hasValidHeader)
        assertFalse(diagnostic.hasValidEof)

        val result = PdfRepairEngine.repairPdf(context, Uri.fromFile(source), Uri.fromFile(output))
        assertTrue(result.isFailure)
        assertFalse("Unrecoverable input must not publish a partial PDF", output.exists() && output.length() > 0L)
    }
}
