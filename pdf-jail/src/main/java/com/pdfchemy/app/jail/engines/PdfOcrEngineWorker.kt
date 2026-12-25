package com.pdfchemy.app.jail.engines

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import com.pdfchemy.app.jail.OcrOptions
import com.pdfchemy.app.jail.ocr.OcrBackendFactory
import com.pdfchemy.app.jail.ocr.OcrResultBounds
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.util.Matrix
import org.json.JSONObject
import com.pdfchemy.app.jail.boundedFileOutput

object PdfOcrEngineWorker {

    fun createSearchablePdf(
        context: Context,
        sourceFd: ParcelFileDescriptor,
        targetFd: ParcelFileDescriptor,
        paramsJson: String = "{}",
        onProgress: (Int, Int, Boolean) -> Unit = { _, _, _ -> }
    ): String {
        val options = OcrOptions.fromJson(paramsJson)
        val ocrBackend = OcrBackendFactory.create(context, options.language)
        var renderer: PdfRenderer? = null
        var document: PDDocument? = null

        try {
            val loadedDocument = com.pdfchemy.app.jail.CapabilityIo.input(sourceFd.fileDescriptor).use {
                PDDocument.load(it, com.pdfchemy.app.jail.JailMemory.settings())
            }
            document = loadedDocument
            android.system.Os.lseek(sourceFd.fileDescriptor, 0, android.system.OsConstants.SEEK_SET)
            renderer = PdfRenderer(sourceFd)
            val pageCount = renderer.pageCount
            if (pageCount <= 0) {
                return JSONObject().put("success", false).put("error", "No pages to OCR").toString()
            }
            require(pageCount <= com.pdfchemy.app.security.SecurityLimits.MAX_OUTPUT_FILES) { "Page count quota exceeded" }
            require(loadedDocument.numberOfPages == pageCount) { "Renderer page count mismatch" }
            val selectedPages = options.selectedPages(pageCount)
            val embeddedFont by lazy {
                PDFBoxResourceLoader.getStream("com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf").use {
                    PDType0Font.load(loadedDocument, it, true)
                }
            }

            onProgress(0, selectedPages.size, false)
            for ((completedOffset, i) in selectedPages.withIndex()) {
                val page = renderer.openPage(i)
                var bitmap: Bitmap? = null
                var contentStream: PDPageContentStream? = null
                try {
                    val originalPage = loadedDocument.getPage(i)
                    val media = originalPage.mediaBox
                    val crop = originalPage.cropBox ?: media
                    require(listOf(
                        media.lowerLeftX, media.lowerLeftY, media.upperRightX, media.upperRightY,
                        crop.lowerLeftX, crop.lowerLeftY, crop.upperRightX, crop.upperRightY
                    ).all { it.isFinite() }) { "Invalid page geometry" }
                    if (originalPage.cosObject.containsKey(COSName.USER_UNIT)) {
                        val unit = originalPage.cosObject.getFloat(COSName.USER_UNIT, 1f)
                        require(unit.isFinite() && unit > 0f) { "Invalid page unit" }
                    }
                    val rotation = ((originalPage.rotation % 360) + 360) % 360
                    val pageWidth = if (rotation == 90 || rotation == 270) crop.height else crop.width
                    val pageHeight = if (rotation == 90 || rotation == 270) crop.width else crop.height
                    require(pageWidth.isFinite() && pageHeight.isFinite() && pageWidth > 0f && pageHeight > 0f) {
                        "Invalid page geometry"
                    }

                    val maxDim = maxOf(pageWidth, pageHeight)
                    val renderScale = minOf(options.renderScale, 2048f / maxDim)
                    val bmpWidth = (pageWidth * renderScale).toInt().coerceIn(1, 2048)
                    val bmpHeight = (pageHeight * renderScale).toInt().coerceIn(1, 2048)
                    bitmap = run {
                        com.pdfchemy.app.security.SecurityLimits.requirePixels(bmpWidth, bmpHeight)
                        createBitmap(bmpWidth, bmpHeight)
                    }
                    android.graphics.Canvas(bitmap).drawColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                    val rawResult = ocrBackend.recognize(bitmap)
                    val ocrResult = OcrResultBounds.enforce(rawResult, bmpWidth.toFloat(), bmpHeight.toFloat())
                    if (ocrResult.blocks.isNotEmpty()) {
                        // Append to the original page: text, vectors, images and annotations remain intact.
                        contentStream = PDPageContentStream(
                            document,
                            originalPage,
                            PDPageContentStream.AppendMode.APPEND,
                            true,
                            true
                        )
                        val x = crop.lowerLeftX
                        val y = crop.lowerLeftY
                        val w = crop.width
                        val h = crop.height
                        contentStream.transform(when (rotation) {
                            90 -> Matrix(0f, 1f, -1f, 0f, x + w, y)
                            180 -> Matrix(-1f, 0f, 0f, -1f, x + w, y + h)
                            270 -> Matrix(0f, -1f, 1f, 0f, x, y + h)
                            else -> Matrix(1f, 0f, 0f, 1f, x, y)
                        })
                        contentStream.setGraphicsStateParameters(PDExtendedGraphicsState().apply {
                            nonStrokingAlphaConstant = 0.0f
                        })

                        for (block in ocrResult.blocks) {
                            for (line in block.lines) {
                                for (element in line.elements) {
                                    val box = element.boundingBox ?: continue
                                    val text = element.text.trim()
                                    if (text.isEmpty()) continue

                                    val scaleX = pageWidth / bmpWidth.toFloat()
                                    val scaleY = pageHeight / bmpHeight.toFloat()
                                    val textX = (box.left * scaleX).coerceIn(0f, pageWidth)
                                    val textY = (pageHeight - (box.bottom * scaleY)).coerceIn(0f, pageHeight)
                                    val elementHeight = (box.height() * scaleY).coerceIn(0f, pageHeight)
                                    val fontSize = elementHeight.coerceIn(4f, 72f)

                                    // Unicode glyphs are embedded and subset. Missing glyphs fail the operation;
                                    // never replace recognized text with lossy ASCII transliteration.
                                    contentStream.beginText()
                                    contentStream.setFont(embeddedFont, fontSize)
                                    contentStream.newLineAtOffset(textX, textY)
                                    contentStream.showText(text)
                                    contentStream.endText()
                                }
                            }
                        }
                    }
                } finally {
                    try { contentStream?.close() } catch (_: Exception) {}
                    bitmap?.recycle()
                    page.close()
                }
                onProgress(completedOffset + 1, selectedPages.size, false)
            }
            onProgress(selectedPages.size, selectedPages.size, true)

            boundedFileOutput(targetFd.fileDescriptor).use { output ->
                loadedDocument.save(output)
            }
            return JSONObject().put("success", true).toString()
        } catch (e: Exception) {
            return JSONObject().put("success", false).put("error", e.message).toString()
        } finally {
            try { document?.close() } catch (_: Exception) {}
            try { renderer?.close() } catch (_: Exception) {}
            ocrBackend.close()
        }
    }
}
