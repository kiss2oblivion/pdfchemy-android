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
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
@RunWith(AndroidJUnit4::class)
class PdfFindAndReplaceTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    private fun contract(): File {
        val source = File(files.root, "contract.pdf")
        PDDocument().use { doc ->
            val page = PDPage()
            doc.addPage(page)

            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 14f)
                cs.newLineAtOffset(50f, 750f)
                cs.showText("Contract Agreement for Client ACME_CORP.")
                cs.newLineAtOffset(0f, -30f)
                cs.showText("ACME_CORP agrees to all terms and conditions.")
                cs.endText()
            }
            doc.save(source)
        }
        return source
    }

    @Test
    fun replaceBothMatchesAndPreserveSource() = runBlocking<Unit> {
        val source = contract()
        val testPdfUri = Uri.fromFile(source)
        val summary = PdfFindAndReplaceEngine.findOccurrences(
            context = context,
            pdfUri = testPdfUri,
            query = "ACME_CORP",
            matchCase = true
        )

        assertEquals("Should find 2 occurrences of ACME_CORP", 2, summary.totalMatches)
        assertEquals(1, summary.pagesAffected)
        assertEquals("ACME_CORP", summary.occurrences[0].matchedText)
        assertEquals("ACME_CORP", summary.occurrences[1].matchedText)

        val original = source.readBytes()
        verifyReplacement(testPdfUri, "GLOBAL_ENTERPRISE")
        assertArrayEquals(original, source.readBytes())
    }

    @Test
    fun testReplaceAllWithUnicodeRemovesOriginalTextOnDevice() = runBlocking<Unit> {
        verifyReplacement(Uri.fromFile(contract()), "GLOBAL_ENTERPRISE_ROMÂNĂ_ȚȘ")
    }

    private suspend fun verifyReplacement(source: Uri, replacement: String) {
        val output = File(files.root, "replaced.pdf")
        val count = PdfFindAndReplaceEngine.replaceAll(
            context, source, Uri.fromFile(output), "ACME_CORP", replacement, matchCase = true
        ).getOrThrow()
        assertEquals(2, count)
        PDDocument.load(output).use { document ->
            val text = PDFTextStripper().getText(document)
            assertFalse("Original text must be removed", text.contains("ACME_CORP"))
            assertEquals(2, Regex.fromLiteral(replacement).findAll(text).count())
        }
    }
}
