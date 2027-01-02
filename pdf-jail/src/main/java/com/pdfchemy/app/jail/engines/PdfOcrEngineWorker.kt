package com.pdfchemy.app.jail.engines

import android.content.Context
import android.graphics.Bitmap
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
import com.pdfchemy.app.jail.ocr.OcrBackendFactory
import com.pdfchemy.app.jail.ocr.OcrResult
import com.pdfchemy.app.jail.ocr.OcrResultBounds
import com.pdfchemy.app.security.SecurityLimits
import com.pdfchemy.app.logic.OcrLanguage
import com.pdfchemy.app.logic.OcrPageFailure
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.util.Matrix
import org.json.JSONObject

object PdfOcrEngineWorker {

    /** Set the current page only around page-specific work. Binding, language
     * initialization, progress callbacks and publication are document failures. */
    private class Outcomes(count: Int, val options: OcrOptions, inRange: BooleanArray) {
        val pages = CharArray(count) { if (inRange[it]) 'U' else 'S' }
        var active: Int? = null

        fun failure(): OcrPageFailure? {
            val index = active ?: return null
            if (pages[index] != 'U') return null
            pages[index] = 'F'
            return OcrPageFailure.validated(pages.concatToString(), options)
        }
    }

    fun createSearchablePdf(
        context: Context,
        sourceFd: ParcelFileDescriptor,
        targetFd: ParcelFileDescriptor,
        paramsJson: String = "{}",
        onProgress: (Int, Int, Boolean) -> Unit = { _, _, _ -> }
    ): String {
        var outcomes: Outcomes? = null
        return try {
            val options = OcrOptions.fromJson(paramsJson)
            val language = OcrLanguage.requireModel(options.language)
            val results = CapabilityIo.input(sourceFd.fileDescriptor).use {
                PDDocument.load(it, JailMemory.settings())
            }.use { document ->
                val count = document.numberOfPages
                require(count in 1..SecurityLimits.MAX_OUTPUT_FILES) { "Page count quota exceeded" }
                val selected = options.selectedPages(count)
                val inRange = BooleanArray(count)
                selected.forEach { inRange[it] = true }
                val coverage = arrayOfNulls<OcrCoverage>(count)
                val report = Outcomes(count, options, inRange)
                outcomes = report
                val originalText = if (options.includeMixedPages) {
                    var positions = 0
                    val rotations = IntArray(count)
                    selected.forEach { index ->
                        report.active = index
                        rotations[index] = OfficePageGeometry.read(document.getPage(index)).rotation
                        coverage[index] = OcrCoverage()
                        report.active = null
                    }
                    PdfTextExtractorWorker.extractPagesText(document, 1, count) { index, text ->
                        if (inRange[index]) {
                            require(++positions <= SecurityLimits.MAX_GRAPH_NODES) { "Too many OCR text regions" }
                            report.active = index
                            coverage[index]!!.record(text, rotations[index])
                            report.active = null
                        }
                    }
                } else PdfTextExtractorWorker.extractAllPagesText(document)
                val searchLayer = PdfReplacementText(document)
                var completed = 0
                onProgress(0, selected.size, false)
                withRecognizedPages(
                    context, sourceFd, count, language,
                    needsOcr = { index ->
                        report.active = index
                        val needed = inRange[index] && (originalText[index].isBlank() || options.includeMixedPages) &&
                            document.getPage(index).hasContents()
                        report.active = null
                        needed
                    },
                    renderScale = options.renderScale,
                    bandGeometry = { OfficePageGeometry.read(document.getPage(it)) },
                    onRecognitionStart = { report.active = it }
                ) { index, recognized, _ ->
                    if (inRange[index]) {
                        val existing = originalText[index].isNotBlank()
                        val added = recognized != null && appendSearchLayer(document, document.getPage(index),
                            recognized, searchLayer, coverage[index].takeIf { existing })
                        report.pages[index] = when {
                            added -> 'A'
                            existing -> 'E'
                            else -> 'N'
                        }
                        coverage[index] = null
                        report.active = null
                        onProgress(++completed, selected.size, false)
                    }
                }
                searchLayer.finish()
                onProgress(selected.size, selected.size, true)
                boundedFileOutput(targetFd.fileDescriptor).use { document.save(it) }
                report.pages.concatToString()
            }
            JSONObject().put("success", true).put("pages", results.length).put("pageResults", results).toString()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            outcomes?.failure()?.let { throw it }
            JSONObject().put("success", false).put("error", "OCR failed").toString()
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
        bandGeometry: ((Int) -> OfficePageGeometry)? = null,
        onPage: (Int, RecognizedPage?) -> Unit
    ) = withRecognizedPages(context, source, pageCount, language, needsOcr, renderScale, bandGeometry) { index, page, _ ->
        onPage(index, page)
    }

    /** The rendered page is borrowed for this callback only and recycled on return. */
    internal fun withRecognizedPages(
        context: Context,
        source: ParcelFileDescriptor,
        pageCount: Int,
        language: OcrLanguage,
        needsOcr: (Int) -> Boolean,
        renderScale: Float = OcrOptions.DEFAULT_RENDER_SCALE,
        bandGeometry: ((Int) -> OfficePageGeometry)? = null,
        recognitionCopy: ((Bitmap) -> Bitmap?)? = null,
        onRecognitionStart: (Int) -> Unit = {},
        onPage: (Int, RecognizedPage?, Bitmap?) -> Unit
    ) {
        require(pageCount in 0..SecurityLimits.MAX_OUTPUT_FILES)
        val selected = BooleanArray(pageCount, needsOcr)
        if (selected.none { it }) {
            for (index in selected.indices) onPage(index, null, null)
            return
        }
        openRenderer(source).use { renderer ->
            require(renderer.pageCount == pageCount) { "Renderer page count mismatch" }
            OcrBackendFactory.create(context, language).use { backend ->
                for (index in selected.indices) {
                    if (!selected[index]) {
                        onPage(index, null, null)
                        continue
                    }
                    onRecognitionStart(index)
                    if (renderScale == 3f && recognitionCopy == null) {
                        val detailed = renderer.openPage(index).use { OcrBands.recognize(it, backend, requireNotNull(bandGeometry)(index)) }
                        if (detailed != null) {
                            onPage(index, detailed, null)
                            continue
                        }
                    }
                    val bitmap = renderer.openPage(index).use { render(it, renderScale) }
                    try {
                        val copy = recognitionCopy?.invoke(bitmap)
                        val result = try {
                            OcrResultBounds.enforce(backend.recognize(copy ?: bitmap), bitmap.width.toFloat(), bitmap.height.toFloat())
                        } finally {
                            if (copy !== bitmap) copy?.recycle()
                        }
                        onPage(index, RecognizedPage(bitmap.width, bitmap.height, result), bitmap)
                    } finally {
                        bitmap.recycle()
                    }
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

    private fun render(page: PdfRenderer.Page, renderScale: Float): Bitmap {
        val scale = minOf(renderScale.toDouble(), 2048.0 / maxOf(page.width, page.height))
        val (width, height) = SecurityLimits.safeRenderSize(page.width.toDouble(), page.height.toDouble(), scale)
        val bitmap = createBitmap(width, height)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            return bitmap
        } catch (failure: Throwable) {
            bitmap.recycle()
            throw failure
        }
    }

    private fun appendSearchLayer(
        document: PDDocument,
        page: PDPage,
        recognized: RecognizedPage,
        searchLayer: PdfReplacementText,
        existing: OcrCoverage?
    ): Boolean {
        if (recognized.result.blocks.isEmpty()) return false
        val crop = page.cropBox
        val x = crop.lowerLeftX
        val y = crop.lowerLeftY
        val width = crop.width
        val height = crop.height
        require(listOf(x, y, width, height).all { it.isFinite() } && width > 0f && height > 0f) {
            "Invalid OCR page geometry"
        }
        val rotation = ((page.rotation % 360) + 360) % 360
        require(rotation % 90 == 0) { "Unsupported OCR page rotation" }
        val quarterTurn = rotation == 90 || rotation == 270
        val displayHeight = if (quarterTurn) width else height
        val scaleX = (if (quarterTurn) height else width) / recognized.width
        val scaleY = displayHeight / recognized.height
        val additions = recognized.result.blocks.asSequence().flatMap { it.lines.asSequence() }
            .flatMap { it.elements.asSequence() }.filter { element ->
                if (element.text.isBlank()) return@filter false
                val box = requireNotNull(element.boundingBox) { "Missing OCR word coordinates" }
                require(box.width() > 0f && box.height() > 0f) { "Invalid OCR word coordinates" }
                existing?.overlaps(box, scaleX, scaleY) != true
            }.toList()
        if (additions.isEmpty()) return false
        PDPageContentStream(document, page, PDPageContentStream.AppendMode.APPEND, true, true).use { stream ->
            stream.saveGraphicsState()
            stream.transform(when (rotation) {
                90 -> Matrix(0f, 1f, -1f, 0f, x + width, y)
                180 -> Matrix(-1f, 0f, 0f, -1f, x + width, y + height)
                270 -> Matrix(0f, -1f, 1f, 0f, x, y + height)
                else -> Matrix(1f, 0f, 0f, 1f, x, y)
            })
            for (element in additions) {
                val box = requireNotNull(element.boundingBox)
                searchLayer.writeInvisibleText(
                    stream, element.text.trim(), width = box.width() * scaleX,
                    emSize = (box.height() * scaleY).coerceIn(1f, 144f),
                    x = box.left * scaleX, y = displayHeight - box.bottom * scaleY
                )
            }
            stream.restoreGraphicsState()
        }
        return true
    }
}
