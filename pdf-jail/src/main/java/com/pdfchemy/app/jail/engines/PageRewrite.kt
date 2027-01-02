package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.jail.CapabilityIo
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.jail.JailScratch
import com.pdfchemy.app.jail.boundedFileOutput
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.security.MessageDigest
import java.util.IdentityHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** One independent load per split target. Every output is verified in broker scratch before handoff. */
internal object PageRewrite {
    private class ContentKeys(private val check: () -> Unit) {
        private val keys = IdentityHashMap<COSStream, ByteArray>()
        private val buffer = ByteArray(32768)
        private var bytes = 0L
        private var remaining = SecurityLimits.MAX_GRAPH_NODES

        fun key(page: PDPage): String {
            val result = MessageDigest.getInstance("SHA-256")
            for (stream in page.contentStreams) {
                require(--remaining >= 0)
                val value = keys.getOrPut(stream.cosObject) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    stream.cosObject.createRawInputStream().use { input ->
                        while (true) {
                            check()
                            val count = input.read(buffer)
                            if (count < 0) break
                            bytes += count
                            require(bytes <= SecurityLimits.MAX_OUTPUT_BYTES) { "Page verification quota exceeded" }
                            digest.update(buffer, 0, count)
                        }
                    }
                    digest.digest()
                }
                result.update(value)
            }
            return android.util.Base64.encodeToString(result.digest(), android.util.Base64.NO_WRAP)
        }
    }

    private data class Expected(val content: String, val rotation: Int, val media: String, val crop: String)

    private fun expected(pdf: PDDocument, edits: List<PageEdit>, check: () -> Unit): List<Expected> {
        val pages = pdf.pages.toList()
        require(pages.size == pdf.numberOfPages)
        val keys = ContentKeys(check)
        val blank = PDPage(com.tom_roush.pdfbox.pdmodel.common.PDRectangle.LETTER)
        return edits.map { edit ->
            check()
            val page = edit.source?.let(pages::get) ?: blank
            Expected(keys.key(page), (page.rotation + edit.degrees) % 360, page.mediaBox.toString(), page.cropBox.toString())
        }
    }

    private fun verify(file: java.io.File, expected: List<Expected>, check: () -> Unit) {
        CapabilityIo.input(file).use { input ->
            PDDocument.load(input, JailMemory.settings()).use { pdf ->
                require(pdf.numberOfPages == expected.size)
                PageGraph(pdf, check).assertNoDetachedPages()
                val keys = ContentKeys(check)
                var count = 0
                for (page in pdf.pages) {
                    check()
                    val match = expected[count++]
                    require(keys.key(page) == match.content && page.rotation == match.rotation &&
                        page.mediaBox.toString() == match.media && page.cropBox.toString() == match.crop) {
                        "Reopened PDF does not match the requested page order or geometry"
                    }
                }
                require(count == expected.size)
            }
        }
        CapabilityIo.fd(file).use { fd ->
            PdfOcrEngineWorker.openRenderer(fd).use { renderer ->
                require(renderer.pageCount == expected.size)
                for (i in setOf(0, expected.size / 2, expected.lastIndex)) {
                    check()
                    renderer.openPage(i).use { page ->
                        val scale = 384.0 / maxOf(page.width, page.height)
                        val (w, h) = SecurityLimits.safeRenderSize(page.width.toDouble(), page.height.toDouble(), scale)
                        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        try {
                            bitmap.eraseColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        } finally { bitmap.recycle() }
                    }
                }
            }
        }
    }

    suspend fun write(
        source: ParcelFileDescriptor,
        targets: List<ParcelFileDescriptor>,
        plan: (Int) -> List<List<PageEdit>>
    ): String {
        require(targets.size in 1..SecurityLimits.MAX_BATCH_FDS)
        val job = currentCoroutineContext()
        val check = { job.ensureActive() }
        var groups: List<List<PageEdit>>? = null
        for ((targetIndex, target) in targets.withIndex()) {
            check()
            val scratch = JailScratch.createTempFile("pages_", ".pdf")
            try {
                val expected = CapabilityIo.input(source.fileDescriptor).use { input ->
                    PDDocument.load(input, JailMemory.settings()).use { pdf ->
                        require(pdf.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT)
                        val all = groups ?: plan(pdf.numberOfPages).also {
                            require(it.size == targets.size)
                            groups = it
                        }
                        val edits = all[targetIndex]
                        val graph = PageGraph(pdf, check)
                        graph.preflight()
                        val expected = expected(pdf, edits, check)
                        graph.apply(edits)
                        check()
                        boundedFileOutput(scratch).use { pdf.save(it) }
                        expected
                    }
                }
                verify(scratch, expected, check)
                CapabilityIo.input(scratch).use { input ->
                    boundedFileOutput(target.fileDescriptor).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            check()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                        }
                    }
                }
            } finally { scratch.delete() }
        }
        return """{"success":true}"""
    }
}
