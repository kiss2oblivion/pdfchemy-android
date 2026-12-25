package com.pdfchemy.app.jail.engines

import android.content.Context
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import androidx.core.graphics.createBitmap
import com.pdfchemy.app.jail.CapabilityIo
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.jail.OcrOptions
import com.pdfchemy.app.jail.boundedFileOutput
import com.pdfchemy.app.jail.ocr.OcrBackend
import com.pdfchemy.app.jail.ocr.OcrBackendFactory
import com.pdfchemy.app.jail.ocr.OcrResult
import com.pdfchemy.app.jail.ocr.OcrResultBounds
import com.pdfchemy.app.security.SecurityLimits
import com.pdfchemy.app.logic.OcrLanguage
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.util.Matrix
import org.json.JSONObject

object PdfOcrEngineWorker {

    fun createSearchablePdf(
        context: Context,
        sourceFd: ParcelFileDescriptor,
        targetFd: ParcelFileDescriptor,
        paramsJson: String = "{}",
        onProgress: (Int, Int, Boolean) -> Unit = { _, _, _ -> }
    ): String {
        return try {
            val options = OcrOptions.fromJson(paramsJson)
            val language = OcrLanguage.requireModel(options.language)
            CapabilityIo.input(sourceFd.fileDescriptor).use {
                PDDocument.load(it, JailMemory.settings())
            }.use { document ->
                val count = document.numberOfPages
                require(count in 1..SecurityLimits.MAX_OUTPUT_FILES) { "Page count quota exceeded" }
                val originalText = PdfTextExtractorWorker.extractAllPagesText(document)
                val selected = options.selectedPages(count)
                val inRange = BooleanArray(count)
                selected.forEach { inRange[it] = true }
                val searchLayer = PdfReplacementText(document)
                var completed = 0
                onProgress(0, selected.size, false)
                recognizePages(
                    context, sourceFd, count, language,
                    needsOcr = { index ->
                        inRange[index] && originalText[index].isBlank() && document.getPage(index).hasContents()
                    },
                    renderScale = options.renderScale
                ) { index, recognized ->
                    if (recognized != null) appendSearchLayer(document, document.getPage(index), recognized, searchLayer)
                    if (inRange[index]) onProgress(++completed, selected.size, false)
                }
                searchLayer.finish()
                onProgress(selected.size, selected.size, true)
                boundedFileOutput(targetFd.fileDescriptor).use { document.save(it) }
            }
            JSONObject().put("success", true).toString()
        } catch (error: Exception) {
            JSONObject().put("success", false).put("error", error.message).toString()
        }
    }

    internal data class RecognizedPage(val width: Int, val height: Int, val result: OcrResult)

    internal fun recognizePages(
        context: Context,
        source: ParcelFileDescriptor,
        pageCount: Int,
        language: OcrLanguage,
        needsOcr: (Int) -> Boolean,
        renderScale: Float = OcrOptions.DEFAULT_RENDER_SCALE,
        onPage: (Int, RecognizedPage?) -> Unit
    ) {
        require(pageCount in 0..SecurityLimits.MAX_OUTPUT_FILES)
        val selected = BooleanArray(pageCount, needsOcr)
        if (selected.none { it }) {
            for (index in selected.indices) onPage(index, null)
            return
        }
        openRenderer(source).use { renderer ->
            require(renderer.pageCount == pageCount) { "Renderer page count mismatch" }
            OcrBackendFactory.create(context, language).use { backend ->
                for (index in selected.indices) {
                    val recognized = if (selected[index]) renderer.openPage(index).use { recognize(it, backend, renderScale) } else null
                    onPage(index, recognized)
                }
            }
        }
    }

    internal fun openRenderer(source: ParcelFileDescriptor): PdfRenderer {
        val fd = source.dup()
        try {
            Os.lseek(fd.fileDescriptor, 0, OsConstants.SEEK_SET)
            return PdfRenderer(fd)
        } catch (failure: Throwable) {
            fd.close()
            throw failure
        }
    }

    private fun recognize(page: PdfRenderer.Page, backend: OcrBackend, renderScale: Float): RecognizedPage {
        val scale = minOf(renderScale.toDouble(), 2048.0 / maxOf(page.width, page.height))
        val (width, height) = SecurityLimits.safeRenderSize(page.width.toDouble(), page.height.toDouble(), scale)
        val bitmap = createBitmap(width, height)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            val result = OcrResultBounds.enforce(backend.recognize(bitmap), width.toFloat(), height.toFloat())
            return RecognizedPage(width, height, result)
        } finally {
            bitmap.recycle()
        }
    }

    private fun appendSearchLayer(
        document: PDDocument,
        page: PDPage,
        recognized: RecognizedPage,
        searchLayer: PdfReplacementText
    ) {
        if (recognized.result.blocks.isEmpty()) return
        val crop = page.cropBox
        val x = crop.lowerLeftX
        val y = crop.lowerLeftY
        val width = crop.width
        val height = crop.height
        require(listOf(x, y, width, height).all { it.isFinite() } && width > 0f && height > 0f) {
            "Invalid OCR page geometry"
        }
        val rotation = ((page.rotation % 360) + 360) % 360
        val quarterTurn = rotation == 90 || rotation == 270
        val displayHeight = if (quarterTurn) width else height
        val scaleX = (if (quarterTurn) height else width) / recognized.width
        val scaleY = displayHeight / recognized.height
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            stream.transform(when (rotation) {
                90 -> Matrix(0f, 1f, -1f, 0f, x + width, y)
                180 -> Matrix(-1f, 0f, 0f, -1f, x + width, y + height)
                270 -> Matrix(0f, -1f, 1f, 0f, x, y + height)
                else -> Matrix(1f, 0f, 0f, 1f, x, y)
            })
            for (block in recognized.result.blocks) {
                for (line in block.lines) {
                    for (element in line.elements) {
                        val box = element.boundingBox ?: continue
                        val text = element.text.trim()
                        if (text.isEmpty() || box.width() <= 0f || box.height() <= 0f) continue
                        searchLayer.writeInvisibleText(
                            stream, text, width = box.width() * scaleX,
                            emSize = (box.height() * scaleY).coerceIn(1f, 144f),
                            x = box.left * scaleX, y = displayHeight - box.bottom * scaleY
                        )
                    }
                }
            }
            stream.restoreGraphicsState()
        }
    }
}
