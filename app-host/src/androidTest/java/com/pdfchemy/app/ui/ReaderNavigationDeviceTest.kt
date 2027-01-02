package com.pdfchemy.app.ui

import android.app.Activity
import android.app.Application
import android.content.Intent
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.MainApp
import com.pdfchemy.app.R
import com.pdfchemy.app.utils.DocumentIdentity
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ReaderNavigationDeviceTest {
    @get:Rule val compose = createComposeRule(effectContext = StandardTestDispatcher())

    // Release with a stationary pointer. A fling in the modal sheet can consume
    // the next tap even after the nested row has entered the semantics tree.
    private fun TouchInjectionScope.dragUp(start: Offset, distance: Float) {
        down(start)
        for (i in 1..12) moveTo(start - Offset(0f, distance * i / 12f), 16L)
        repeat(8) { moveTo(start - Offset(0f, distance), 20L) }
        up()
    }

    @Test fun incomingPdfBatchStagesAndShowsEverySharedDocument() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val previousVanguard = prefs.all["vanguard_enabled"] as? Boolean
        val store = ViewModelStore()
        PDFBoxResourceLoader.init(app)
        val first = java.io.File.createTempFile("first_shared_", ".pdf", app.cacheDir)
        val second = java.io.File.createTempFile("second_shared_", ".pdf", app.cacheDir)
        val bytes = fixture()
        first.writeBytes(bytes)
        second.writeBytes(bytes)
        val incoming = MutableStateFlow<com.pdfchemy.app.IncomingPdfBatch?>(
            com.pdfchemy.app.IncomingPdfBatch(listOf(Uri.fromFile(first), Uri.fromFile(second)))
        )
        lateinit var model: MainViewModel
        try {
            compose.runOnUiThread {
                model = MainViewModel(app).also { store.put("share-multiple", it) }
                model.setVanguardEnabled(true)
            }
            compose.setContent {
                MaterialTheme { MainApp(viewModel = model, incomingPdfBatchState = incoming, isScreenshotRun = true) }
            }
            compose.waitUntil(60000) { model.selectedFiles.value.size == 2 }
            assertEquals(listOf(first.name, second.name), model.selectedFiles.value.map { it.name })
            assertTrue(model.selectedFiles.value.all { DocumentStager.isTrustedStagedCapability(app, it.uri) })
            val showFiles = app.getString(R.string.action_view_files)
            compose.waitUntil(10000) { compose.onAllNodesWithText(showFiles).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(showFiles).performScrollTo().performClick()
            compose.onNodeWithText(first.name).performScrollTo().assertIsDisplayed()
            val nextFile = compose.onNodeWithText(second.name).performScrollTo()
            if (!nextFile.isDisplayed()) {
                // A clipped child of AnimatedVisibility may have zero bounds.
                // Drag from the first visible row instead of targeting the clipped one.
                compose.onNodeWithText(first.name).performTouchInput {
                    dragUp(center, 130f * app.resources.displayMetrics.density)
                }
                compose.waitForIdle()
            }
            try { nextFile.assertIsDisplayed() } finally { compose.evidence("incoming", first, second) }
        } finally {
            compose.runOnUiThread { store.clear() }
            prefs.edit().apply {
                if (previousVanguard == null) remove("vanguard_enabled") else putBoolean("vanguard_enabled", previousVanguard)
            }.commit()
            first.delete()
            second.delete()
        }
    }

    @Test fun printedLabelsAndSubmittedSearchRestoreOnReaderEntry() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        PDFBoxResourceLoader.init(app)
        val source = DocumentStager.stageStream(app, fixture(withPageLabels = true).inputStream(), "pdf")
        val incoming = MutableStateFlow<Uri?>(source.uri)
        val store = ViewModelStore()
        lateinit var model: MainViewModel
        try {
            compose.runOnUiThread {
                model = MainViewModel(app).also { store.put("restore-reader-search", it) }
                model.readerSearchSession = MainViewModel.ReaderSearchSession(
                    source.uri, "needle", submitted = true, matchIndex = 1
                )
            }
            compose.setContent {
                MaterialTheme { MainApp(viewModel = model, incomingPdfUriState = incoming, isScreenshotRun = true) }
            }
            val printedLabel = app.getString(R.string.reader_page_label_indicator, "ii", 2, 3)
            compose.waitUntil(90000) { compose.onAllNodesWithText(printedLabel).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(printedLabel).assertIsDisplayed()
            compose.onNodeWithText("2/2").assertIsDisplayed()
            compose.onNodeWithContentDescription(app.getString(R.string.reader_submit_search)).assertIsDisplayed()
        } finally {
            compose.runOnUiThread { store.clear() }
            DocumentStager.release(source)
        }
    }

    @Test fun bookmarksThumbnailsSearchAndScreenAwakeWorkInTheReader() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val prefs = app.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val preferenceKeys = setOf("vanguard_enabled", "pdf_reader_keep_awake")
        val previous = prefs.all.filterKeys { it in preferenceKeys }
        PDFBoxResourceLoader.init(app)
        val staged = DocumentStager.stageStream(app, fixture().inputStream(), "pdf")
        val documentId = DocumentIdentity.getOrMigrateDocumentId(app, staged.uri, staged)
        val previousBookmarks = DocumentIdentity.getSavedBookmarks(app, documentId)
        val outline = kotlinx.coroutines.runBlocking {
            com.pdfchemy.app.logic.PdfOutlineReader.loadReflowDocument(app, staged.uri, includeSections = false)
        }
        val rows = com.pdfchemy.app.logic.ReaderNavigation.flattenOutline(outline.bookmarks)
        assertEquals(listOf(0, 1, 2, 3), rows.map { it.depth })
        assertEquals(listOf(1, 2, 2, 2), rows.map { it.bookmark.pageNumber })
        assertEquals("Nested chapter", rows.last().bookmark.title)
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        val incoming = MutableStateFlow<Uri?>(staged.uri)
        lateinit var model: MainViewModel
        lateinit var rootView: View

        fun expectText(label: String) {
            compose.waitUntil(30_000) { compose.onAllNodesWithText(label).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithText(label).assertIsDisplayed()
        }

        try {
            prefs.edit().remove("pdf_reader_keep_awake").commit()
            DocumentIdentity.saveBookmarks(app, documentId, emptySet())
            compose.runOnUiThread {
                model = MainViewModel(app).also { store.put("reader-navigation", it) }
                model.setVanguardEnabled(true)
                model.readerPositions[staged.uri.toString()] = MainViewModel.ReaderPosition(0, 0)
            }
            compose.setContent {
                MaterialTheme {
                    val view = LocalView.current
                    SideEffect { rootView = view.rootView }
                    val night = Configuration(LocalConfiguration.current).apply {
                        uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or Configuration.UI_MODE_NIGHT_YES
                    }
                    CompositionLocalProvider(LocalConfiguration provides night) {
                        if (visible.value) MainApp(viewModel = model, incomingPdfUriState = incoming, isScreenshotRun = true)
                    }
                }
            }

            val first = app.getString(R.string.reader_page_indicator, 1, 3)
            // A cold emulator starts separate Vanguard workers for the incoming route and Reader.
            compose.waitUntil(90_000) {
                runCatching { compose.onNodeWithContentDescription(first).assertIsDisplayed() }.isSuccess
            }
            val page = app.getString(R.string.reader_page_content_desc, 1)
            compose.waitUntil(30_000) {
                runCatching { compose.onNodeWithContentDescription(page).assertIsDisplayed() }.isSuccess
            }
            val pixels = compose.runOnIdle {
                Bitmap.createBitmap(rootView.width, rootView.height, Bitmap.Config.ARGB_8888).also {
                    rootView.draw(android.graphics.Canvas(it))
                }
            }
            var red = 0
            var green = 0
            for (y in 0 until pixels.height step 8) {
                for (x in 0 until pixels.width step 8) {
                    val color = pixels.getPixel(x, y)
                    if (android.graphics.Color.red(color) > 240 && android.graphics.Color.green(color) < 15 && android.graphics.Color.blue(color) < 15) red++
                    if (android.graphics.Color.green(color) > 240 && android.graphics.Color.red(color) < 15 && android.graphics.Color.blue(color) < 15) green++
                }
            }
            pixels.recycle()
            assertTrue("PDF vector artwork retains its red fill in dark mode", red > 25)
            assertTrue("Embedded bitmap retains its green pixels in dark mode", green > 25)
            compose.onNodeWithContentDescription(first).performClick()
            expectText(first)
            compose.runOnIdle { assertFalse(rootView.hasScreenAwakeRequest()) }

            compose.onNodeWithContentDescription(app.getString(R.string.desc_more_options)).performClick()
            compose.onNodeWithText(app.getString(R.string.reader_keep_screen_awake)).performClick()
            compose.runOnIdle { assertTrue(rootView.hasScreenAwakeRequest()) }

            compose.onNodeWithContentDescription(app.getString(R.string.reader_navigation_title)).performClick()
            compose.onNodeWithText(app.getString(R.string.reader_save_page)).performClick()
            expectText(app.getString(R.string.reader_remove_saved_page))
            assertEquals(setOf(0), DocumentIdentity.getSavedBookmarks(app, documentId))
            compose.evidence("toc")
            val nested = compose.onNodeWithText("Nested chapter")
            if (!nested.isDisplayed()) {
                val sheet = hasScrollToIndexAction() and hasAnyDescendant(
                    hasText(app.getString(R.string.reader_remove_saved_page))
                )
                compose.onNode(sheet).performTouchInput {
                    dragUp(Offset(center.x, height * .80f), height * .42f)
                }
                // The test dispatcher can leave the list's end-drag coroutine queued
                // even though the newly visible row already has stable bounds.
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
                compose.evidence("toc-scrolled")
            }
            nested.assertIsDisplayed()
            compose.onNodeWithText("Nested chapter", useUnmergedTree = true)
                .performTouchInput { click(center) }
            compose.evidence("toc-tapped")
            val second = app.getString(R.string.reader_page_indicator, 2, 3)
            try { expectText(second) } finally { compose.evidence("toc-jump") }

            compose.onNodeWithText(second).performClick()
            compose.onNodeWithText(app.getString(R.string.reader_page_thumbnails)).performClick()
            compose.waitUntil(30_000) {
                compose.onAllNodesWithTag("reader-thumbnail-2", useUnmergedTree = true)
                    .fetchSemanticsNodes().size == 1
            }
            compose.onNodeWithText(app.getString(R.string.reader_page_content_desc, 3)).performClick()
            expectText(app.getString(R.string.reader_page_indicator, 3, 3))
            compose.onNodeWithText(app.getString(R.string.reader_back_to_page, 2)).performClick()
            expectText(second)

            compose.onNodeWithContentDescription(app.getString(R.string.reader_action_search)).performClick()
            val query = compose.onNode(hasSetTextAction())
            query.performTextInput("needle")
            query.performImeAction()
            expectText("1/2")
            compose.onNodeWithContentDescription(app.getString(R.string.reader_search_results)).performClick()
            compose.onNodeWithText("Second needle").performClick()
            expectText("2/2")
            expectText(second)

            compose.runOnIdle { visible.value = false }
            compose.runOnIdle { assertFalse(rootView.hasScreenAwakeRequest()) }
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnUiThread { store.clear() }
            prefs.edit().apply {
                for (key in preferenceKeys) {
                    val oldValue = previous[key] as? Boolean
                    if (oldValue == null) remove(key) else putBoolean(key, oldValue)
                }
            }.commit()
            DocumentIdentity.saveBookmarks(app, documentId, previousBookmarks)
            DocumentStager.release(staged)
        }
    }

    @Test fun incomingComicOpensInConversionModeAndKeepsItsSourceAfterRestore() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val source = java.io.File.createTempFile("reader_comic_", ".cbz", app.cacheDir)
        val store = ViewModelStore()
        val restoration = androidx.compose.ui.test.junit4.StateRestorationTester(compose)
        val incoming = MutableStateFlow<Uri?>(Uri.fromFile(source))
        val visible = mutableStateOf(true)
        lateinit var model: MainViewModel

        fun expectReadyComic() {
            compose.waitUntil(60_000) {
                compose.onAllNodesWithText(source.name).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(app.getString(R.string.btn_convert_to_pdf)).assertIsEnabled()
        }
        try {
            java.util.zip.ZipOutputStream(source.outputStream()).use { zip ->
                zip.putNextEntry(java.util.zip.ZipEntry("page-1.png"))
                val page = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                try { check(page.compress(Bitmap.CompressFormat.PNG, 100, zip)) } finally { page.recycle() }
                zip.closeEntry()
            }
            compose.runOnUiThread { model = MainViewModel(app).also { store.put("comic-entry", it) } }
            restoration.setContent {
                if (visible.value) MainApp(viewModel = model, incomingPdfUriState = incoming, isScreenshotRun = true)
            }
            expectReadyComic()
            assertTrue(source.delete())
            restoration.emulateSavedInstanceStateRestore()
            expectReadyComic()
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnUiThread { store.clear() }
            source.delete()
        }
    }

    @Test fun dashboardReadingCardOpensTheFullscreenReader() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        PDFBoxResourceLoader.init(app)
        val staged = DocumentStager.stageStream(app, fixture().inputStream(), "pdf")
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry = object : ActivityResultRegistry() {
                override fun <I, O> onLaunch(code: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                    check(contract is ActivityResultContracts.OpenDocument)
                    dispatchResult(code, Activity.RESULT_OK, Intent().setData(staged.uri))
                }
            }
        }
        val store = ViewModelStore()
        val visible = mutableStateOf(true)
        lateinit var model: MainViewModel
        try {
            compose.runOnUiThread { model = MainViewModel(app).also { store.put("home-reader", it) } }
            compose.setContent {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    if (visible.value) MainApp(viewModel = model, isScreenshotRun = true)
                }
            }
            val card = app.getString(R.string.menu_read_pdf)
            compose.waitUntil(30_000) { compose.onAllNodesWithText(card).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(card).performClick()
            val indicator = app.getString(R.string.reader_page_indicator, 1, 3)
            compose.waitUntil(90_000) {
                runCatching { compose.onNodeWithContentDescription(indicator).assertIsDisplayed() }.isSuccess
            }
            compose.onNodeWithContentDescription(app.getString(R.string.reader_action_search)).assertDoesNotExist()
        } finally {
            compose.runOnIdle { visible.value = false }
            compose.waitForIdle()
            compose.runOnUiThread { store.clear() }
            DocumentStager.release(staged)
        }
    }

    private fun View.hasScreenAwakeRequest(): Boolean =
        keepScreenOn || this is ViewGroup && (0 until childCount).any { getChildAt(it).hasScreenAwakeRequest() }

    private fun fixture(withPageLabels: Boolean = false): ByteArray = ByteArrayOutputStream().use { output ->
        PDDocument().use { document ->
            repeat(3) { index ->
                val page = PDPage(PDRectangle(300f, 400f)).also(document::addPage)
                PDPageContentStream(document, page).use { stream ->
                    if (index == 0) {
                        stream.setNonStrokingColor(255, 0, 0)
                        stream.addRect(40f, 100f, 75f, 75f)
                        stream.fill()
                        val bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
                        bitmap.eraseColor(android.graphics.Color.GREEN)
                        stream.drawImage(LosslessFactory.createFromImage(document, bitmap), 150f, 100f, 75f, 75f)
                        bitmap.recycle()
                        stream.setNonStrokingColor(0, 0, 0)
                    }
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 16f)
                    stream.newLineAtOffset(30f, 300f)
                    stream.showText(if (index == 1) "First needle" else "Reader page ${index + 1}")
                    if (index == 1) {
                        stream.newLineAtOffset(0f, -100f)
                        stream.showText("Second needle")
                    }
                    stream.endText()
                }
            }
            if (withPageLabels) {
                val labels = com.tom_roush.pdfbox.pdmodel.common.PDPageLabels(document)
                val roman = com.tom_roush.pdfbox.pdmodel.common.PDPageLabelRange().apply { style = "r" }
                labels.setLabelItem(0, roman)
                document.documentCatalog.pageLabels = labels
            }
            val outline = PDDocumentOutline()
            document.documentCatalog.documentOutline = outline
            val chapter = PDOutlineItem().apply {
                title = "Chapter"
                destination = PDPageFitDestination().apply { page = document.getPage(0) }
            }
            var parent = chapter
            for (title in listOf("Part", "Section", "Nested chapter")) {
                val child = PDOutlineItem().apply {
                    this.title = title
                    destination = PDPageFitDestination().apply { page = document.getPage(1) }
                }
                parent.addLast(child)
                parent = child
            }
            outline.addLast(chapter)
            document.save(output)
        }
        output.toByteArray()
    }
}
