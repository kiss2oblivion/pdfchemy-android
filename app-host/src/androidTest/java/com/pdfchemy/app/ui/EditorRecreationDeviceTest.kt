package com.pdfchemy.app.ui

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.setContent
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.OutputPolicy
import com.pdfchemy.app.logic.PdfEditor
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class EditorRecreationDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(
        effectContext = kotlinx.coroutines.test.StandardTestDispatcher()
    )
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun writeFixture(file: File, blue: Boolean) {
        PDDocument().use { pdf ->
            val page = PDPage(PDRectangle(400f, 600f)).also(pdf::addPage)
            PDPageContentStream(pdf, page).use { cs ->
                if (blue) cs.setNonStrokingColor(0, 0, 255) else cs.setNonStrokingColor(255, 0, 0)
                cs.addRect(150f, 250f, 100f, 100f)
                cs.fill()
            }
            pdf.save(file)
        }
    }

    @Test fun recreationKeepsAcceptedSnapshotWhenOriginalUriChanges() {
        PDFBoxResourceLoader.init(app)
        val input = File.createTempFile("mutable_editor", ".pdf", app.cacheDir)
        val prefs = app.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val previous = prefs.getString(OutputPolicy.DIRECTORY_KEY, null)
        val source = Uri.fromFile(input)
        val provider = Uri.parse("content://com.pdfchemy.app.security.batchfixture")
        val tree = DocumentsContract.buildTreeDocumentUri(provider.authority!!, "root")
        val visible = mutableStateOf(true)
        var requests = 0
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?
                ) {
                    assertTrue(contract is ActivityResultContracts.OpenDocumentTree)
                    requests++
                    dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(tree))
                }
            }
        }
        try {
            prefs.edit().remove(OutputPolicy.DIRECTORY_KEY).commit()
            app.contentResolver.call(provider, "configure", null, null)
            app.contentResolver.call(provider, "release", null, null)
            writeFixture(input, blue = true)
            val scenario = compose.activityRule.scenario
            val save = app.getString(R.string.save)
            lateinit var model: MainViewModel
            fun attach() {
                scenario.onActivity { activity ->
                    model = ViewModelProvider(activity)[MainViewModel::class.java]
                    activity.setContent {
                        CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                            MaterialTheme { if (visible.value) PdfEditorScreen(model, source) { visible.value = false } }
                        }
                    }
                }
                compose.waitUntil(60_000) { compose.onNodeWithText(save).isDisplayed() }
                compose.onNodeWithText(input.name).assertIsDisplayed()
                scenario.onActivity {
                    assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                }
            }
            attach()
            val snapshot = File(app.cacheDir, "staged").listFiles().orEmpty().map { Uri.fromFile(it) }
                .single { DocumentStager.originalSourceFor(it) == source && DocumentStager.isLeased(it) }
            compose.onNodeWithContentDescription(app.getString(R.string.action_rotate)).performClick()
            val acceptedId = compose.runOnIdle {
                assertTrue(model.editorSession.isDirty)
                requireNotNull(model.editorSnapshotId)
            }
            val edits = model.editorSession.getModifications()
            // Simulate the external provider replacing its bytes without changing its URI or page count.
            writeFixture(input, blue = false)
            val replacement = input.readBytes()
            scenario.recreate()
            attach()
            compose.runOnIdle {
                assertTrue("Recreation switched the editor to another document", model.editorSnapshotId == acceptedId)
                assertTrue(model.editorSession.isDirty)
                assertEquals(edits, model.editorSession.getModifications())
                assertTrue(DocumentStager.isLeased(snapshot))
            }
            compose.onNodeWithText(save).assertIsEnabled().performClick()
            compose.waitUntil(60_000) { !model.editorSession.isDirty }
            compose.runOnIdle { assertEquals(1, requests) }
            val output = DocumentsContract.buildDocumentUriUsingTree(tree, "doc_1")
            runBlocking {
                assertEquals(1, PdfEditor.getPageCount(app, output))
                val bitmap = requireNotNull(PdfEditor.renderPageBitmap(app, output, 0, 600))
                try {
                    assertTrue("Draft rotation missing", bitmap.width > bitmap.height)
                    val mark = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                    assertTrue("Wrong document exported", Color.blue(mark) > 200 && Color.red(mark) < 30)
                } finally { bitmap.recycle() }
            }
            compose.onNodeWithContentDescription(app.getString(R.string.desc_back)).performClick()
            compose.waitUntil(10_000) { !visible.value && DocumentStager.stagedFor(snapshot) == null }
            assertArrayEquals(replacement, input.readBytes())
        } finally {
            compose.runOnUiThread { visible.value = false }
            compose.waitForIdle()
            prefs.edit().putString(OutputPolicy.DIRECTORY_KEY, previous).commit()
            input.delete()
        }
    }
}
