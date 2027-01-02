package com.pdfchemy.app.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import android.content.res.Configuration
import androidx.compose.ui.platform.LocalConfiguration
import android.provider.DocumentsContract
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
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

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class DocumentDraftExitDeviceTest {
    // Unconfined snapshot notifications can otherwise construct Android dialogs on the IO producer.
    @get:Rule val compose = createComposeRule(effectContext = kotlinx.coroutines.test.StandardTestDispatcher())
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private enum class Tool { ORGANIZER, QUICK_FILL, FORM_BUILDER }

    @Test fun organizerPreservesEditsWhenExportOrFileSelectionIsCancelled() = checkDraft(Tool.ORGANIZER)

    @Test fun quickFillProtectsTheDraftWhenOpeningAnotherPdf() = checkDraft(Tool.QUICK_FILL)

    @Test fun formBuilderProtectsPlacedFieldsWhenOpeningAnotherPdf() = checkDraft(Tool.FORM_BUILDER)

    @Test fun quickFillSavesOnlyTheAcceptedDocumentAndStartsReplacementClean() =
        checkDraft(Tool.QUICK_FILL, saveAndReplace = true)

    @Test fun failedDestinationDoesNotConsumeDraftOrRepeatExit() =
        checkDraft(Tool.QUICK_FILL, failDestination = true)

    private fun checkDraft(tool: Tool, saveAndReplace: Boolean = false, failDestination: Boolean = false) {
        PDFBoxResourceLoader.init(app)
        val source = File.createTempFile("draft_exit", ".pdf", app.cacheDir)
        PDDocument().use { doc ->
            doc.addPage(PDPage())
            doc.save(source)
        }
        val originalBytes = source.readBytes()
        val provider = Uri.parse("content://com.pdfchemy.app.security.batchfixture")
        val tree = DocumentsContract.buildTreeDocumentUri(provider.authority!!, "root")
        if (failDestination) {
            val options = android.os.Bundle().apply { putString("failCreationFor", "") }
            app.contentResolver.call(provider, "configure", null, options)
        }
        val replacement = if (saveAndReplace) {
            app.contentResolver.call(provider, "configure", null, null)
            app.contentResolver.call(provider, "release", null, null)
            File.createTempFile("blank_replacement", ".pdf", app.cacheDir).also { target ->
                PDDocument().use { doc ->
                    repeat(2) { doc.addPage(PDPage()) }
                    doc.save(target)
                }
            }
        } else null
        val replacementBytes = replacement?.readBytes()
        val prefs = app.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val preferredFolder = prefs.getString(OutputPolicy.DIRECTORY_KEY, null)
        prefs.edit().remove(OutputPolicy.DIRECTORY_KEY).commit()
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        val landscape = mutableStateOf(false)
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
                    if (replacement != null) {
                        val uri = if (contract is ActivityResultContracts.OpenDocument) Uri.fromFile(replacement) else tree
                        dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
                    } else if (failDestination && contract is ActivityResultContracts.OpenDocumentTree) {
                        dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(tree))
                    } else dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }

        fun clickText(resource: Int) = compose.onNodeWithText(app.getString(resource)).performClick()
        fun clickIcon(resource: Int) = compose.onNodeWithContentDescription(app.getString(resource)).performClick()

        try {
            compose.runOnUiThread { model = MainViewModel(app).also { store.put("document-draft", it) } }
            compose.setContent {
                val config = Configuration(LocalConfiguration.current).apply {
                    if (landscape.value) orientation = Configuration.ORIENTATION_LANDSCAPE
                }
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner, LocalConfiguration provides config) {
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

            if (failDestination) {
                val original = compose.runOnIdle { requireNotNull(model.quickFillDraft?.ready) }
                clickIcon(R.string.select_pdf)
                val button = compose.onNodeWithText(app.getString(R.string.dialog_unsaved_save))
                val click = requireNotNull(button.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action)
                // Deliver the old callback again before a new composition can remove it.
                compose.runOnUiThread { click(); click() }
                compose.waitUntil(30_000) { exportRequests == 1 && model.quickFillDraft?.save == null }
                compose.runOnIdle {
                    assertEquals(0, backRequests)
                    assertEquals(0, openRequests)
                    org.junit.Assert.assertSame(original, model.quickFillDraft?.ready)
                    assertTrue(original.session.isDirty)
                }
                expectDraft()
                clickIcon(R.string.desc_back)
                clickText(R.string.dialog_unsaved_discard)
                compose.runOnIdle {
                    assertEquals(1, backRequests)
                    assertEquals(0, openRequests)
                    assertEquals(1, exportRequests)
                }
                assertArrayEquals(originalBytes, source.readBytes())
                return
            }

            if (replacement != null) {
                val label = app.getString(R.string.quick_fill_action_save)
                val mark = "John Doe"
                compose.onNodeWithText(mark).assertExists()
                // MainActivity handles orientation changes in place.
                val original = compose.runOnIdle { requireNotNull(model.quickFillDraft?.ready) }
                for (value in listOf(true, false)) {
                    compose.runOnIdle { landscape.value = value }
                    compose.waitForIdle()
                    compose.runOnIdle { org.junit.Assert.assertSame(original, model.quickFillDraft?.ready) }
                    compose.onNodeWithText(mark).assertExists()
                }
                clickIcon(R.string.select_pdf)
                clickText(R.string.dialog_unsaved_save)
                val twoPages = app.getString(R.string.reader_page_indicator, 1, 2)
                compose.waitUntil(60_000) {
                    compose.onAllNodesWithText(twoPages).fetchSemanticsNodes().isNotEmpty()
                }
                compose.onNodeWithText(mark).assertDoesNotExist()
                org.junit.Assert.assertNull(com.pdfchemy.app.utils.DocumentStager.stagedFor(original.uri))
                compose.onNode(hasContentDescription(label) or hasText(label)).performClick()
                compose.waitUntil(60_000) {
                    exportRequests == 2 && model.quickFillDraft?.save == null
                }
                compose.runOnIdle {
                    assertEquals(1, openRequests)
                    assertEquals(0, backRequests)
                }
                kotlinx.coroutines.runBlocking {
                    for (n in 1..2) {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, "doc_$n")
                        assertEquals(n, com.pdfchemy.app.logic.PdfEditor.getPageCount(app, uri))
                        val bitmap = requireNotNull(com.pdfchemy.app.logic.PdfEditor.renderPageBitmap(app, uri, 0, 612))
                        try {
                            var ink = 0
                            for (y in bitmap.height * 2 / 5 .. bitmap.height * 3 / 5) {
                                for (x in bitmap.width * 2 / 5 .. bitmap.width * 4 / 5) {
                                    val pixel = bitmap.getPixel(x, y)
                                    if (android.graphics.Color.alpha(pixel) > 200 && android.graphics.Color.red(pixel) < 120) ink++
                                }
                            }
                            if (n == 1) assertTrue("Saved mark missing", ink > 10)
                            else assertEquals("First draft leaked into second export", 0, ink)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                }
                assertArrayEquals(originalBytes, source.readBytes())
                assertArrayEquals(replacementBytes, replacement.readBytes())
                return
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

            compose.evidence("open-cancel back=$backRequests open=$openRequests export=$exportRequests", source)
            clickIcon(R.string.desc_back)
            compose.evidence("back-click", source)
            clickText(R.string.dialog_unsaved_discard)
            compose.evidence("discarded back=$backRequests open=$openRequests export=$exportRequests", source)
            compose.runOnIdle { assertEquals(1, backRequests) }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnUiThread { store.clear() }
            prefs.edit().putString(OutputPolicy.DIRECTORY_KEY, preferredFolder).commit()
            if (failDestination) app.contentResolver.call(provider, "allowCreation", null, null)
            replacement?.delete()
            source.delete()
        }
    }
}
