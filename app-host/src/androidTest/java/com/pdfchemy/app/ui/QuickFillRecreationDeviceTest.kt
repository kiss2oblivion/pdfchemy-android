package com.pdfchemy.app.ui

import android.app.Activity
import android.app.Application
import android.content.Context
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
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.OutputPolicy
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class QuickFillRecreationDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(
        effectContext = kotlinx.coroutines.test.StandardTestDispatcher()
    )
    private val app = ApplicationProvider.getApplicationContext<Application>()

    private fun withPreferredFolder(block: () -> Unit) {
        val prefs = app.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val old = prefs.getString(OutputPolicy.DIRECTORY_KEY, null)
        val tree = DocumentsContract.buildTreeDocumentUri("com.pdfchemy.app.security.batchfixture", "root")
        prefs.edit().putString(OutputPolicy.DIRECTORY_KEY, tree.toString()).commit()
        try {
            block()
        } finally {
            prefs.edit().putString(OutputPolicy.DIRECTORY_KEY, old).commit()
        }
    }

    @Test fun recreationDuringSaveDialogPreservesDraftAndReleasesExit() = withPreferredFolder {
        PDFBoxResourceLoader.init(app)
        val input = File.createTempFile("draft_recreate", ".pdf", app.cacheDir)
        try {
            PDDocument().use { pdf -> pdf.addPage(PDPage()); pdf.save(input) }
            val original = input.readBytes()
            val scenario = compose.activityRule.scenario
            var exits = 0
            lateinit var model: MainViewModel
            val label = app.getString(R.string.reader_page_content_desc, 1)
            fun attach() {
                scenario.onActivity { activity ->
                    model = ViewModelProvider(activity)[MainViewModel::class.java]
                    activity.setContent {
                        MaterialTheme { QuickFillSignScreen(model, Uri.fromFile(input)) { exits++ } }
                    }
                }
                compose.waitUntil(45_000) {
                    compose.onAllNodesWithContentDescription(label).fetchSemanticsNodes().isNotEmpty()
                }
                scenario.onActivity {
                    assertTrue(it.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                }
            }

            attach()
            compose.onNodeWithContentDescription(label).performTouchInput { click(center) }
            val back = app.getString(R.string.desc_back)
            compose.onNodeWithContentDescription(back).performClick()
            compose.onNodeWithText(app.getString(R.string.dialog_unsaved_save)).performClick()
            compose.onNodeWithText(app.getString(R.string.dialog_save_copy_title)).assertExists()
            val owner = compose.runOnIdle { requireNotNull(model.quickFillDraft?.save).document }
            val changes = owner.session.getModifications()
            assertTrue(changes.isNotEmpty())
            scenario.recreate()
            attach()
            compose.runOnIdle {
                val draft = requireNotNull(model.quickFillDraft)
                assertSame(owner, draft.ready)
                assertTrue(owner.session.isDirty)
                assertEquals(changes, owner.session.getModifications())
                assertEquals(0, exits)
                assertTrue("A vanished folder dialog left a pending save", draft.save == null)
            }
            compose.onNodeWithContentDescription(back).assertIsEnabled().performClick()
            compose.onNodeWithText(app.getString(R.string.dialog_unsaved_discard)).performClick()
            compose.runOnIdle { assertEquals(1, exits) }
            assertArrayEquals(original, input.readBytes())
        } finally {
            input.delete()
        }
    }

    @Test fun previousFolderDialogCannotConsumeNextSaveWithSameName() = withPreferredFolder {
        var requests = 0
        var results = 0
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(
                    requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?
                ) {
                    assertTrue(contract is ActivityResultContracts.OpenDocumentTree)
                    requests++
                    dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
                }
            }
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                MaterialTheme {
                    val creator = rememberPreferredDocumentCreator("application/pdf") {
                        assertNull(it)
                        results++
                    }
                    Button(onClick = { creator.launch("same.pdf") }) { Text("Begin save") }
                }
            }
        }
        val choose = app.getString(R.string.action_choose_folder)
        compose.onNodeWithText("Begin save").performClick()
        val previous = requireNotNull(compose.onNodeWithText(choose).fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        compose.onNodeWithText(choose).performClick()
        compose.runOnIdle { assertEquals(1, results) }
        compose.onNodeWithText("Begin save").performClick()
        compose.onNodeWithText(choose).assertExists()
        compose.runOnUiThread { previous() }
        compose.runOnIdle {
            assertEquals(1, requests)
            assertEquals(1, results)
        }
        compose.onNodeWithText(choose).performClick()
        compose.runOnIdle {
            assertEquals(2, requests)
            assertEquals(2, results)
        }
    }
}
