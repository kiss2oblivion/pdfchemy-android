package com.pdfchemy.app.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pdfchemy.app.R
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScanCameraRestorationTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun successfulCaptureAfterRestorationAppendsToExistingDraft() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = ViewModelStore()
        lateinit var model: MainViewModel
        var pendingRequestCode: Int? = null
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?
            ) {
                check(contract is ActivityResultContracts.TakePicture)
                val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                try {
                    image.eraseColor(Color.WHITE)
                    requireNotNull(app.contentResolver.openOutputStream(input as Uri)).use {
                        check(image.compress(Bitmap.CompressFormat.JPEG, 90, it))
                    }
                } finally {
                    image.recycle()
                }
                pendingRequestCode = requestCode
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        val restoration = StateRestorationTester(compose)
        fun finishCapture() = compose.runOnIdle {
            check(registry.dispatchResult(requireNotNull(pendingRequestCode), true))
            pendingRequestCode = null
        }
        fun awaitPage(page: Int, total: Int) {
            val label = app.getString(R.string.reader_page_indicator, page, total)
            compose.waitUntil(20_000) {
                compose.onAllNodesWithText(label).fetchSemanticsNodes().isNotEmpty()
            }
        }

        try {
            compose.runOnUiThread { model = MainViewModel(app).also { store.put("scan", it) } }
            restoration.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    MaterialTheme { ScanPdfScreen(model, onNavigateToTool = {}, onBack = {}) }
                }
            }
            compose.onNodeWithText(app.getString(R.string.action_local_camera_scan)).performClick()
            finishCapture()
            awaitPage(1, 1)
            compose.onNodeWithContentDescription(app.getString(R.string.desc_add_camera_page)).performClick()
            restoration.emulateSavedInstanceStateRestore()
            finishCapture()
            awaitPage(2, 2)

            // Keep a reference like the previous draw frame while the selected page changes.
            val pages = compose.runOnIdle { model.scanDraftPages.value.toList() }
            check(pages.size == 2)
            compose.onNodeWithText(app.getString(R.string.filter_original)).performClick()
            compose.onNodeWithContentDescription(app.getString(R.string.desc_delete_scanned_page)).performClick()
            awaitPage(1, 1)
            compose.runOnIdle {
                check(model.scanDraftPages.value.single() === pages.first())
                check(pages.none { it.isRecycled })
            }
            compose.onNodeWithContentDescription(app.getString(R.string.desc_back)).performClick()
            compose.runOnIdle {
                check(model.scanDraftPages.value.isEmpty())
                check(pages.none { it.isRecycled })
            }
            compose.waitForIdle()
        } finally {
            compose.runOnUiThread { store.clear() }
        }
    }
}
