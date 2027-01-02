package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import com.pdfchemy.app.jail.ocr.OcrBackend
import com.pdfchemy.app.jail.ocr.OcrBlock
import com.pdfchemy.app.jail.ocr.OcrResult
import com.pdfchemy.app.jail.ocr.OcrResultBounds
import com.pdfchemy.app.security.SecurityLimits

/** High detail OCR for tall pages. Each band owns its rows exactly once.
 * If a safe horizontal gap cannot be found, discard the attempt and use the whole-page preview. */
internal object OcrBands {
    private const val SIDE = SecurityLimits.MAX_RENDER_DIMENSION

    fun recognize(page: PdfRenderer.Page, backend: OcrBackend, size: OfficePageGeometry): PdfOcrEngineWorker.RecognizedPage? {
        val scale = minOf(3.0, SIDE.toDouble() / page.width, 2.0 * SIDE / page.height)
        val width = (page.width * scale).toInt()
        val height = (page.height * scale).toInt()
        if (height <= SIDE || width < 1) return null
        val blocks = mutableListOf<OcrBlock>()
        var top = 0
        var chars = 0
        var bands = 0
        while (top < height) {
            check(++bands <= 3)
            val h = minOf(SIDE, height - top)
            SecurityLimits.requirePixels(width, h)
            val bitmap = Bitmap.createBitmap(width, h, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                val matrix = Matrix().apply {
                    setScale(width.toFloat() / page.width, height.toFloat() / page.height)
                    postTranslate(0f, -top.toFloat())
                }
                PageDisplayTransform.correct(matrix, size, page)
                page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                val used = if (top + h == height) h else gap(bitmap) ?: return null
                if (used < h) {
                    Canvas(bitmap).drawRect(0f, used.toFloat(), width.toFloat(), h.toFloat(), Paint().apply { color = Color.WHITE })
                }
                fun shift(box: RectF?) = box?.let { RectF(it).apply { offset(0f, top.toFloat()) } }
                val result = OcrResultBounds.enforce(backend.recognize(bitmap), width.toFloat(), used.toFloat())
                for (block in result.blocks) {
                    require(blocks.size < OcrResultBounds.MAX_BLOCKS_PER_PAGE) { "OCR page block limit exceeded" }
                    blocks.add(block.copy(boundingBox = shift(block.boundingBox), lines = block.lines.map { line ->
                        line.copy(boundingBox = shift(line.boundingBox), elements = line.elements.map { word ->
                            chars += word.text.length
                            require(chars <= OcrResultBounds.MAX_PAGE_TEXT_CHARS) { "OCR page text limit exceeded" }
                            word.copy(boundingBox = shift(word.boundingBox))
                        })
                    }))
                }
                top += used
            } finally { bitmap.recycle() }
        }
        val text = blocks.joinToString("\n") { it.text }
        require(text.length <= OcrResultBounds.MAX_PAGE_TEXT_CHARS)
        return PdfOcrEngineWorker.RecognizedPage(width, height, OcrResult(text, blocks))
    }

    private fun gap(bitmap: Bitmap): Int? {
        val row = IntArray(bitmap.width)
        var blank = 0
        for (y in bitmap.height - 1 downTo 3 * SIDE / 4) {
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            blank = if (row.all { Color.red(it) >= 250 && Color.green(it) >= 250 && Color.blue(it) >= 250 }) blank + 1 else 0
            if (blank == 20) return y + 10
        }
        return null
    }
}
