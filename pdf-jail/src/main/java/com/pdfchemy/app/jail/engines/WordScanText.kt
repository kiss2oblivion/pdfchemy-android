package com.pdfchemy.app.jail.engines

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.jail.engines.PdfOfficeText.Line
import com.pdfchemy.app.jail.engines.PdfOfficeText.Page
import com.pdfchemy.app.jail.engines.PdfOfficeText.Run
import com.pdfchemy.app.logic.OcrLanguage
import com.pdfchemy.app.security.SecurityLimits

internal object WordScanText {
    /** Keep unrecognized regions of a scan behind the editable words. Skip digital pages. */
    fun recognize(
        context: Context,
        source: ParcelFileDescriptor,
        language: OcrLanguage,
        pages: MutableList<Page>,
        graphics: MutableList<WordGraphics>,
        collector: VisiblePageCollector
    ) {
        var remaining = SecurityLimits.MAX_TEXT_BYTES
        for (page in pages) for (line in page.lines) for (run in line.runs) {
            remaining -= run.text.toByteArray(Charsets.UTF_8).size
        }
        PdfOcrEngineWorker.withRecognizedPages(context, source, pages.size, language, { index ->
            val page = pages[index]
            val scan = graphics[index].images.singleOrNull()?.bounds
            page.lines.isEmpty() && scan != null && scan.width() * scan.height() >= page.width * page.height * .5f
        }, recognitionCopy = { WordScanInk.recognitionCopy(it) }) { index, recognized, bitmap ->
            if (recognized == null || bitmap == null) return@withRecognizedPages
            val ink = WordScanInk(bitmap)
            val page = pages[index]
            val sx = page.width / recognized.width
            val sy = page.height / recognized.height
            val lines = mutableListOf<Line>()
            for (block in recognized.result.blocks) for (line in block.lines) {
                val box = line.boundingBox ?: continue
                if (line.text.isBlank() || box.isEmpty) continue
                // Leave uncertain or incompletely located runs in the image. Never erase a whole
                // line rectangle, since it can span whitespace containing stamps or diagrams.
                val words = line.elements
                if (words.isEmpty() || words.any { it.boundingBox?.isEmpty != false } ||
                    words.none { (it.confidence ?: 0f) >= .5f }) continue
                val text = words.joinToString(" ") { it.text }
                val style = ink.extract(words, text, box.width() * sx, box.height() * sy) ?: continue
                remaining -= text.toByteArray(Charsets.UTF_8).size
                require(remaining >= 0) { "Office text limit exceeded" }
                lines.add(Line(listOf(Run(text, style)),
                    box.left * sx, box.right * sx, box.bottom * sy))
            }
            if (lines.isNotEmpty()) {
                pages[index] = page.copy(lines = lines)
                val artwork = if (hasArtwork(bitmap)) listOf(collector.scanArtwork(bitmap, page)) else emptyList()
                graphics[index] = WordGraphics(artwork, emptyList())
            }
        }
    }

    private fun hasArtwork(bitmap: Bitmap): Boolean {
        // Ignore isolated compression specks on an otherwise blank page, using one scanline of memory.
        val pixels = IntArray(bitmap.width)
        var ink = 0
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(pixels, 0, pixels.size, 0, y, pixels.size, 1)
            for (color in pixels) {
                if (minOf(Color.red(color), Color.green(color), Color.blue(color)) < 235 && ++ink >= 16) return true
            }
        }
        return false
    }
}
