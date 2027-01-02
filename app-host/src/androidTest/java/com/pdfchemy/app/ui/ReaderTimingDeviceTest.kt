package com.pdfchemy.app.ui

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.FrameMetrics
import android.view.Window
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.BoundedPageBitmapCache
import com.pdfchemy.app.logic.PdfEditor
import com.pdfchemy.app.logic.PdfGateway
import com.pdfchemy.app.logic.ReaderInspectionContract
import com.pdfchemy.app.logic.ReaderStartupCoordinator
import com.pdfchemy.app.logic.ReaderStartupResult
import com.pdfchemy.app.logic.PdfOutlineReader
import com.pdfchemy.app.logic.PdfSanitizerEngine
import com.pdfchemy.app.logic.VanguardThreatResult
import com.pdfchemy.app.logic.ReaderRenderGate
import com.pdfchemy.app.sandbox.ReaderSession
import com.pdfchemy.app.utils.DocumentIdentity
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** Visible page-item latency includes Compose publication and polling. No private input or file names. */
@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class ReaderTimingDeviceTest {
    // Match the Reader UI regressions. Resume UI work on the test clock even when
    // worker IO completes while the test thread is polling Compose semantics.
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>(
        effectContext = kotlinx.coroutines.test.StandardTestDispatcher()
    )

    private fun fixture(
        context: Context, pages: Int, mib: Int, navigation: Boolean = false, marker: Boolean = false,
        extraBookmarks: Int = 0, groupBookmarks: Boolean = false, password: String? = null
    ): File {
        PDFBoxResourceLoader.init(context)
        val file = File.createTempFile("timing", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                repeat(pages) { index ->
                    val page = PDPage(PDRectangle(540f, 720f)).also(pdf::addPage)
                    PDPageContentStream(pdf, page).use { cs ->
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 10f)
                        cs.newLineAtOffset(34f, 670f)
                        repeat(38) { line ->
                            cs.showText("Synthetic page $index row $line   0123456789   Field report")
                            cs.newLineAtOffset(0f, -16f)
                        }
                        cs.endText()
                    }
                }
                // Vary file size separately from text and vector rendering cost.
                val padding = PDStream(pdf)
                padding.createOutputStream().use { output ->
                    val bytes = ByteArray(65536)
                    repeat(mib * 16) { output.write(bytes) }
                }
                pdf.documentCatalog.cosObject.setItem(COSName.getPDFName("BenchmarkData"), padding)
                if (navigation) {
                    pdf.documentCatalog.documentOutline = PDDocumentOutline().apply {
                        addLast(PDOutlineItem().apply {
                            title = "End"
                            destination = PDPageFitDestination().apply { page = pdf.getPage(pages - 1) }
                        })
                        var group: PDOutlineItem? = null
                        repeat(extraBookmarks) { index ->
                            val item = PDOutlineItem().apply {
                                title = "Section $index " + "x".repeat(220)
                                destination = PDPageFitDestination().apply { page = pdf.getPage(1) }
                            }
                            if (!groupBookmarks || index % 20 == 0) {
                                addLast(item)
                                group = item
                            } else requireNotNull(group).addLast(item)
                        }
                    }
                    if (extraBookmarks > 0) {
                        val labels = com.tom_roush.pdfbox.pdmodel.common.PDPageLabels(pdf)
                        labels.setLabelItem(0, com.tom_roush.pdfbox.pdmodel.common.PDPageLabelRange().apply { style = "r" })
                        pdf.documentCatalog.pageLabels = labels
                    }
                }
                if (marker) {
                    // Inert marker only. Exercise the normal graph audit after the large stream.
                    pdf.documentCatalog.cosObject.setItem(COSName.getPDFName("OpenAction"), COSDictionary().apply {
                        setName(COSName.S, "JavaScript")
                        setString(COSName.getPDFName("JS"), "")
                    })
                }
                if (password != null) {
                    pdf.protect(StandardProtectionPolicy("fixture-owner", password, AccessPermission()).apply {
                        encryptionKeyLength = 128
                    })
                }
                pdf.save(file)
            }
            return file
        } catch (failure: Throwable) {
            file.delete()
            throw failure
        }
    }

    private fun now() = SystemClock.elapsedRealtimeNanos()
    private fun millis(start: Long) = (now() - start) / 1_000_000L

    /** Interleave both paths on the same staged input, worker, output broker and pixel codec.
     * Hold a warm binding throughout so cold process startup cannot favour the session. */
    @Test fun interleavedRendererCostAndPixelParity() {
        val ctx = compose.activity
        val expanded = InstrumentationRegistry.getArguments().getString("readerTiming") == "true"
        val count = if (expanded) 300 else 4
        val input = fixture(ctx, count, if (expanded) 96 else 1)
        try {
            val lease = DocumentStager.stageDocumentWithLease(ctx, android.net.Uri.fromFile(input))
            try {
                val uri = lease.document.uri
                ReaderSession(ctx, uri).use { session ->
                    runBlocking {
                        val width = 960
                        suspend fun oneShot(page: Int) = requireNotNull(
                            com.pdfchemy.app.sandbox.NativeRendererCoordinator.renderUriToBitmap(ctx, uri, page, width)
                        )
                        suspend fun reusable(page: Int) = requireNotNull(session.render(page, width))
                        oneShot(0).recycle()
                        reusable(0).recycle()
                        val samples = if (expanded) 12 else 2
                        repeat(samples) { i ->
                            val page = 1 + i * (count - 1) / samples
                            val firstStart = now()
                            val oldFirst = i % 2 == 0
                            val first = if (oldFirst) oneShot(page) else reusable(page)
                            val firstMs = millis(firstStart)
                            try {
                                val secondStart = now()
                                val second = if (oldFirst) reusable(page) else oneShot(page)
                                val secondMs = millis(secondStart)
                                try {
                                    assertTrue(first.sameAs(second))
                                    val base = if (oldFirst) firstMs else secondMs
                                    val held = if (oldFirst) secondMs else firstMs
                                    log("pair=$i coldMs=$base sessionMs=$held sealed=${session.isSealed}")
                                } finally { second.recycle() }
                            } finally { first.recycle() }
                        }
                    }
                }
            } finally { lease.discard() }
        } finally { input.delete() }
    }

    @Test fun dragSavesOneSettledPositionAndKeepsLiveSessionCurrent() =
        measureDrag(persist = true, exitDuringDrag = false)

    @Test fun exitDuringDragSavesTheLastVisibleOffset() =
        measureDrag(persist = true, exitDuringDrag = true)

    @Test fun disablingRememberDuringDragPreventsLatePersistence() =
        measureDrag(persist = false, exitDuringDrag = true)

    @Test fun smallStreamsAlsoSaveOnlyTheSettledPosition() =
        measureDrag(persist = true, exitDuringDrag = false, mib = 8)

    /** Measure only synthetic input. Keep the same admission order as Reader startup. */
    @Test fun countedSessionMatchesSeparateCountAndFirstFrame() = runBlocking<Unit> {
        val ctx = compose.activity
        val expanded = InstrumentationRegistry.getArguments().getString("readerTiming") == "true"
        val inputs = if (expanded) listOf(10 to 1, 100 to 16, 300 to 96) else listOf(10 to 1)
        for ((pages, mib) in inputs) {
            val file = fixture(ctx, pages, mib, navigation = true)
            try {
                val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
                try {
                    val uri = lease.document.uri
                    assertEquals(VanguardThreatResult.Clean, PdfSanitizerEngine.checkVanguardThreat(ctx, uri))
                    suspend fun first(shared: Boolean, pair: Int): android.graphics.Bitmap {
                        val start = now()
                        return ReaderSession(ctx, uri).use { session ->
                            val count = if (shared) session.pageCount() else PdfEditor.getPageCount(ctx, uri)
                            val countMs = millis(start)
                            assertEquals(pages, count)
                            val frame = requireNotNull(session.render(0, 960))
                            val totalMs = millis(start)
                            val sealed = session.isSealed
                            log("firstFrame mib=$mib pages=$count pair=$pair shared=$shared " +
                                "countMs=$countMs totalMs=$totalMs sealed=$sealed")
                            frame
                        }
                    }
                    repeat(if (expanded) 4 else 1) { pair ->
                        val sharedFirst = pair % 2 == 1
                        val a = first(sharedFirst, pair)
                        try {
                            val b = first(!sharedFirst, pair)
                            try {
                                assertEquals(960, a.width)
                                assertEquals(1280, a.height)
                                assertTrue(a.sameAs(b))
                            } finally { b.recycle() }
                        } finally { a.recycle() }
                    }
                } finally { lease.discard() }
            } finally { file.delete() }
        }
    }

    @Test fun startupStageCostsWithNavigation() = runBlocking<Unit> {
        val ctx = compose.activity
        val expanded = InstrumentationRegistry.getArguments().getString("readerTiming") == "true"
        val inputs = if (expanded) listOf(10 to 1, 100 to 16, 300 to 96) else listOf(10 to 1)
        for ((pages, mib) in inputs) {
            val file = fixture(ctx, pages, mib, navigation = true)
            try {
                val stage = now()
                val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
                try {
                    val stageMs = millis(stage)
                    val uri = lease.document.uri
                    val start = now()
                    val threat = PdfSanitizerEngine.checkVanguardThreat(ctx, uri)
                    val auditMs = millis(start)
                    assertEquals(VanguardThreatResult.Clean, threat)
                    val count = now()
                    assertEquals(pages, PdfEditor.getPageCount(ctx, uri))
                    val countMs = millis(count)
                    val toc = now()
                    val outline = PdfOutlineReader.loadReflowDocument(ctx, uri, includeSections = false)
                    val outlineMs = millis(toc)
                    assertEquals(pages, outline.totalPages)
                    assertEquals(pages, outline.bookmarks.single().pageNumber)
                    assertTrue(outline.sections.isEmpty())
                    val first = now()
                    ReaderSession(ctx, uri).use { session ->
                        val bitmap = requireNotNull(session.render(0, 960))
                        try {
                            assertEquals(960, bitmap.width)
                            assertEquals(1280, bitmap.height)
                            val frameMs = millis(first)
                            log("phases mib=$mib pages=$pages stageMs=$stageMs auditMs=$auditMs " +
                                "countMs=$countMs outlineMs=$outlineMs frameMs=$frameMs " +
                                "totalMs=${millis(start)} sealed=${session.isSealed}")
                        } finally { bitmap.recycle() }
                    }
                } finally { lease.discard() }
            } finally { file.delete() }
        }
    }

    @Test fun inspectedReaderMatchesSeparateAuditCountAndOutline() = runBlocking<Unit> {
        val ctx = compose.activity
        val expanded = InstrumentationRegistry.getArguments().getString("readerTiming") == "true"
        val inputs = if (expanded) listOf(10 to 1, 100 to 16, 300 to 96) else listOf(10 to 1)
        for ((pages, mib) in inputs) {
            val file = fixture(ctx, pages, mib, navigation = true)
            try {
                val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
                try {
                    val uri = lease.document.uri
                    suspend fun separate(): ReaderStartupResult {
                        assertEquals(VanguardThreatResult.Clean, PdfSanitizerEngine.checkVanguardThreat(ctx, uri))
                        val count = PdfEditor.getPageCount(ctx, uri)
                        val outline = PdfOutlineReader.loadReflowDocument(ctx, uri, includeSections = false)
                        assertEquals(count, outline.totalPages)
                        return ReaderStartupResult(count, outline.bookmarks, pageLabels = outline.pageLabels)
                    }
                    suspend fun combined(): ReaderStartupResult {
                        val events = mutableListOf<Boolean>()
                        var recorded = 0
                        val result = ReaderStartupCoordinator.prepare(ctx, uri, true, { events.add(it) }, { recorded++ })
                        assertEquals(listOf(true, false), events)
                        assertEquals(1, recorded)
                        return result
                    }
                    repeat(if (expanded) 4 else 1) { iteration ->
                        val first = now()
                        val oldFirst = iteration % 2 == 0
                        val a = if (oldFirst) separate() else combined()
                        val aMs = millis(first)
                        val second = now()
                        val b = if (oldFirst) combined() else separate()
                        val bMs = millis(second)
                        assertEquals(a, b)
                        assertEquals(pages, a.totalPages)
                        assertEquals(pages, a.bookmarks.single().pageNumber)
                        log("inspection mib=$mib pages=$pages pair=$iteration " +
                            "separateMs=${if (oldFirst) aMs else bMs} combinedMs=${if (oldFirst) bMs else aMs}")
                    }
                } finally { lease.discard() }
            } finally { file.delete() }
        }
    }

    @Test fun excessiveSiblingDepthRemainsBlockedBeforeDescriptorFallback() = runBlocking<Unit> {
        val ctx = compose.activity
        // Every /Next is a real reference. The flat fixture exceeds the privacy
        // traversal limit even though Reader would display it at one indentation.
        val file = fixture(ctx, pages = 3, mib = 1, navigation = true, extraBookmarks = 600)
        try {
            val original = file.readBytes()
            val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
            try {
                val uri = lease.document.uri
                assertTrue(PdfSanitizerEngine.checkVanguardThreat(ctx, uri) is VanguardThreatResult.ParseFailed)
                val inspection = PdfGateway.executeEngineTyped<ReaderInspectionContract>(
                    ctx, "READER_INSPECT", uri, null, "{}"
                )
                assertTrue(inspection.audit.parseFailed)
                assertFalse(inspection.audit.isClean)
                assertNull(inspection.navigation)
                val result = ReaderStartupCoordinator.prepare(ctx, uri, true, {}, { fail("Unexpected history entry") })
                assertTrue(result.showVanguardDamagedDialog)
                assertEquals(0, result.totalPages)
                assertTrue(result.bookmarks.isEmpty() && result.pageLabels.isEmpty())
            } finally { lease.discard() }
            assertArrayEquals(original, file.readBytes())
        } finally { file.delete() }
    }

    @Test fun readerWithEncryptedSourceNeverPublishesNavigation() = runBlocking<Unit> {
        val ctx = compose.activity
        for (password in listOf("", "fixture-read")) {
            val file = fixture(ctx, pages = 3, mib = 1, navigation = true, password = password)
            try {
                val original = file.readBytes()
                val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
                try {
                    val uri = lease.document.uri
                    assertTrue(PdfSanitizerEngine.checkVanguardThreat(ctx, uri) is VanguardThreatResult.EncryptedCannotVerify)
                    val inspection = PdfGateway.executeEngineTyped<ReaderInspectionContract>(
                        ctx, "READER_INSPECT", uri, null, "{}"
                    )
                    assertTrue(inspection.audit.isEncrypted)
                    assertFalse(inspection.audit.isClean)
                    assertNull(inspection.navigation)
                    val result = ReaderStartupCoordinator.prepare(ctx, uri, true, {}, { fail("Unexpected history entry") })
                    assertTrue(result.showVanguardEncryptedDialog)
                    assertEquals(0, result.totalPages)
                    assertTrue(result.bookmarks.isEmpty() && result.pageLabels.isEmpty())
                } finally { lease.discard() }
                assertArrayEquals(original, file.readBytes())
            } finally { file.delete() }
        }
    }

    @Test fun inspectedReaderUsesDescriptorForLargeOutlinesAndSkipsBlockedNavigation() = runBlocking<Unit> {
        val ctx = compose.activity
        for (marker in listOf(false, true)) {
            val file = fixture(ctx, pages = 3, mib = 1, navigation = true, marker = marker,
                extraBookmarks = 600, groupBookmarks = true)
            try {
                val original = file.readBytes()
                val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
                try {
                    val uri = lease.document.uri
                    val inspection = PdfGateway.executeEngineTyped<ReaderInspectionContract>(
                        ctx, "READER_INSPECT", uri, null, "{}"
                    )
                    assertEquals(!marker, inspection.audit.isClean)
                    assertNull(inspection.navigation)
                    var recorded = 0
                    val events = mutableListOf<Boolean>()
                    val result = ReaderStartupCoordinator.prepare(ctx, uri, true, { events.add(it) }, { recorded++ })
                    assertEquals(listOf(true, false), events)
                    assertEquals(marker, result.showVanguardBlockedDialog)
                    if (marker) {
                        assertEquals(0, result.totalPages)
                        assertEquals(0, recorded)
                        assertTrue(result.bookmarks.isEmpty() && result.pageLabels.isEmpty())
                    } else {
                        assertEquals(3, result.totalPages)
                        assertEquals(1, recorded)
                        assertEquals(31, result.bookmarks.size)
                        val rows = result.bookmarks.flatMap { listOf(it) + it.children }
                        assertEquals(601, rows.size)
                        assertTrue(result.bookmarks.drop(1).all { it.children.size == 19 })
                        rows.drop(1).forEachIndexed { index, row ->
                            assertEquals("Section $index " + "x".repeat(220), row.title)
                            assertEquals(2, row.pageNumber)
                        }
                        assertEquals(3, result.bookmarks.first().pageNumber)
                        assertEquals(2, result.bookmarks.last().pageNumber)
                        assertEquals("iii", result.pageLabels[2])
                        val withoutAudit = ReaderStartupCoordinator.prepare(ctx, uri, false, { fail() }, {})
                        assertEquals(result, withoutAudit)
                    }
                } finally { lease.discard() }
                assertArrayEquals(original, file.readBytes())
            } finally { file.delete() }
        }
    }

    @Test fun largeReaderInputsPassBothAuditAndNativePageCount() = runBlocking<Unit> {
        val ctx = compose.activity
        val failures = mutableListOf<Int>()
        for ((pages, mib) in listOf(100 to 8, 100 to 16, 300 to 96)) {
            val file = fixture(ctx, pages, mib)
            try {
                val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
                try {
                    val uri = lease.document.uri
                    val auditStart = now()
                    val report = PdfSanitizerEngine.auditDocumentThreats(ctx, uri)
                    val auditMs = millis(auditStart)
                    // Independent diagnostic only. Never hand a failed audit to the Reader.
                    val count = PdfEditor.getPageCount(ctx, uri)
                    log("startup mib=$mib pages=$pages actual=$count parseFailed=${report.parseFailed} " +
                        "clean=${report.isClean} auditMs=$auditMs")
                    if (!report.isClean || report.isEncrypted || report.parseFailed || count != pages) failures.add(mib)
                } finally { lease.discard() }
            } finally { file.delete() }
        }
        assertTrue("Unexpected audit or count for $failures MiB", failures.isEmpty())
    }

    @Test fun startupKeepsTheLastDestinationAndRejectsLargeActiveDocuments() = runBlocking<Unit> {
        val ctx = compose.activity
        for (marker in listOf(false, true)) {
            val file = fixture(ctx, pages = 100, mib = 16, navigation = true, marker = marker)
            fun digest(): ByteArray {
                val hash = java.security.MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val bytes = ByteArray(65536)
                    while (true) {
                        val n = input.read(bytes)
                        if (n < 0) break
                        hash.update(bytes, 0, n)
                    }
                }
                return hash.digest()
            }
            try {
                val original = digest()
                val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(file))
                try {
                    val uri = lease.document.uri
                    val result = PdfSanitizerEngine.checkVanguardThreat(ctx, uri)
                    val inspected = PdfGateway.executeEngineTyped<ReaderInspectionContract>(
                        ctx, "READER_INSPECT", uri, null, "{}"
                    )
                    assertEquals(!marker, inspected.audit.isClean)
                    if (marker) {
                        assertNull(inspected.navigation)
                        assertTrue(result is VanguardThreatResult.ExecutableThreat)
                        assertTrue((result as VanguardThreatResult.ExecutableThreat).report.jsCount > 0)
                    } else {
                        assertEquals(VanguardThreatResult.Clean, result)
                        val outline = PdfOutlineReader.loadReflowDocument(ctx, uri, includeSections = false)
                        assertEquals(100, outline.totalPages)
                        assertEquals(100, requireNotNull(inspected.navigation).bookmarks.single().pageNumber)
                        assertEquals(100, outline.bookmarks.single().pageNumber)
                        assertTrue(outline.sections.isEmpty())
                    }
                } finally { lease.discard() }
                assertArrayEquals(original, digest())
            } finally { file.delete() }
        }
    }

    @Test fun nearLimitDocumentOpensAndSavesItsSettledPosition() =
        measureDrag(persist = true, exitDuringDrag = false, mib = 96, pages = 300)

    @Test fun zoomedHorizontalDragSavesOnlyAfterRelease() =
        measureDrag(persist = true, exitDuringDrag = false, horizontalZoom = true)

    private fun measureDrag(
        persist: Boolean, exitDuringDrag: Boolean, mib: Int = 16, pages: Int = 100,
        horizontalZoom: Boolean = false
    ) {
        val ctx = compose.activity
        val input = fixture(ctx, pages = pages, mib = mib)
        val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(input))
        val uri = lease.document.uri
        val id = DocumentIdentity.formatV2Id(lease.document.sha256)
        val prefs = ctx.getSharedPreferences(DocumentIdentity.PREFS_NAME, Context.MODE_PRIVATE)
        val settings = ctx.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
        val keys = setOf("vanguard_enabled", "remember_position", "pdf_reader_horizontal_scroll", "pdf_reader_controls_hint_seen")
        val previous = settings.all.filterKeys { it in keys }
        val saved = prefs.all.filterKeys { it == "page_$id" || it == "offset_$id" }
        val offsets = mutableListOf<Int>()
        val changes = SharedPreferences.OnSharedPreferenceChangeListener { store, key ->
            if (key == "offset_$id") offsets.add(store.getInt(key, -1))
        }
        var watching = false
        val thread = HandlerThread("ScrollFrames").apply { start() }
        val names = listOf("delay", "input", "animation", "layout", "draw", "sync", "commands", "swap")
        val stages = intArrayOf(FrameMetrics.UNKNOWN_DELAY_DURATION, FrameMetrics.INPUT_HANDLING_DURATION,
            FrameMetrics.ANIMATION_DURATION, FrameMetrics.LAYOUT_MEASURE_DURATION, FrameMetrics.DRAW_DURATION,
            FrameMetrics.SYNC_DURATION, FrameMetrics.COMMAND_ISSUE_DURATION, FrameMetrics.SWAP_BUFFERS_DURATION)
        val frames = ConcurrentLinkedQueue<LongArray>()
        val listener = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            frames.add(LongArray(stages.size + 1) { index ->
                metrics.getMetric(if (index == stages.size) FrameMetrics.TOTAL_DURATION else stages[index])
            })
        }
        val visible = mutableStateOf(true)
        val model = compose.runOnUiThread { ViewModelProvider(ctx)[MainViewModel::class.java] }
        try {
            settings.edit().putBoolean("pdf_reader_horizontal_scroll", horizontalZoom)
                .putBoolean("pdf_reader_controls_hint_seen", true).commit()
            DocumentIdentity.saveReaderPosition(ctx, id, 0, 0)
            compose.runOnUiThread {
                model.setVanguardEnabled(true)
                model.setRememberPositionEnabled(true)
                model.readerPositions[uri.toString()] = MainViewModel.ReaderPosition(0, 0)
            }
            val startup = now()
            compose.setContent {
                MaterialTheme {
                    if (visible.value) PdfReaderScreen(model, uri, onBack = {
                        model.exitReader()
                        visible.value = false
                    }, onNavigateToTool = { fail("Unexpected navigation") })
                }
            }
            val label = ctx.getString(R.string.reader_page_content_desc, 1)
            val damaged = ctx.getString(R.string.vanguard_damaged_title)
            compose.waitUntil(90_000) {
                compose.onAllNodesWithText(damaged).fetchSemanticsNodes().isNotEmpty() ||
                    runCatching { compose.onNodeWithContentDescription(label).assertIsDisplayed() }.isSuccess
            }
            compose.onNodeWithText(damaged).assertDoesNotExist()
            compose.onNodeWithContentDescription(label).assertIsDisplayed()
            log("opened mib=$mib pages=$pages firstMs=${millis(startup)}")
            fun live() = compose.runOnIdle { requireNotNull(model.readerPositions[uri.toString()]) }
            fun offset() = DocumentIdentity.getSavedReaderPosition(ctx, id).second
            val surface = compose.onRoot()
            val rtl = ctx.resources.configuration.layoutDirection == android.view.View.LAYOUT_DIRECTION_RTL
            fun positionAt(center: Offset, step: Int): Offset {
                if (!horizontalZoom) return center - Offset(0f, step * 16f)
                val fromCenter = center.x * .8f * (1f - step / 9f)
                return center + Offset(if (rtl) -fromCenter else fromCenter, 0f)
            }
            val zoomLabel = ctx.getString(R.string.reader_reset_zoom_fmt, 2.5f)
            if (horizontalZoom) {
                surface.performTouchInput { doubleClick(positionAt(center, 0)) }
                compose.onNodeWithContentDescription(zoomLabel).assertIsDisplayed()
            }
            compose.runOnIdle {
                prefs.registerOnSharedPreferenceChangeListener(changes)
                ctx.window.addOnFrameMetricsAvailableListener(listener, Handler(thread.looper))
                watching = true
            }
            surface.performTouchInput {
                if (horizontalZoom) advanceEventTime(500)
                down(positionAt(center, 0))
            }
            val positions = (1..18).map { step ->
                surface.performTouchInput { moveTo(positionAt(center, step), 24L) }
                // Deliver a distinct move to the list before sampling the session.
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeByFrame()
                live()
            }
            log("offsets mib=$mib values=${positions.joinToString(",") { it.offset.toString() }}")
            val last = positions.last()
            val moving = compose.runOnIdle { offsets.size }
            val samples = frames.toList()
            val elapsed = samples.map { it.last() }.sorted()
            if (samples.isNotEmpty()) {
                log("stagesUs mib=$mib " + names.mapIndexed { i, name ->
                    val values = samples.map { it[i] }.sorted()
                    "$name=${values[(values.size - 1) / 2] / 1000}"
                }.joinToString(" "))
            }
            fun percentile(fraction: Double): Long = if (elapsed.isEmpty()) -1L
                else elapsed[((elapsed.size - 1) * fraction).toInt()] / 1000
            log("drag mib=$mib persist=$persist exit=$exitDuringDrag distinct=${positions.distinct().size} " +
                "last=${last.offset} changes=$moving frames=${elapsed.size} p50Us=${percentile(.5)} " +
                "p95Us=${percentile(.95)} over16ms=${elapsed.count { it > 16_666_667 }}")
            assertEquals(0, last.page)
            if (horizontalZoom) {
                // At 2.5x the first 15% of the viewport reaches the canvas edge.
                // The remaining 65% of the drag moves the underlying list by 26%.
                val width = surface.fetchSemanticsNode().size.width
                log("zoomDrag width=$width expected=${width * .26f} actual=${last.offset}")
                assertEquals(width * .26f, last.offset.toFloat(), 2f)
                assertTrue(positions.distinct().size >= 12)
                assertEquals(0, offset())
            } else {
                assertTrue(last.offset > 150 && positions.distinct().size >= 12)
            }
            if (!persist) compose.runOnIdle { model.setRememberPositionEnabled(false) }
            fun leave() {
                compose.runOnIdle { ctx.onBackPressedDispatcher.onBackPressed() }
                compose.waitUntil(10_000) { !visible.value }
                compose.waitForIdle()
            }
            if (exitDuringDrag) leave()
            surface.performTouchInput {
                repeat(6) { moveTo(positionAt(center, 18), 32L) }
                up()
            }
            if (!exitDuringDrag) {
                compose.waitUntil(10_000) { offset() == last.offset }
                assertEquals(last, live())
                if (horizontalZoom) compose.onNodeWithContentDescription(zoomLabel).performClick()
                leave()
            }
            compose.mainClock.advanceTimeBy(500)
            compose.waitForIdle()
            log("settled persist=$persist exit=$exitDuringDrag saved=${offset()} changes=${offsets.size}")
            assertEquals(0, moving)
            assertEquals(if (persist) listOf(last.offset) else emptyList<Int>(), offsets)
            assertEquals(if (persist) last.offset else 0, offset())
            assertEquals(last, live())
        } finally {
            compose.runOnUiThread {
                prefs.unregisterOnSharedPreferenceChangeListener(changes)
                if (watching) ctx.window.removeOnFrameMetricsAvailableListener(listener)
                visible.value = false
                model.exitReader()
            }
            compose.waitForIdle()
            thread.quitSafely()
            lease.discard()
            input.delete()
            prefs.edit().apply {
                for (key in listOf("page_$id", "offset_$id")) {
                    val value = saved[key] as? Int
                    if (value == null) remove(key) else putInt(key, value)
                }
            }.commit()
            settings.edit().apply {
                for (key in keys) {
                    val value = previous[key] as? Boolean
                    if (value == null) remove(key) else putBoolean(key, value)
                }
            }.commit()
        }
    }

    @Test fun consecutiveUncachedReaderPages() {
        val ctx = compose.activity
        val expanded = InstrumentationRegistry.getArguments().getString("readerTiming") == "true"
        val cases = if (expanded) listOf(10 to 1, 100 to 16, 300 to 96) else listOf(3 to 0)
        val monitorThread = HandlerThread("ReaderFrames").apply { start() }
        val frames = ConcurrentLinkedQueue<Long>()
        val observer = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
            val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
            if (duration > 0) frames.add(duration)
        }
        val selected = mutableStateOf<Uri?>(null)
        val index = mutableIntStateOf(0)
        lateinit var cache: BoundedPageBitmapCache
        lateinit var gate: ReaderRenderGate
        lateinit var session: ReaderSession
        compose.runOnUiThread { ctx.window.addOnFrameMetricsAvailableListener(observer, Handler(monitorThread.looper)) }
        try {
            compose.setContent {
                MaterialTheme {
                    selected.value?.let { uri ->
                        key(uri) {
                            PdfReaderPageItem(ctx, session, index.intValue, bitmapCache = cache, renderGate = gate)
                        }
                    }
                }
            }
            for ((pages, mib) in cases) {
                val input = fixture(ctx, pages, mib)
                try {
                    val t = now()
                    val lease = DocumentStager.stageDocumentWithLease(ctx, Uri.fromFile(input))
                    val stageMs = millis(t)
                    val uri = lease.document.uri
                    val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
                    val budget = BoundedPageBitmapCache.computeAdaptiveBudget(Runtime.getRuntime().maxMemory(), am.isLowRamDevice)
                    cache = BoundedPageBitmapCache(budget.first, budget.second)
                    gate = ReaderRenderGate()
                    session = ReaderSession(ctx, uri)
                    try {
                        val samples = ArrayList<Long>()
                        var peak = 0L
                        frames.clear()
                        log("case=$pages bytes=${input.length()} stageMs=$stageMs")
                        repeat(minOf(pages, 20)) { page ->
                            val desc = ctx.getString(R.string.reader_page_content_desc, page + 1)
                            val tick = now()
                            compose.runOnUiThread { index.intValue = page; selected.value = uri }
                            compose.waitUntil(60_000) {
                                compose.onAllNodesWithContentDescription(desc).fetchSemanticsNodes().size == 1
                            }
                            compose.onNodeWithContentDescription(desc).assertIsDisplayed()
                            samples.add(millis(tick))
                            peak = maxOf(peak, cache.totalBytes())
                            assertTrue(peak > 0)
                        }
                        assertEquals(samples.size, cache.missCount)
                        assertEquals(0, cache.hitCount)
                        val cancelMs = runBlocking {
                            val started = CompletableDeferred<Unit>()
                            val task = launch(Dispatchers.IO) {
                                started.complete(Unit)
                                val bitmap = session.render(pages - 1, 960)
                                bitmap?.recycle()
                            }
                            started.await()
                            delay(15)
                            val cancelAt = now()
                            task.cancelAndJoin()
                            millis(cancelAt)
                        }
                        val durations = frames.toList()
                        val slow = durations.count { it > 16_666_667 }
                        log("sealed=${session.isSealed} pages=$pages uiMs=${samples.joinToString(",")} cachePeak=$peak frames=${durations.size} over16ms=$slow cancelMs=$cancelMs")
                    } finally {
                        compose.runOnUiThread { selected.value = null }
                        compose.waitForIdle()
                        session.close()
                        gate.close()
                        cache.clear()
                        lease.discard()
                    }
                } finally { input.delete() }
            }
        } finally {
            compose.runOnUiThread { ctx.window.removeOnFrameMetricsAvailableListener(observer) }
            monitorThread.quitSafely()
        }
    }

    private fun log(line: String) = Log.i("UiEvidence", "readerTiming $line")
}
