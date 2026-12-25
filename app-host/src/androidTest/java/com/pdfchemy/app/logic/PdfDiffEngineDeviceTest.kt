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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfDiffEngineDeviceTest {
    @Test fun comparesOnlyRequestedPagesAndUsesOriginalPageNumbers() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val original = File.createTempFile("compare_original_", ".pdf", context.cacheDir)
        val revised = File.createTempFile("compare_revised_", ".pdf", context.cacheDir)

        fun writeFixture(file: File, pages: List<String>) {
            PDDocument().use { document ->
                for (text in pages) {
                    val page = PDPage().also(document::addPage)
                    PDPageContentStream(document, page).use { stream ->
                        stream.beginText()
                        stream.setFont(PDType1Font.HELVETICA, 11f)
                        stream.newLineAtOffset(70f, 700f)
                        stream.showText(text)
                        stream.endText()
                    }
                }
                document.save(file)
            }
        }

        try {
            writeFixture(original, listOf("Original cover", "Comparison invoice amount paid forty", "Original footer"))
            writeFixture(revised, listOf("Revised cover", "Inserted page", "Comparison invoice amount paid fifty", "Revised footer"))
            val result = PdfDiffEngine.compareDocuments(context, Uri.fromFile(original), Uri.fromFile(revised), "2", "3")
            try {
                assertEquals(3, result.totalPagesDoc1)
                assertEquals(4, result.totalPagesDoc2)
                val change = result.pageDiffs.single()
                assertEquals(1, change.doc1PageIndex)
                assertEquals(2, change.doc2PageIndex)
                assertEquals("Page 2 vs 3", change.alignmentLabel)
                assertEquals(listOf("Comparison invoice amount paid forty"), change.textRemovedLines)
                assertEquals(listOf("Comparison invoice amount paid fifty"), change.textAddedLines)
                assertTrue(change.diffPercent > 0f)
            } finally {
                result.recyclePreviews()
            }
        } finally {
            original.delete()
            revised.delete()
        }
    }
}
