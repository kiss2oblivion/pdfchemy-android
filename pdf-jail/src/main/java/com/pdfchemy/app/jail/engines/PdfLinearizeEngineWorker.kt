package com.pdfchemy.app.jail.engines

import android.os.ParcelFileDescriptor
import com.pdfchemy.app.jail.CapabilityIo
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.json.JSONObject

object PdfLinearizeEngineWorker {
    const val UNSUPPORTED_MESSAGE = "Fast Web View generation is not supported by the local engine"

    private val header = Regex("""%PDF-[0-9]+\.[0-9]+[^\r\n]*(?:\r\n|\r|\n)""")
    private val firstObject = Regex("""\d+\s+\d+\s+obj\b\s*""")
    private val comment = Regex("""%[^\r\n]*""")
    private val linearizedKey = Regex("""/Linearized(?=\s|[<>\[\]()/%]|$)""")
    private val hintArray = Regex("""/H\s*\[([^\]]*)]""")
    private const val HEADER_LIMIT = 4096

    fun checkLinearized(sourceFd: ParcelFileDescriptor): String {
        val prefix = CapabilityIo.input(sourceFd.fileDescriptor).use { input ->
            val bytes = ByteArray(HEADER_LIMIT)
            var size = 0
            while (size < bytes.size) {
                val count = input.read(bytes, size, bytes.size - size)
                if (count <= 0) break
                size += count
            }
            bytes.decodeToString(0, size)
        }
        return CapabilityIo.input(sourceFd.fileDescriptor).use { input ->
            PDDocument.load(input, JailMemory.settings()).use { document ->
                inspectDocument(document, prefix, sourceFd.statSize)
            }
        }
    }

    internal fun inspectDocument(document: PDDocument, prefix: String = "", fileSize: Long = -1L): String {
        require(document.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT) { "Invalid PDF page count" }
        return JSONObject()
            .put("isLinearized", false)
            .put("verificationStatus", "NOT_VERIFIED")
            .put("headerStatus", inspectHeader(prefix, fileSize, document.numberOfPages))
            .put("pageCount", document.numberOfPages)
            .toString()
    }

    internal fun inspectHeader(prefix: String, fileSize: Long, pageCount: Int): String {
        val headerEnd = header.find(prefix)?.range?.last?.plus(1) ?: return "NO_HEADER"
        val body = comment.replace(prefix.substring(headerEnd), "").trimStart()
        val start = firstObject.find(body)?.takeIf { it.range.first == 0 }?.range?.last?.plus(1) ?: return "NO_HEADER"
        if (!body.startsWith("<<", start)) return "NO_HEADER"
        val end = body.indexOf(">>", start + 2)
        if (end < 0) return "NO_HEADER"
        val dictionary = body.substring(start + 2, end)
        if (dictionary.any { it in "()<>" }) return "NO_HEADER"
        if (!linearizedKey.containsMatchIn(dictionary)) return "NO_HEADER"

        fun field(name: String): String? =
            Regex("""/$name\s+([0-9]+(?:\.[0-9]+)?)(?=[\s/>\[]|$)""").find(dictionary)?.groupValues?.get(1)
        val hints = hintArray.find(dictionary)?.groupValues?.get(1)?.trim()
            ?.split(Regex("""\s+"""))?.map { it.toLongOrNull() ?: -1L }.orEmpty()
        val looksConsistent = fileSize > 0 &&
            field("Linearized")?.toDoubleOrNull() == 1.0 &&
            field("L")?.toLongOrNull() == fileSize &&
            field("N")?.toIntOrNull() == pageCount &&
            field("O")?.toLongOrNull()?.let { it > 0 } == true &&
            listOf("E", "T").all { (field(it)?.toLongOrNull() ?: 0L) in 1 until fileSize } &&
            hints.size in setOf(2, 4) && hints.chunked(2).all { (offset, length) ->
                offset in 1 until fileSize && length in 1..fileSize - offset
            }
        return if (looksConsistent) "HEADER_PRESENT" else "INCONSISTENT_HEADER"
    }

    fun optimizeFastWebView(sourceFd: ParcelFileDescriptor, destFd: ParcelFileDescriptor): String {
        // Reject before reading input, allocating scratch, or writing any output capability.
        throw UnsupportedOperationException(UNSUPPORTED_MESSAGE)
    }
}
