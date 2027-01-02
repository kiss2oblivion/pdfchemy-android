package com.pdfchemy.app.jail.engines

import android.os.ParcelFileDescriptor
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.jail.ReaderScratch
import com.pdfchemy.app.jail.capabilityInput
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.pdfparser.PDFParser
import com.tom_roush.pdfbox.pdmodel.PDDocument

/** Read-only startup on a verified input. PDFBox normally charges both the complete
 * input and copies of its raw COS streams to the same 32 MiB scratch allocator. */
internal fun <T> readReaderDocument(source: ParcelFileDescriptor, inspect: (PDDocument) -> T): T {
    val size = source.statSize
    require(size in 1..SecurityLimits.MAX_PDF_FILESIZE)
    return capabilityInput(source.fileDescriptor).use { input ->
        if (size <= SecurityLimits.MAX_PARSER_MEMORY_BYTES / 4) {
            return@use PDDocument.load(input, "", JailMemory.settings()).use(inspect)
        }
        ReaderScratch().use { scratch ->
            val data = scratch.createBuffer(input)
            require(data.length() == size)
            val parser = PDFParser(data, "", scratch)
            parser.parse()
            parser.pdDocument.use(inspect).also { scratch.requireHealthy() }
        }
    }
}
