package com.pdfchemy.app.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.core.app.ActivityOptionsCompat
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.OutputPolicy
import com.pdfchemy.app.logic.SavedScanStore
import com.pdfchemy.app.utils.FileUtils
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class SavedScanManagementTest {
    @get:Rule val compose = createComposeRule()
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val store = SavedScanStore(context)

    private fun source(): File {
        PDFBoxResourceLoader.init(context)
        return File.createTempFile("capture_", ".pdf", context.cacheDir).also { file ->
            PDDocument().use { document ->
                document.addPage(PDPage())
                document.save(file)
            }
        }
    }

    @Test fun limitedSpaceInvalidNamesAndFailedExportPreserveOnlyTheOriginal() = runBlocking<Unit> {
        val file = source()
        val target = File.createTempFile("scan_copy_", ".pdf", context.cacheDir)
        val unused = File.createTempFile("no_scan_", ".pdf", context.cacheDir)
        val original = store.save(Uri.fromFile(file), "scan_")
        val dir = File(context.filesDir, "scans")
        try {
            val before = dir.listFiles()!!.associate { it.name to it.length() }
            val limited = SavedScanStore(context, before.values.sum() + file.length() - 1)
            assertTrue(runCatching { limited.save(Uri.fromFile(file), "scan_") }.isFailure)
            assertEquals(before, dir.listFiles()!!.associate { it.name to it.length() })
            for (bad in listOf("../x.pdf", "X/Y", "", ".pdf", "file\u202Etxt", "a".repeat(220))) {
                assertTrue(runCatching { store.rename(original.id, bad) }.isFailure)
            }
            val renamed = store.rename(original.id, "Report 0042")
            assertEquals(original.id, renamed.id)
            assertEquals("Report 0042.pdf", FileUtils.getFileName(context, renamed.uri))
            assertEquals(file.length(), renamed.bytes)
            assertEquals(renamed, SavedScanStore(context).list().single { it.id == original.id })
            target.writeText("existing")
            assertTrue(runCatching { store.export(original.id, Uri.fromFile(target)) }.isFailure)
            assertEquals("existing", target.readText())
            assertArrayEquals(file.readBytes(), context.contentResolver.openInputStream(original.uri)!!.use { it.readBytes() })
            store.delete(original.id)
            assertTrue(runCatching { store.rename(original.id, "Missing") }.isFailure)
            val fresh = Uri.fromFile(unused)
            OutputPolicy.registerFreshCopy(fresh)
            assertTrue(runCatching { store.export(original.id, fresh) }.isFailure)
            assertFalse(unused.exists())
            assertFalse(OutputPolicy.isFreshCopy(fresh))
        } finally {
            if (store.list().any { it.id == original.id }) store.delete(original.id)
            file.delete()
            target.delete()
            unused.delete()
        }
    }

    @Test fun renameRecreateCancelExportCopyAndConfirmRemoval() {
        val prefs = context.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val previous = prefs.getString(OutputPolicy.DIRECTORY_KEY, null)
        val base = Uri.parse("content://com.pdfchemy.app.security.batchfixture")
        val resolver = context.contentResolver
        resolver.call(base, "configure", null, Bundle())
        val tree = DocumentsContract.buildTreeDocumentUri(base.authority!!, "root")
        val copy = DocumentsContract.buildDocumentUriUsingTree(tree, "doc_1")
        val file = source()
        val scan = runBlocking { store.save(Uri.fromFile(file), "manage_") }
        val name = "Report " + scan.id.take(8)
        var requests = 0
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(code: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                assertTrue(contract is ActivityResultContracts.OpenDocumentTree)
                requests++
                val cancel = requests == 1
                dispatchResult(code, if (cancel) Activity.RESULT_CANCELED else Activity.RESULT_OK,
                    Intent().setData(if (cancel) null else tree))
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val restoration = StateRestorationTester(compose)
        fun waitFor(label: String) = compose.waitUntil(20_000) {
            compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
        }
        fun click(id: Int) = compose.onNodeWithText(context.getString(id)).performClick()
        fun menu(label: String, action: Int) {
            waitFor(label)
            compose.onNode(hasContentDescription(context.getString(R.string.desc_more_options)) and
                hasAnyAncestor(hasText(label))).performClick()
            click(action)
        }
        try {
            prefs.edit().remove(OutputPolicy.DIRECTORY_KEY).commit()
            restoration.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    MaterialTheme { SavedScansScreen(onOpen = { fail("Unexpected open") }, onBack = {}) }
                }
            }
            menu(scan.name, R.string.scan_rename)
            compose.onNode(hasSetTextAction()).performTextReplacement(name)
            click(R.string.save)
            val renamed = "$name.pdf"
            waitFor(renamed)
            restoration.emulateSavedInstanceStateRestore()
            menu(renamed, R.string.btn_export_pdf)
            compose.waitForIdle()
            assertEquals(1, requests)
            assertEquals(0, resolver.call(base, "status", null, null)!!.getInt("createdCount"))
            menu(renamed, R.string.btn_export_pdf)
            compose.waitUntil(30_000) {
                resolver.call(base, "status", null, null)!!.getInt("createdCount") == 1 && !OutputPolicy.isFreshCopy(copy) &&
                    runCatching { resolver.openInputStream(copy)!!.use { it.readBytes().contentEquals(file.readBytes()) } }.getOrDefault(false)
            }
            assertEquals(2, requests)
            menu(renamed, R.string.desc_delete)
            click(R.string.cancel)
            waitFor(renamed)
            assertArrayEquals(file.readBytes(), resolver.openInputStream(scan.uri)!!.use { it.readBytes() })
            menu(renamed, R.string.desc_delete)
            click(R.string.desc_delete)
            compose.waitUntil(20_000) { compose.onAllNodesWithText(renamed).fetchSemanticsNodes().isEmpty() }
            assertTrue(runBlocking { store.list().none { it.id == scan.id } })
            assertArrayEquals(file.readBytes(), resolver.openInputStream(copy)!!.use { it.readBytes() })
        } finally {
            runBlocking { if (store.list().any { it.id == scan.id }) store.delete(scan.id) }
            file.delete()
            prefs.edit().apply {
                if (previous == null) remove(OutputPolicy.DIRECTORY_KEY) else putString(OutputPolicy.DIRECTORY_KEY, previous)
            }.commit()
        }
    }
}
