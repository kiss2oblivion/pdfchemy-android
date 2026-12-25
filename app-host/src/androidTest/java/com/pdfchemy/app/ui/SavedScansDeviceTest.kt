package com.pdfchemy.app.ui

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.MainApp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.HistoryRepository
import com.pdfchemy.app.logic.SavedScanStore
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

class SavedScansDeviceTest {
    @get:Rule val compose = createComposeRule()

    @Test fun scanCanBeReopenedFromCreateWithHistoryDisabled() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        PDFBoxResourceLoader.init(app)
        val source = File.createTempFile("capture_", ".pdf", app.cacheDir)
        PDDocument().use {
            it.addPage(PDPage())
            it.save(source)
        }
        val prefs = app.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val oldHistory = prefs.all["history_enabled"]
        prefs.edit().putBoolean("history_enabled", false).commit()
        val scans = SavedScanStore(app)
        val fixture = runBlocking { scans.save(Uri.fromFile(source), "capture_") }
        val scansDir = File(app.filesDir, "scans")
        val unfinished = File.createTempFile("unfinished_", ".part", scansDir).apply { writeText("pending") }
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        lateinit var model: MainViewModel

        fun clickText(id: Int) = compose.onNodeWithText(app.getString(id)).performClick()
        try {
            assertArrayEquals(source.readBytes(), app.contentResolver.openInputStream(fixture.uri)!!.use { it.readBytes() })
            assertTrue(HistoryRepository(app).getHistory().isEmpty())
            assertTrue(runBlocking { scans.list() }.none { it.name == unfinished.name })
            compose.runOnUiThread { model = MainViewModel(app).also { store.put("saved-scans", it) } }
            compose.setContent {
                MaterialTheme { if (visible.value) MainApp(viewModel = model, isScreenshotRun = true) }
            }
            clickText(R.string.cat_create)
            clickText(R.string.saved_scans_title)
            compose.waitUntil(30_000) { compose.onAllNodesWithText(fixture.name).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(fixture.name).performClick()
            val page = app.getString(R.string.reader_page_content_desc, 1)
            compose.waitUntil(60_000) { compose.onAllNodesWithContentDescription(page).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithContentDescription(page).assertIsDisplayed()
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnUiThread { store.clear() }
            prefs.edit().apply {
                if (oldHistory is Boolean) putBoolean("history_enabled", oldHistory) else remove("history_enabled")
            }.commit()
            File(scansDir, fixture.name).delete()
            unfinished.delete()
            source.delete()
        }
    }
}
