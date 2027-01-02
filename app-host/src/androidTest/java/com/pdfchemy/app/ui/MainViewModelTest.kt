package com.pdfchemy.app.ui

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font

@RunWith(AndroidJUnit4::class)
class MainViewModelTest {

    private lateinit var viewModel: MainViewModel
    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(context)
        viewModel = MainViewModel(ApplicationProvider.getApplicationContext())
    }

    private suspend fun awaitSuccess(destination: Uri) {
        val state = withTimeout(30_000) {
            viewModel.uiState.first { it is MainViewModel.UiState.Success || it is MainViewModel.UiState.Error }
        }
        assertTrue("Expected a published result", state is MainViewModel.UiState.Success)
        assertEquals(listOf(destination), (state as MainViewModel.UiState.Success).outputUris)
    }

    @Test
    fun setHapticEnabled_updatesState() {
        val initial = viewModel.isHapticEnabled.value
        try {
            viewModel.setHapticEnabled(!initial)
            assertEquals(!initial, viewModel.isHapticEnabled.value)
        } finally {
            viewModel.setHapticEnabled(initial)
        }
        assertEquals(initial, viewModel.isHapticEnabled.value)
    }

    @Test
    fun compressionResetsToIdleWithoutDeletingPublishedOutput() = runBlocking<Unit> {
        assertEquals(MainViewModel.UiState.Idle, viewModel.uiState.value)
        val sourceFile = File(files.root, "test_compress.pdf")
        PDDocument().use { document ->
            document.addPage(PDPage())
            document.save(sourceFile)
        }

        val destFile = File(files.root, "test_compress_out.pdf")
        val destUri = Uri.fromFile(destFile)

        viewModel.compressPdf(context, Uri.fromFile(sourceFile), destUri)
        awaitSuccess(destUri)
        viewModel.resetState()
        assertEquals(MainViewModel.UiState.Idle, viewModel.uiState.value)
        PDDocument.load(destFile).use { assertEquals(1, it.numberOfPages) }
    }

    @Test
    fun extractTextFromPdf_updatesUiStateAndReturnsSuccess() = runBlocking<Unit> {
        val sourceFile = File(files.root, "test_extract.pdf")
        val text = "This synthetic contract includes enough digital text to avoid OCR."
        PDDocument().use { document ->
            val page = PDPage().also(document::addPage)
            PDPageContentStream(document, page).use { stream ->
                stream.beginText()
                stream.setFont(PDType1Font.HELVETICA, 12f)
                stream.newLineAtOffset(50f, 700f)
                stream.showText(text)
                stream.endText()
            }
            document.save(sourceFile)
        }

        val destFile = File(files.root, "test_extract_out.txt")
        val destUri = Uri.fromFile(destFile)

        viewModel.extractTextFromPdf(context, Uri.fromFile(sourceFile), destUri)
        awaitSuccess(destUri)
        assertTrue(destFile.readText().contains(text))
    }
}
