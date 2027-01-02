package com.pdfchemy.app.ui

import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.pdfchemy.app.R
import com.pdfchemy.app.RightPanel
import com.pdfchemy.app.logic.PdfAnalysis
import com.pdfchemy.app.logic.PdfScenario
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class CompressionWarningDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(
        effectContext = kotlinx.coroutines.test.StandardTestDispatcher()
    )

    private fun exercise(batch: Boolean) {
        val uri = Uri.parse("content://fixture/signed.pdf")
        val signed = PdfAnalysis(2, 0, true, PdfScenario.SIGNED_OFFICIAL, 1f, "")
        val files = listOf(MainViewModel.SelectedFile(uri, "signed.pdf", 8192L, signed))
        val viewModel = compose.runOnIdle { ViewModelProvider(compose.activity)[MainViewModel::class.java] }
        var dispatched = ""
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    RightPanel(
                        selectedTab = if (batch) 1 else 0,
                        sourceUri = if (batch) null else uri,
                        sourceName = if (batch) null else "signed.pdf",
                        originalSize = 8192L, selectedFiles = if (batch) files else emptyList(),
                        currentQuality = 1f, recQuality = null, useGrayscale = false,
                        useLossless = true, stripMetadata = false, pdfAnalysis = if (batch) null else signed,
                        viewModel = viewModel, onSaveSingle = { dispatched += "single" }, onSaveBatch = { dispatched += "batch" }
                    )
                }
            }
        }
        val action = if (batch) R.string.btn_select_folder_and_compress else R.string.btn_optimize_and_save
        val save = compose.onNodeWithText(compose.activity.getString(action))
        save.performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.warn_signatures)).assertIsDisplayed()
        compose.runOnIdle { assertEquals("", dispatched) }
        save.performClick()
        compose.runOnIdle { assertEquals(if (batch) "batch" else "single", dispatched) }
    }

    @Test fun warnsBeforeSingleSaveWithMetadataPreserved() = exercise(false)
    @Test fun warnsBeforeBatchSaveWithMetadataPreserved() = exercise(true)
}
