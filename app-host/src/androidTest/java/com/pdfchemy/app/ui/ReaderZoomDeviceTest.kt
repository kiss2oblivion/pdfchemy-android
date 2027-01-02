package com.pdfchemy.app.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.BoundedPageBitmapCache
import com.pdfchemy.app.logic.ReaderRenderGate
import com.pdfchemy.app.logic.TextMatchOccurrence
import com.pdfchemy.app.sandbox.ReaderSession
import com.pdfchemy.app.security.ReaderRegion
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ReaderZoomDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(
        effectContext = kotlinx.coroutines.test.StandardTestDispatcher()
    )
    private val side = 600

    private fun fixture(file: File) {
        PDDocument().use { pdf ->
            val page = PDPage(PDRectangle(600f, 600f)).also(pdf::addPage)
            PDPageContentStream(pdf, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 4f)
                cs.newLineAtOffset(215f, 338f)
                repeat(6) {
                    cs.showText("0123456789 Reader small text ".repeat(3))
                    cs.newLineAtOffset(0f, -6f)
                }
                cs.endText()
                repeat(140) { cs.addRect(230f + it, 262f, .5f, 28f) }
                cs.fill()
            }
            pdf.save(file)
        }
    }

    private fun capture(view: View, origin: Offset) = compose.runOnIdle {
        Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888).also { pixels ->
            val canvas = Canvas(pixels)
            canvas.translate(-origin.x, -origin.y)
            view.draw(canvas)
        }
    }

    private fun difference(a: Bitmap, b: Bitmap, y0: Int, y1: Int, shift: Int = 0): Long {
        val x = IntArray(400)
        val y = IntArray(400)
        var error = 0L
        for (row in y0 until y1) {
            a.getPixels(x, 0, 400, 100 + shift, row, 400, 1)
            b.getPixels(y, 0, 400, 100, row, 400, 1)
            for (i in x.indices) error += abs(Color.red(x[i]) - Color.red(y[i]))
        }
        return error
    }

    @Test fun smallTextAndFineRulesMatchNativeRegionAtTwoAndFiveTimes() = verifyDetail()

    @Test fun panRetainsOverlappingDetailAtTwoTimes() = verifyDetail(panAt = 2)
    @Test fun panRetainsOverlappingDetailAtFiveTimes() = verifyDetail(panAt = 5)

    private fun verifyDetail(panAt: Int? = null) {
        val ctx = compose.activity
        PDFBoxResourceLoader.init(ctx)
        val source = File.createTempFile("fine", ".pdf", ctx.cacheDir)
        try {
            fixture(source)
            val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(source))
            val session = ReaderSession(ctx, lease.document.uri)
            val cache = BoundedPageBitmapCache()
            val gate = ReaderRenderGate()
            var origin = Offset.Zero
            lateinit var root: View
            val show = mutableStateOf(true)
            val zoom = mutableIntStateOf(2)
            val tiles = mutableStateOf(false)
            val highlight = mutableStateOf(false)
            val shift = mutableIntStateOf(0)
            val match = TextMatchOccurrence(0, "", "", RectF(), 4f, RectF(.48f, .495f, .52f, .505f))
            try {
                compose.setContent {
                    val size = with(LocalDensity.current) { side.toDp() }
                    val view = LocalView.current
                    SideEffect { root = view.rootView }
                    if (show.value) {
                        val z = zoom.intValue.toFloat()
                        Box(Modifier.requiredSize(size).clipToBounds().onGloballyPositioned { origin = it.positionInWindow() }) {
                            Box(Modifier.requiredSize(size).graphicsLayer(scaleX = z, scaleY = z, translationX = shift.intValue.toFloat())) {
                                PdfReaderPageItem(ctx, session, 0, fitPage = true,
                                    bitmapCache = cache, renderGate = gate,
                                    activeMatch = if (highlight.value) match else null,
                                    zoomView = if (tiles.value) ReaderZoomView(z, shift.intValue.toFloat(), 0f) else null)
                            }
                        }
                    }
                }
                val desc = ctx.getString(R.string.reader_page_content_desc, 1)
                compose.waitUntil(30_000) {
                    compose.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().isNotEmpty()
                }
                for (z in if (panAt == null) listOf(2, 5) else listOf(panAt)) {
                    compose.runOnIdle { zoom.intValue = z; tiles.value = false; highlight.value = false }
                    compose.waitForIdle()
                    val preview = capture(root, origin)
                    val edge = (z - 1) * side / 2
                    val region = ReaderRegion(side * z, side * z, edge, edge, side, side)
                    val reference = runBlocking { requireNotNull(session.render(0, side, region = region)) }
                    try {
                        val previous = cache.cachedEntryCount()
                        compose.runOnIdle { tiles.value = true }
                        compose.waitUntil(30_000) { cache.cachedEntryCount() > previous }
                        compose.waitForIdle()
                        val actual = capture(root, origin)
                        try {
                            for ((start, end) in listOf(300 - 41 * z to 300 - 3 * z, 300 + 10 * z to 300 + 38 * z)) {
                                val before = difference(preview, reference, start, end)
                                val after = difference(actual, reference, start, end)
                                android.util.Log.i("UiEvidence", "readerZoom z=$z y=$start before=$before after=$after")
                                assertTrue("Preview must differ from native detail", before > 0L)
                                assertTrue("Visible detail must approach native samples", after * 2 < before)
                            }
                            if (panAt != null) {
                                // Move an integer number of display pixels and inspect the overlap
                                // before the 130 ms debounce allows a replacement render.
                                val delta = 20
                                val entries = cache.cachedEntryCount()
                                compose.mainClock.autoAdvance = false
                                try {
                                    compose.runOnUiThread { shift.intValue = delta }
                                    repeat(3) { compose.mainClock.advanceTimeByFrame() }
                                    val moving = capture(root, origin)
                                    try {
                                        for ((start, end) in listOf(300 - 41 * z to 300 - 3 * z, 300 + 10 * z to 300 + 38 * z)) {
                                            val low = difference(preview, reference, start, end)
                                            val current = difference(moving, reference, start, end, delta)
                                            android.util.Log.i("UiEvidence", "panDetail z=$z y=$start low=$low moving=$current")
                                            assertTrue("Lost visible detail during a short pan", current * 2 < low)
                                        }
                                        assertEquals(entries, cache.cachedEntryCount())
                                    } finally { moving.recycle() }
                                } finally { compose.mainClock.autoAdvance = true }
                                compose.waitUntil(30_000) { cache.cachedEntryCount() > entries }
                                compose.runOnIdle { shift.intValue = 0 }
                                compose.mainClock.advanceTimeBy(250)
                                compose.waitForIdle()
                            }
                            compose.runOnIdle { highlight.value = true }
                            compose.waitForIdle()
                            val marked = capture(root, origin)
                            try {
                                assertTrue(Color.blue(marked.getPixel(300, 300)) < 240)
                                assertEquals(actual.getPixel(300 + 18 * z, 300), marked.getPixel(300 + 18 * z, 300))
                            } finally { marked.recycle() }
                        } finally { actual.recycle() }
                    } finally { preview.recycle(); reference.recycle() }
                }
                compose.runOnIdle { cache.clear(); tiles.value = false }
                compose.waitForIdle()
                assertTrue(cache.totalBytes() > 0L)
                compose.runOnIdle { show.value = false }
                compose.waitForIdle()
                assertEquals(0L, cache.totalBytes())
                runBlocking {
                    assertTrue(runCatching {
                        session.render(0, side, region = ReaderRegion(900, 600, 0, 0, 20, 20))?.recycle()
                    }.isFailure)
                    assertTrue(runCatching {
                        session.render(0, side, budgetBytes = 1024, region = ReaderRegion(600, 600, 0, 0, 256, 256))?.recycle()
                    }.isFailure)
                }
            } finally {
                compose.runOnIdle { show.value = false }
                compose.waitForIdle()
                session.close()
                gate.close()
                cache.clear()
                lease.discard()
            }
        } finally { source.delete() }
    }
}
