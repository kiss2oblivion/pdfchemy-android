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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfRedactionEngineTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context
    private lateinit var samplePdfFile: File
    private lateinit var samplePdfUri: Uri

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)

        samplePdfFile = File(files.root, "sample_redact.pdf")
        val doc = PDDocument()
        val page = PDPage()
        doc.addPage(page)

        PDPageContentStream(doc, page).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Account Number: 4532-8890-1123-9988 Confidential")
            cs.endText()
        }

        doc.save(samplePdfFile)
        doc.close()
        samplePdfUri = Uri.fromFile(samplePdfFile)
    }

    @Test
    fun testApplyRedactions_createsSanitizedFile() = runBlocking {
        val searchResult = PdfRedactionEngine.searchRedactionTargets(
            context = context,
            pdfUri = samplePdfUri,
            query = "Confidential"
        )
        assertTrue(searchResult.isSuccess)
        val targets = searchResult.getOrThrow()
        assertTrue("Must find occurrence of keyword", targets.isNotEmpty())
        assertEquals(0, targets[0].pageIndex)

        val destFile = File(files.root, "redacted_out.pdf")
        val destUri = Uri.fromFile(destFile)

        val manualBox = RedactionBox(pageIndex = 0, normalizedRect = android.graphics.RectF(0.06f, 0.08f, 0.65f, 0.16f), overlayLabel = "Account Number")
        val config = RedactionConfig(isBlackout = true, defaultOverlayText = "REDACTED")

        val result = PdfRedactionEngine.applyRedactions(
            context = context,
            sourceUri = samplePdfUri,
            destUri = destUri,
            redactions = listOf(manualBox),
            config = config
        )

        assertTrue(result.isSuccess)
        assertEquals(1, result.getOrThrow())
        assertTrue(destFile.exists() && destFile.length() > 0)
        PDDocument.load(destFile).use { output ->
            assertEquals(1, output.numberOfPages)
            assertFalse(com.tom_roush.pdfbox.text.PDFTextStripper().getText(output).contains("4532-8890-1123-9988"))
        }
    }
}
