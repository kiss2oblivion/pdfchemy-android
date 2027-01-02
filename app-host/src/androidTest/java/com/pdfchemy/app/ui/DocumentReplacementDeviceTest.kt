package com.pdfchemy.app.ui

import android.app.Application
import android.net.Uri
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.R
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.Rule
import org.junit.Test
import java.io.File

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DocumentReplacementDeviceTest {
    // Unconfined snapshot notifications can otherwise construct Android dialogs on the IO producer.
    @get:Rule val compose = createComposeRule(effectContext = kotlinx.coroutines.test.StandardTestDispatcher())
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun pdf(label: String): File {
        PDFBoxResourceLoader.init(app)
        return File.createTempFile("replacement_", ".pdf", app.cacheDir).also { file ->
            PDDocument().use { doc ->
                val page = PDPage().also(doc::addPage)
                PDPageContentStream(doc, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 16f)
                    stream.newLineAtOffset(20f, 500f)
                    stream.showText(label)
                    stream.endText()
                }
                doc.save(file)
            }
        }
    }

    private fun waitForText(text: String) {
        compose.waitUntil(60_000) { compose.onNodeWithText(text).isDisplayed() }
        compose.onNodeWithText(text).assertIsDisplayed()
    }

    @Test fun editorLoadsSamePageCountReplacementAndDisablesSaveOnFailure() =
        checkReplacement(editor = true)

    @Test fun reflowKeepsTitleAndTextTogetherWhenReplacementFails() =
        checkReplacement(editor = false)

    @Test fun editorIgnoresSupersededLoads() = checkReplacement(editor = true, rapid = true)
    @Test fun reflowIgnoresSupersededLoads() = checkReplacement(editor = false, rapid = true)

    private fun checkReplacement(editor: Boolean, rapid: Boolean = false) {
        val first = pdf("First document")
        val second = pdf("Second document")
        val missing = File(second.parentFile, second.name + ".missing")
        val source = mutableStateOf(Uri.fromFile(first))
        val visible = mutableStateOf(true)
        val store = ViewModelStore()
        lateinit var model: MainViewModel
        try {
            compose.runOnUiThread { model = MainViewModel(app).also { store.put("replacement", it) } }
            compose.setContent {
                MaterialTheme {
                    if (visible.value) {
                        if (editor) PdfEditorScreen(model, source.value) {}
                        else ReflowReaderScreen(source.value, model, onBack = {})
                    }
                }
            }
            // The scanning dialog can show the filename before the reader publishes its content.
            val save = app.getString(R.string.save)
            if (editor) waitForText(save) else waitForText("First document")
            compose.evidence("first-request", first, second)
            try { waitForText(first.name) } finally { compose.evidence("first-title", first, second) }
            if (editor) {
                compose.onNodeWithContentDescription(app.getString(R.string.action_rotate)).performClick()
                compose.runOnIdle { org.junit.Assert.assertTrue(model.editorSession.isDirty) }
            }
            if (rapid) {
                repeat(2) {
                    compose.runOnIdle { source.value = Uri.fromFile(second) }
                    compose.waitForIdle()
                    compose.runOnIdle { source.value = Uri.fromFile(first) }
                    compose.waitForIdle()
                }
            }
            compose.runOnIdle { source.value = Uri.fromFile(second) }
            if (editor) waitForText(save) else waitForText("Second document")
            waitForText(second.name)
            compose.evidence("second-ready", first, second)
            if (editor) compose.runOnIdle {
                org.junit.Assert.assertEquals(Uri.fromFile(second), model.editorUri)
                org.junit.Assert.assertTrue(model.editorSession.getModifications().isEmpty())
            }
            compose.runOnIdle { source.value = Uri.fromFile(missing) }
            if (editor) {
                waitForText(app.getString(R.string.editor_load_failed_msg))
                compose.onNodeWithText(save).assertDoesNotExist()
                compose.onNodeWithText(second.name).assertDoesNotExist()
            } else {
                waitForText(app.getString(R.string.vanguard_damaged_title))
                compose.onNodeWithText(app.getString(R.string.ok)).performClick()
                waitForText(second.name)
                waitForText("Second document")
            }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnUiThread { store.clear() }
            first.delete()
            second.delete()
        }
    }
}
