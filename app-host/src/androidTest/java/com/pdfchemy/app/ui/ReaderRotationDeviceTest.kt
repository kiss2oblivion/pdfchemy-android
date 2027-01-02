package com.pdfchemy.app.ui

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.MainActivity
import com.pdfchemy.app.R
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ReaderRotationDeviceTest {
    @get:Rule val compose = createEmptyComposeRule(effectContext = StandardTestDispatcher())

    @Test fun rotateDuringPinchKeepsTheZoomedPageVisible() = exercise(recreate = false)
    @Test fun recreateDuringPinchReleasesTheOldReader() = exercise(recreate = true)

    private fun exercise(recreate: Boolean) {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val prefs = ctx.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val options = mapOf("pdf_reader_horizontal_scroll" to false, "pdf_reader_fit_page" to true,
            "pdf_reader_controls_hint_seen" to true)
        val old = prefs.all.filterKeys { it in options }
        val file = File.createTempFile("rotation_", ".pdf", ctx.cacheDir)
        try {
            prefs.edit().apply { options.forEach { (k, v) -> putBoolean(k, v) } }.commit()
            PDFBoxResourceLoader.init(ctx)
            PDDocument().use { pdf ->
                val first = PDPage(PDRectangle(600f, 600f)).also(pdf::addPage)
                PDPageContentStream(pdf, first).use {
                    it.setNonStrokingColor(1f, 0f, 0f)
                    it.addRect(225f, 205f, 30f, 30f)
                    it.fill()
                }
                repeat(3) { pdf.addPage(PDPage(PDRectangle(600f, 600f))) }
                pdf.save(file)
            }
            val original = file.readBytes()
            val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
            try {
                val uri = lease.document.uri
                val initial = DocumentStager.activeLeases(uri)
                val intent = Intent(ctx, MainActivity::class.java).putExtra("isScreenshotRun", true)
                ActivityScenario.launch<MainActivity>(intent).use { scenario ->
                    lateinit var activity: MainActivity
                    lateinit var view: View
                    lateinit var model: MainViewModel
                    val visible = mutableStateOf(true)
                    fun waitFor(label: String) = compose.waitUntil(30_000) {
                        runCatching { compose.onNodeWithContentDescription(label).assertIsDisplayed() }.isSuccess
                    }
                    val page = ctx.getString(R.string.reader_page_content_desc, 1)
                    val reset = ctx.getString(R.string.reader_reset_zoom_fmt, 5f)
                    fun attach() {
                        scenario.onActivity { host ->
                            activity = host
                            model = ViewModelProvider(host)[MainViewModel::class.java]
                            host.setContent {
                                val surface = LocalView.current
                                SideEffect { view = surface }
                                MaterialTheme {
                                    if (visible.value) PdfReaderScreen(model, uri, onBack = {
                                        model.exitReader()
                                        visible.value = false
                                    }, onNavigateToTool = { fail("Unexpected navigation") })
                                }
                            }
                        }
                        waitFor(page)
                    }
                    scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
                    compose.waitUntil(20_000) { ctx.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT }
                    attach()
                    val originalModel = model
                    val before = compose.runOnIdle { readerPageMark(view) }
                    // ReaderSession.render temporarily retains the same snapshot for every
                    // in-flight frame. First-page visibility does not drain adjacent renders.
                    fun checkOwners(stage: String, expected: Int): Int {
                        val observed = DocumentStager.activeLeases(uri)
                        android.util.Log.i("UiEvidence", "readerOwners stage=$stage first=$observed expected=$expected")
                        var count = observed
                        compose.waitUntil(15_000) {
                            count = DocumentStager.activeLeases(uri)
                            assertTrue("Lost a Reader owner at $stage", count >= expected)
                            count == expected
                        }
                        assertEquals(expected, count)
                        return count
                    }
                    // The fixture owns the initial lease. The model and the composition own one each.
                    assertEquals(1, initial)
                    val active = checkOwners("attached", initial + 2)
                    compose.onRoot().performTouchInput {
                        down(0, before.center - Offset(20f, 0f))
                        down(1, before.center + Offset(20f, 0f))
                        for (step in 1..20) {
                            val delta = Offset(20f + step * 5, 0f)
                            updatePointerTo(0, before.center - delta)
                            updatePointerTo(1, before.center + delta)
                            move(16L)
                        }
                    }
                    waitFor(reset)
                    assertTrue(compose.runOnIdle { readerPageMark(view).width } >= before.width * 4)
                    if (recreate) {
                        scenario.recreate()
                        // The disposed Reader must release its frame and composition leases
                        // before we attach a new one. Only the surviving model is still active.
                        checkOwners("detached", initial + 1)
                        attach()
                        assertSame(originalModel, model)
                        compose.onNodeWithContentDescription(reset).assertDoesNotExist()
                    } else {
                        scenario.onActivity { it.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
                        compose.waitUntil(20_000) { view.width > view.height }
                        scenario.onActivity { assertSame(activity, it) }
                        compose.onRoot().performTouchInput { cancel() }
                        waitFor(reset)
                        waitFor(page)
                        compose.waitForIdle()
                        val zoomed = compose.runOnIdle { readerPageMark(view) }
                        compose.onNodeWithContentDescription(reset).performClick()
                        compose.waitForIdle()
                        val normal = compose.runOnIdle { readerPageMark(view) }
                        val drift = (zoomed.center - normal.center).getDistance()
                        val factor = zoomed.width.toFloat() / normal.width
                        android.util.Log.i("UiEvidence", "rotated zoom=$factor driftPx=$drift")
                        assertTrue("Wrong page scale after rotation", kotlin.math.abs(factor - 5f) <= .25f)
                        assertTrue("Pinch position lost after rotation", drift <= 6f)
                    }
                    compose.runOnIdle {
                        assertEquals(uri, model.readerSourceUri)
                        assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                    }
                    assertEquals(active, checkOwners(if (recreate) "reattached" else "rotated", initial + 2))
                    compose.onRoot().performTouchInput { swipeUp() }
                    compose.waitUntil(20_000) {
                        compose.runOnIdle { model.readerPositions[uri.toString()]?.let { it.page > 0 || it.offset > 0 } == true }
                    }
                    compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
                    compose.waitUntil(15_000) { !visible.value && DocumentStager.activeLeases(uri) == initial }
                    assertEquals(initial, DocumentStager.activeLeases(uri))
                    android.util.Log.i("UiEvidence", "readerOwners stage=exit settled=$initial")
                    assertArrayEquals(original, file.readBytes())
                }
            } finally { lease.discard() }
        } finally {
            prefs.edit().apply {
                for (key in options.keys) {
                    val previous = old[key] as? Boolean
                    if (previous == null) remove(key) else putBoolean(key, previous)
                }
            }.commit()
            file.delete()
        }
    }
}
