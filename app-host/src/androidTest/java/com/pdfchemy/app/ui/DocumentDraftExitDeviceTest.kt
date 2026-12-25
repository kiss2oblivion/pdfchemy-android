package com.pdfchemy.app.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.OutputPolicy
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.io.File

class DocumentDraftExitDeviceTest {
    @get:Rule val compose = createComposeRule()
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private enum class Tool { ORGANIZER, QUICK_FILL, FORM_BUILDER }

    @Test fun organizerPreservesEditsWhenExportOrFileSelectionIsCancelled() = checkDraft(Tool.ORGANIZER)

    @Test fun quickFillProtectsTheDraftWhenOpeningAnotherPdf() = checkDraft(Tool.QUICK_FILL)

    @Test fun formBuilderProtectsPlacedFieldsWhenOpeningAnotherPdf() = checkDraft(Tool.FORM_BUILDER)

    private fun checkDraft(tool: Tool) {
        PDFBoxResourceLoader.init(app)
        val source = File.createTempFile("draft_exit", ".pdf", app.cacheDir)
        PDDocument().use { doc ->
            doc.addPage(PDPage())
            doc.save(source)
        }
        val prefs = app.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val preferredFolder = prefs.getString(OutputPolicy.DIRECTORY_KEY, null)
        prefs.edit().remove(OutputPolicy.DIRECTORY_KEY).commit()
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        lateinit var model: MainViewModel
        var openRequests = 0
        var exportRequests = 0
        var backRequests = 0
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int,
                    contract: ActivityResultContract<I, O>,
                    input: I,
                    options: ActivityOptionsCompat?
                ) {
                    when (contract) {
                        is ActivityResultContracts.OpenDocument -> openRequests++
                        is ActivityResultContracts.OpenDocumentTree -> exportRequests++
                        else -> error("Unexpected document contract")
                    }
                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }

        fun clickText(resource: Int) = compose.onNodeWithText(app.getString(resource)).performClick()
        fun clickIcon(resource: Int) = compose.onNodeWithContentDescription(app.getString(resource)).performClick()

        try {
            compose.runOnUiThread { model = MainViewModel(app).also { store.put("document-draft", it) } }
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    MaterialTheme {
                        if (visible.value) {
                            val uri = Uri.fromFile(source)
                            when (tool) {
                                Tool.ORGANIZER -> PageOrganizerScreen(model, uri) { backRequests++ }
                                Tool.QUICK_FILL -> QuickFillSignScreen(model, uri) { backRequests++ }
                                Tool.FORM_BUILDER -> FormBuilderScreen(uri) { backRequests++ }
                            }
                        }
                    }
                }
            }
            val editLabel = if (tool == Tool.ORGANIZER) app.getString(R.string.action_rotate_page)
                else app.getString(R.string.reader_page_content_desc, 1)
            compose.waitUntil(45_000) {
                compose.onAllNodesWithContentDescription(editLabel).fetchSemanticsNodes().isNotEmpty()
            }
            val edit = compose.onNodeWithContentDescription(editLabel)
            if (tool == Tool.ORGANIZER) edit.performClick() else edit.performTouchInput { click(center) }
            if (tool == Tool.FORM_BUILDER) {
                val name = app.getString(R.string.form_builder_field_name_label)
                // The canvas waits for a possible double tap before opening the placement dialog.
                val nameInput = hasSetTextAction() and hasText(name)
                compose.waitUntil(10_000) {
                    compose.onAllNodes(nameInput).fetchSemanticsNodes().size == 1
                }
                compose.onNode(nameInput).performTextReplacement("Customer")
                clickText(R.string.form_builder_action_add)
            }

            fun expectDraft() {
                if (tool == Tool.FORM_BUILDER) compose.onNodeWithText(app.getString(R.string.clear_all)).assertExists()
                else compose.onNodeWithContentDescription(app.getString(R.string.action_undo)).assertIsEnabled()
            }

            clickIcon(R.string.select_pdf)
            clickText(R.string.dialog_unsaved_continue)
            compose.runOnIdle { assertEquals(0, openRequests) }
            expectDraft()

            clickIcon(R.string.desc_back)
            clickText(R.string.dialog_unsaved_save)
            compose.runOnIdle {
                assertEquals(1, exportRequests)
                assertEquals(0, backRequests)
            }

            clickIcon(R.string.select_pdf)
            clickText(R.string.dialog_unsaved_discard)
            compose.runOnIdle { assertEquals(1, openRequests) }
            expectDraft()

            clickIcon(R.string.desc_back)
            clickText(R.string.dialog_unsaved_discard)
            compose.runOnIdle { assertEquals(1, backRequests) }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnUiThread { store.clear() }
            prefs.edit().putString(OutputPolicy.DIRECTORY_KEY, preferredFolder).commit()
            source.delete()
        }
    }
}
