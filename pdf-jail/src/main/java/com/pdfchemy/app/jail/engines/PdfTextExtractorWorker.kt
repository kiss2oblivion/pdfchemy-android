package com.pdfchemy.app.jail.engines

import android.content.Context
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.pdfchemy.app.security.*
import com.pdfchemy.app.logic.OcrLanguage

object PdfTextExtractorWorker {
    private class LimitedWriter : java.io.Writer() {
        val text = StringBuilder()
        override fun write(chars: CharArray, offset: Int, length: Int) {
            require(length <= SecurityLimits.MAX_TEXT_BYTES - text.length) { "Extracted text quota exceeded" }
            text.append(chars, offset, length)
        }
        override fun flush() {}
        override fun close() {}
    }
    fun extractAllPagesText(document: PDDocument): List<String> {
        if (document.numberOfPages == 0) return emptyList()
        return extractPagesText(document, 1, document.numberOfPages)
    }

    fun extractPagesText(
        document: PDDocument, firstPage: Int, lastPage: Int,
        onPosition: ((Int, com.tom_roush.pdfbox.text.TextPosition) -> Unit)? = null
    ): List<String> {
        require(firstPage in 1..lastPage && lastPage <= document.numberOfPages) { "Invalid text extraction page range" }
        val count = lastPage - firstPage + 1
        require(count <= SecurityLimits.MAX_OUTPUT_FILES) { "Page count quota exceeded" }
        val pages = MutableList(count) { "" }
        var totalBytes = 0
        val writer = LimitedWriter()
        val stripper = object : PDFTextStripper() {
            override fun processTextPosition(text: com.tom_roush.pdfbox.text.TextPosition) {
                onPosition?.invoke(currentPageNo - 1, text)
                super.processTextPosition(text)
            }

            override fun endPage(page: com.tom_roush.pdfbox.pdmodel.PDPage) {
                super.endPage(page)
                val text = writer.text.toString()
                totalBytes += text.toByteArray(Charsets.UTF_8).size
                require(totalBytes <= SecurityLimits.MAX_TEXT_BYTES) { "Extracted text quota exceeded" }
                pages[currentPageNo - firstPage] = text
                writer.text.setLength(0)
            }
        }.apply {
            startPage = firstPage
            endPage = lastPage
        }
        stripper.writeText(document, writer)
        return pages
    }

    internal fun readMissingPages(
        context: Context, fd: ParcelFileDescriptor, document: PDDocument, text: List<String>, language: OcrLanguage
    ): List<String> {
        val result = text.toMutableList()
        var totalBytes = 0
        PdfOcrEngineWorker.recognizePages(context, fd, document.numberOfPages, language, { index ->
            text[index].isBlank() && document.getPage(index).hasContents()
        }) { index, recognized ->
            if (recognized != null) result[index] = recognized.result.text
            totalBytes += result[index].toByteArray(Charsets.UTF_8).size
            require(totalBytes <= SecurityLimits.MAX_TEXT_BYTES) { "Extracted text quota exceeded" }
        }
        return result
    }

    fun extractText(context: Context, sourceFd: ParcelFileDescriptor, destFd: ParcelFileDescriptor, paramsJson: String): String {
        val params = org.json.JSONObject(paramsJson)
        val language = OcrLanguage.requireModel(params.optString("language", OcrLanguage.ENGLISH.model))
        val result = if (params.optBoolean("forceOcr", false)) extractUsingOcr(context, sourceFd, language) else {
            com.pdfchemy.app.jail.capabilityInput(sourceFd.fileDescriptor).use { input ->
                PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings())
            }.use { document ->
                readMissingPages(context, sourceFd, document, extractAllPagesText(document), language).joinToString("\n\n")
            }
        }
        SecurityLimits.enforceStringLength(result)
        com.pdfchemy.app.jail.boundedFileOutput(destFd.fileDescriptor).use { BoundedOutputStream(it).write(result.toByteArray(Charsets.UTF_8)) }
        return org.json.JSONObject().put("success", true).put("textLength", result.length).toString()
    }

    private fun extractUsingOcr(context: Context, fd: ParcelFileDescriptor, language: OcrLanguage): String {
        val count = PdfOcrEngineWorker.openRenderer(fd).use { it.pageCount }
        return buildString {
            PdfOcrEngineWorker.recognizePages(context, fd, count, language, { true }) { _, recognized ->
                val text = checkNotNull(recognized).result.text
                require(text.length + length < SecurityLimits.MAX_TEXT_BYTES) { "OCR text quota exceeded" }
                appendLine(text)
            }
        }
    }
}
