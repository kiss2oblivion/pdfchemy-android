package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.security.SecurityLimits
import com.pdfchemy.app.jail.CapabilityIo
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    private class VerificationLimit : Exception()

    // R means a bounded render and referenced content checks succeeded. D is
    // renderable but damaged, F is not renderable, U means no sufficient check.
    private fun checkPages(pdf: PDDocument, fd: ParcelFileDescriptor, check: () -> Unit): String {
        val count = pdf.numberOfPages
        require(count in 1..SecurityLimits.MAX_PAGE_COUNT)
        val results = CharArray(count) { 'U' }
        val samples = minOf(SecurityLimits.MAX_REPAIR_CHECKS, count)
        var decodeBudget = 24L * 1024 * 1024
        val decoded = java.util.Collections.newSetFromMap(
            java.util.IdentityHashMap<com.tom_roush.pdfbox.cos.COSBase, Boolean>()
        )
        val renderer = try {
            PdfOcrEngineWorker.openRenderer(fd)
        } catch (_: Exception) {
            check()
            return String(results)
        }
        renderer.use {
            if (renderer.pageCount != count) return String(results)
            VisibleRegions(fd, check).use { regions ->
                val collector = VisiblePageCollector(regions, check)
                for (ordinal in 0 until samples) {
                    check()
                    val i = ordinal * (count - 1) / (samples - 1).coerceAtLeast(1)
                    try {
                        renderer.openPage(i).use { page ->
                            val (w, h) = SecurityLimits.safeRenderSize(
                                page.width.toDouble(), page.height.toDouble(), 512.0 / maxOf(page.width, page.height)
                            )
                            val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                            try {
                                image.eraseColor(Color.WHITE)
                                page.render(image, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            } finally { image.recycle() }
                        }
                    } catch (_: Exception) {
                        check()
                        results[i] = 'F'
                        continue
                    }
                    check()
                    results[i] = try {
                        val page = pdf.getPage(i)
                        val contents = page.cosObject.getDictionaryObject(com.tom_roush.pdfbox.cos.COSName.CONTENTS)
                        when (contents) {
                            null, is com.tom_roush.pdfbox.cos.COSStream -> Unit
                            is com.tom_roush.pdfbox.cos.COSArray -> {
                                if (contents.size() > SecurityLimits.MAX_GRAPH_NODES) throw VerificationLimit()
                                for (n in 0 until contents.size()) {
                                    require(contents.getObject(n) is com.tom_roush.pdfbox.cos.COSStream)
                                }
                            }
                            else -> error("Invalid content stream")
                        }
                        collector.visit(i, page, PaintedImageVisitor { _, _, image, _ ->
                            if (image.cosObject !in decoded) {
                                val pixels = image.width.toLong() * image.height
                                if (pixels > minOf(decodeBudget, SecurityLimits.MAX_RENDER_PIXELS)) throw VerificationLimit()
                                decodeBudget -= pixels
                                SafePdfImage.decode(image).recycle()
                                decoded.add(image.cosObject)
                            }
                        }, verifyResources = true)
                        'R'
                    } catch (_: VerificationLimit) {
                        'U'
                    } catch (failure: Exception) {
                        check()
                        if (failure is UnsupportedPageCheck) 'U' else 'D'
                    }
                }
            }
        }
        return String(results)
    }

    suspend fun repair(sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor): String {
        val job = currentCoroutineContext()
        job.ensureActive()
        JailQuotas.enforceFileSize(sourceFd)
        fun copy(input: java.io.InputStream, output: java.io.OutputStream) {
            val buffer = ByteArray(64 * 1024)
            while (true) {
                job.ensureActive()
                val read = input.read(buffer)
                if (read < 0) return
                output.write(buffer, 0, read)
            }
        }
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
                ParcelFileDescriptor.AutoCloseInputStream(sourceFd.dup()).use { copy(it, output) }
                if (eofRestored) output.write("\n%%EOF\n".toByteArray())
            }

            val recoveredPages = FileInputStream(normalized).use { input ->
                PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { document ->
                    require(!document.isEncrypted) { "Unlock the document before repair" }
                    require(document.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT) { "Invalid recovered page count" }
                    job.ensureActive()
                    com.pdfchemy.app.jail.boundedFileOutput(rebuilt).use { document.save(it) }
                    document.numberOfPages
                }
            }

            val checks = FileInputStream(rebuilt).use { input ->
                PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { pdf ->
                    require(pdf.numberOfPages == recoveredPages) { "Rebuilt PDF failed page-tree verification" }
                    CapabilityIo.fd(rebuilt).use { fd -> checkPages(pdf, fd) { job.ensureActive() } }
                }
            }
            job.ensureActive()
            require(checks.any { it != 'F' }) { "No recovered page can be rendered" }

            FileInputStream(rebuilt).use { input ->
                com.pdfchemy.app.jail.boundedFileOutput(targetFd.fileDescriptor).use { output ->
                    copy(input, output)
                }
            }
            return JSONObject()
                .put("success", true)
                .put("sourcePages", sourcePages)
                .put("recoveredPages", recoveredPages)
                .put("headerRestored", headerRestored)
                .put("eofRestored", eofRestored)
                .put("rebuildVerified", true)
                .put("pageChecks", checks)
                .toString()
        } finally {
            normalized.delete()
            rebuilt.delete()
        }
    }
}
