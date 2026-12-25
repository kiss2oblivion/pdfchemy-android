package com.pdfchemy.app.jail.engines

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.json.JSONObject
import com.pdfchemy.app.jail.capabilityInput as FileInputStream

object PdfRepairEngineWorker {
    private fun readAt(fd: ParcelFileDescriptor, offset: Long, size: Int): ByteArray {
        Os.lseek(fd.fileDescriptor, offset, OsConstants.SEEK_SET)
        val bytes = ByteArray(size)
        val count = Os.read(fd.fileDescriptor, bytes, 0, size)
        return bytes.copyOf(count.coerceAtLeast(0))
    }

    private fun inspectPages(sourceFd: ParcelFileDescriptor): Pair<Int, Boolean>? = try {
        FileInputStream(sourceFd.fileDescriptor).use { input ->
            PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { document ->
                document.numberOfPages to document.isEncrypted
            }
        }
    } catch (_: Exception) {
        null
    }

    fun diagnose(sourceFd: ParcelFileDescriptor): String {
        JailQuotas.enforceFileSize(sourceFd)
        val prefix = String(readAt(sourceFd, 0, 1024), Charsets.US_ASCII)
        val suffix = String(readAt(sourceFd, (sourceFd.statSize - 1024).coerceAtLeast(0), 1024), Charsets.US_ASCII)
        Os.lseek(sourceFd.fileDescriptor, 0, OsConstants.SEEK_SET)
        val hasHeader = prefix.contains("%PDF-")
        val hasEof = suffix.contains("%%EOF")
        val inspection = inspectPages(sourceFd)
        val pages = inspection?.first ?: 0
        val encrypted = inspection?.second ?: false
        val readable = pages > 0
        val issue = when {
            readable && hasHeader && hasEof -> "PDFBox read the page tree; a clean rewrite is available"
            readable -> "Page tree is readable, but header or EOF damage was detected"
            else -> "The original page tree is not readable; header/EOF normalization will be attempted"
        }
        val stages = buildString {
            append(if (hasHeader) "Header detected" else "Header missing or not at the file start")
            append("; ")
            append(if (hasEof) "EOF detected" else "EOF missing from the file tail")
            append("; ")
            append(if (readable) "Original load recovered $pages page(s)" else "Original load did not recover a readable page")
        }
        return JSONObject()
            .put("hasValidHeader", hasHeader)
            .put("hasValidEof", hasEof)
            .put("recoveredPages", pages)
            .put("isEncrypted", encrypted)
            .put("pageTreeReadable", readable)
            .put("issueSummary", issue)
            .put("stageSummary", stages)
            .toString()
    }

    fun repair(sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor): String {
        JailQuotas.enforceFileSize(sourceFd)
        val sourcePages = inspectPages(sourceFd)?.first ?: 0
        val prefix = String(readAt(sourceFd, 0, 64 * 1024), Charsets.ISO_8859_1)
        val suffix = String(readAt(sourceFd, (sourceFd.statSize - 1024).coerceAtLeast(0), 1024), Charsets.US_ASCII)
        val headerIndex = prefix.indexOf("%PDF-")
        val headerRestored = headerIndex < 0
        val eofRestored = !suffix.contains("%%EOF")
        val normalized = com.pdfchemy.app.jail.JailScratch.createTempFile("repair_normalized_", ".pdf")
        val rebuilt = com.pdfchemy.app.jail.JailScratch.createTempFile("repair_rebuilt_", ".pdf")
        try {
            com.pdfchemy.app.jail.boundedFileOutput(normalized).use { output ->
                if (headerRestored) output.write("%PDF-1.7\n".toByteArray())
                Os.lseek(sourceFd.fileDescriptor, headerIndex.coerceAtLeast(0).toLong(), OsConstants.SEEK_SET)
                ParcelFileDescriptor.AutoCloseInputStream(sourceFd.dup()).use { it.copyTo(output) }
                if (eofRestored) output.write("\n%%EOF\n".toByteArray())
            }

            val recoveredPages = FileInputStream(normalized).use { input ->
                PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { document ->
                    require(document.numberOfPages > 0) { "Repair recovered no readable pages" }
                    com.pdfchemy.app.jail.boundedFileOutput(rebuilt).use { document.save(it) }
                    document.numberOfPages
                }
            }

            val verifiedPages = FileInputStream(rebuilt).use { input ->
                PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { it.numberOfPages }
            }
            require(verifiedPages == recoveredPages && verifiedPages > 0) {
                "Rebuilt PDF failed page-tree verification"
            }

            FileInputStream(rebuilt).use { input ->
                com.pdfchemy.app.jail.boundedFileOutput(targetFd.fileDescriptor).use { output ->
                    input.copyTo(output)
                }
            }
            return JSONObject()
                .put("success", true)
                .put("sourcePages", sourcePages)
                .put("recoveredPages", recoveredPages)
                .put("headerRestored", headerRestored)
                .put("eofRestored", eofRestored)
                .put("rebuildVerified", true)
                .toString()
        } finally {
            normalized.delete()
            rebuilt.delete()
        }
    }
}
