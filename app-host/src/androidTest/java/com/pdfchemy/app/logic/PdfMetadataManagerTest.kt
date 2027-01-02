package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDDocumentInformation
import com.tom_roush.pdfbox.pdmodel.PDPage
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfMetadataManagerTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context
    private lateinit var tempPdfFile: File
    private lateinit var metadataManager: PdfMetadataManager

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        metadataManager = PdfMetadataManager()

        // Create a dummy PDF with metadata
        tempPdfFile = File(files.root, "test_metadata.pdf")
        val document = PDDocument()
        document.addPage(PDPage())

        val info = PDDocumentInformation()
        info.title = "Test Title"
        info.author = "Test Author"
        info.creator = "ShrinkPDF"
        document.documentInformation = info

        document.save(tempPdfFile)
        document.close()
    }

    @Test
    fun updateMetadata_writesNewData() = runTest {
        val sourceUri = Uri.fromFile(tempPdfFile)
        val destFile = File(files.root, "updated_metadata.pdf")
        val destUri = Uri.fromFile(destFile)

        val newMetadata = PdfMetadata(
            title = "New Title",
            subject = "New Subject"
        )

        val result = metadataManager.updateMetadata(context, sourceUri, destUri, newMetadata)
        assertTrue(result.isSuccess)

        PDDocument.load(destFile).use { resultDoc ->
            val info = resultDoc.documentInformation
            assertEquals("New Title", info.title)
            assertEquals("New Subject", info.subject)

            // Given the logic, blanks overwrite with null
            assertNull(info.author)
        }
    }

    @Test
    fun clearMetadata_removesAllStandardFields() = runTest {
        val sourceUri = Uri.fromFile(tempPdfFile)
        val destFile = File(files.root, "cleared_metadata.pdf")
        val destUri = Uri.fromFile(destFile)

        val result = metadataManager.clearMetadata(context, sourceUri, destUri)
        assertTrue(result.isSuccess)

        PDDocument.load(destFile).use { resultDoc ->
            val info = resultDoc.documentInformation
            assertNull(info.title)
            assertNull(info.author)
            assertNull(info.creator)
        }
    }

    @Test
    fun clearMetadata_rejectsSameSourceAndDestination_preservingOriginal() = runTest {
        val uri = Uri.fromFile(tempPdfFile)
        val read = metadataManager.getMetadata(context, uri)

        assertTrue(read.isSuccess)
        val metadata = read.getOrThrow()
        assertEquals("Test Title", metadata.title)
        assertEquals("Test Author", metadata.author)
        assertEquals("ShrinkPDF", metadata.creator)
        assertEquals("", metadata.subject)

        val result = metadataManager.clearMetadata(context, uri, uri)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)

        PDDocument.load(tempPdfFile).use { originalDoc ->
            val info = originalDoc.documentInformation
            assertEquals("Test Title", info.title)
            assertEquals("Test Author", info.author)
            assertEquals("ShrinkPDF", info.creator)
        }
    }
}
