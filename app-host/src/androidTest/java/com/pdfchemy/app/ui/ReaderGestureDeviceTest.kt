package com.pdfchemy.app.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.view.FrameMetrics
import android.view.Window
import java.util.concurrent.ConcurrentLinkedQueue
import android.view.View
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.pdfchemy.app.R
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

internal data class ReaderPageMark(val center: Offset, val width: Int)

// Locate the synthetic square in the composited view without saving any screen pixels.
internal fun readerPageMark(view: View): ReaderPageMark {
    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    try {
        view.draw(Canvas(bitmap))
        var left = bitmap.width
        var right = -1
        var top = bitmap.height
        var bottom = -1
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                val pixel = row[x]
                if (Color.red(pixel) > 225 && Color.green(pixel) < 30 && Color.blue(pixel) < 30) {
                    left = minOf(left, x)
                    right = maxOf(right, x)
                    top = minOf(top, y)
                    bottom = maxOf(bottom, y)
                }
            }
        }
        assertTrue("Missing page marker", right > left && bottom > top)
        return ReaderPageMark(Offset((left + right + 1) / 2f, (top + bottom + 1) / 2f), right - left + 1)
    } finally { bitmap.recycle() }
}

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ReaderGestureDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(effectContext = StandardTestDispatcher())

    private fun mark(view: View) = compose.runOnIdle { readerPageMark(view) }

    @Test fun portraitVerticalReaderKeepsPinchAndDoubleTapAnchored() = exercise(false)
    @Test fun landscapeHorizontalReaderKeepsPinchAndDoubleTapAnchored() = exercise(true)

    @Test fun zoomedHorizontalPanReachesBothPages() = exercise(false, LayoutDirection.Ltr)
    @Test fun zoomedHorizontalPanReachesBothPagesInRtl() = exercise(false, LayoutDirection.Rtl)

    @Test fun inPagePanKeepsTheZoomedMarkerUnderTheFinger() = exercise(false, measurePan = true)

    private fun measureInPagePan(view: View, initial: ReaderPageMark) {
        val window = compose.activity.window
        val samples = ConcurrentLinkedQueue<LongArray>()
        val thread = HandlerThread("ReaderPanMetrics").apply { start() }
        val fields = intArrayOf(FrameMetrics.TOTAL_DURATION, FrameMetrics.LAYOUT_MEASURE_DURATION,
            FrameMetrics.DRAW_DURATION, FrameMetrics.ANIMATION_DURATION)
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            samples.add(LongArray(fields.size) { metrics.getMetric(fields[it]) })
        }
        val surface = compose.onRoot()
        fun target(i: Int): Offset {
            val step = 8 - abs(i % 16 - 8)
            return initial.center + Offset(step * 14f, step * -7f)
        }
        try {
            surface.performTouchInput { advanceEventTime(500); down(target(0)) }
            compose.runOnIdle { window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper)) }
            for (i in 1..40) {
                surface.performTouchInput { moveTo(target(i), 24L) }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeByFrame()
                compose.waitForIdle()
            }
        } finally {
            compose.runOnUiThread { window.removeOnFrameMetricsAvailableListener(listener) }
            thread.quitSafely()
            thread.join(2000)
        }
        val held = mark(view)
        surface.performTouchInput { up() }
        val released = mark(view)
        val rows = samples.toList()
        if (rows.isNotEmpty()) {
            fun us(index: Int, p: Double) = rows.map { it[index] }.sorted()[((rows.size - 1) * p).toInt()] / 1000
            android.util.Log.i("UiEvidence", "inPagePan frames=${rows.size} slow=${rows.count { it[0] > 16_666_667 }} " +
                "p50=${us(0, .5)} p95=${us(0, .95)} layout=${us(1, .5)} draw=${us(2, .5)} anim=${us(3, .5)}")
        }
        for (marker in listOf(held, released)) {
            val drift = (marker.center - target(40)).getDistance()
            android.util.Log.i("UiEvidence", "inPagePan drift=$drift width=${marker.width}")
            assertTrue("Zoomed page did not follow the finger", drift <= 5f)
            assertTrue(abs(marker.width - initial.width) <= 3)
        }
    }

    private fun exercise(landscape: Boolean, panDirection: LayoutDirection? = null, measurePan: Boolean = false) {
        val rtl = panDirection == LayoutDirection.Rtl
        val requested = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        compose.activityRule.scenario.onActivity { it.requestedOrientation = requested }
        val orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        compose.waitUntil(20_000) { compose.activity.resources.configuration.orientation == orientation }
        val activity = compose.activity
        val prefs = activity.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val settings = mapOf("pdf_reader_horizontal_scroll" to (landscape || panDirection != null), "pdf_reader_fit_page" to true,
            "pdf_reader_controls_hint_seen" to true)
        val old = prefs.all.filterKeys { it in settings }
        val file = File.createTempFile("gesture_", ".pdf", activity.cacheDir)
        try {
            prefs.edit().apply { settings.forEach { (key, value) -> putBoolean(key, value) } }.commit()
            PDFBoxResourceLoader.init(activity)
            PDDocument().use { pdf ->
                val page = PDPage(PDRectangle(600f, 600f)).also(pdf::addPage)
                PDPageContentStream(pdf, page).use { cs ->
                    cs.setNonStrokingColor(1f, 0f, 0f)
                    val firstX = when (panDirection) {
                        null -> 225f
                        LayoutDirection.Ltr -> 105f
                        LayoutDirection.Rtl -> 465f
                    }
                    cs.addRect(firstX, 205f, 30f, 30f)
                    cs.fill()
                }
                val second = PDPage(PDRectangle(600f, 600f)).also(pdf::addPage)
                if (panDirection != null) PDPageContentStream(pdf, second).use { cs ->
                    // Distinguish the page reached by the gesture from a translated first page.
                    cs.setNonStrokingColor(1f, 0f, 0f)
                    cs.addRect(if (rtl) 90f else 450f, 190f, 60f, 60f)
                    cs.fill()
                }
                pdf.save(file)
            }
            val source = file.readBytes()
            val lease = DocumentStager.stageDocumentWithLease(activity, Uri.fromFile(file))
            val uri = lease.document.uri
            val retained = DocumentStager.activeLeases(uri)
            val model = compose.runOnUiThread { ViewModelProvider(activity)[MainViewModel::class.java] }
            val visible = mutableStateOf(true)
            lateinit var view: View
            fun waitFor(label: String) = compose.waitUntil(30_000) {
                runCatching { compose.onNodeWithContentDescription(label).assertIsDisplayed() }.isSuccess
            }
            fun back() = compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }
            try {
                compose.setContent {
                    val current = LocalView.current
                    SideEffect { view = current }
                    CompositionLocalProvider(LocalLayoutDirection provides (panDirection ?: LocalLayoutDirection.current)) {
                        MaterialTheme {
                            if (visible.value) PdfReaderScreen(model, uri, onBack = {
                                model.exitReader()
                                visible.value = false
                            }, onNavigateToTool = { fail("Unexpected navigation") })
                        }
                    }
                }
                val page = activity.getString(R.string.reader_page_content_desc, 1)
                waitFor(page)
                compose.runOnIdle {
                    assertTrue(activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
                    assertEquals(uri, model.readerSourceUri)
                }
                val start = mark(view)
                fun verifyZoom(scale: Float) {
                    val actual = mark(view)
                    val shift = (actual.center - start.center).getDistance()
                    val factor = actual.width.toFloat() / start.width
                    android.util.Log.i("UiEvidence", "horizontal=$landscape zoom=$scale factor=$factor driftPx=$shift")
                    assertTrue("Focal point shifted", shift <= 5f)
                    assertTrue("Unexpected on-screen scale", abs(factor - scale) <= .25f)
                }
                compose.onRoot().performTouchInput { doubleClick(start.center) }
                waitFor(activity.getString(R.string.reader_reset_zoom_fmt, 2.5f))
                verifyZoom(2.5f)
                if (measurePan) measureInPagePan(view, mark(view))
                if (panDirection != null) {
                    fun panTo(index: Int, expectedFactor: Float) {
                        repeat(6) {
                            compose.onRoot().performTouchInput {
                                advanceEventTime(500)
                                if ((index == 1) != rtl) swipeLeft() else swipeRight()
                            }
                            compose.waitForIdle()
                        }
                        val position = compose.runOnIdle { model.readerPositions[uri.toString()] }
                        android.util.Log.i("UiEvidence",
                            "readerPan rtl=$rtl target=$index page=${position?.page} offset=${position?.offset}")
                        assertEquals("Zoomed pan stopped at page edge", index, position?.page)
                        waitFor(activity.getString(R.string.reader_page_content_desc, index + 1))
                        waitFor(activity.getString(R.string.reader_reset_zoom_fmt, 2.5f))
                        val factor = mark(view).width.toFloat() / start.width
                        android.util.Log.i("UiEvidence", "readerPan rtl=$rtl page=$index markerFactor=$factor")
                        assertTrue("Wrong page or zoom after pan", abs(factor - expectedFactor) <= .35f)
                    }
                    panTo(1, 5f)
                    panTo(0, 2.5f)
                }
                back()
                compose.waitForIdle()
                verifyZoom(1f)
                compose.onRoot().performTouchInput {
                    advanceEventTime(500)
                    down(0, start.center - Offset(20f, 0f))
                    down(1, start.center + Offset(20f, 0f))
                    for (step in 1..20) {
                        val delta = Offset(20f + step * 5, 0f)
                        updatePointerTo(0, start.center - delta)
                        updatePointerTo(1, start.center + delta)
                        move(16L)
                    }
                    up(1)
                    up(0)
                }
                val reset = activity.getString(R.string.reader_reset_zoom_fmt, 5f)
                waitFor(reset)
                verifyZoom(5f)
                compose.onNodeWithContentDescription(reset).performClick()
                compose.waitForIdle()
                verifyZoom(1f)
                compose.onRoot().performTouchInput {
                    advanceEventTime(500)
                    click(start.center)
                }
                waitFor(activity.getString(R.string.desc_more_options))
                compose.onRoot().performTouchInput {
                    advanceEventTime(500)
                    click(center)
                }
                waitFor(activity.getString(R.string.reader_page_indicator, 1, 2))
                back()
                compose.waitUntil(15_000) { !visible.value && DocumentStager.activeLeases(uri) == retained }
                assertArrayEquals(source, file.readBytes())
            } finally {
                compose.runOnUiThread { visible.value = false; model.exitReader() }
                compose.waitForIdle()
                lease.discard()
            }
        } finally {
            prefs.edit().apply {
                for (key in settings.keys) {
                    val previous = old[key] as? Boolean
                    if (previous == null) remove(key) else putBoolean(key, previous)
                }
            }.commit()
            file.delete()
        }
    }
}
