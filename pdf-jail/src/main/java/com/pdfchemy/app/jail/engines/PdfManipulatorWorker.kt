package com.pdfchemy.app.jail.engines

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import org.json.JSONArray
import com.pdfchemy.app.security.SecurityLimits
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import com.pdfchemy.app.jail.capabilityInput as FileInputStream
import com.pdfchemy.app.jail.boundedFileOutput as FileOutputStream

object PdfManipulatorWorker {

    fun mergePdfs(context: Context, sourceFds: Array<out ParcelFileDescriptor>, targetFd: ParcelFileDescriptor?): String {
        if (targetFd == null) {
            return JSONObject().put("success", false).put("error", "No target file descriptor provided").toString()
        }

        val inputStreams = mutableListOf<java.io.InputStream>()
        try {
            val merger = PDFMergerUtility()

            for (fd in sourceFds) {
                val stream = FileInputStream(fd.fileDescriptor)
                inputStreams.add(stream)
                merger.addSource(stream)
            }

            FileOutputStream(targetFd.fileDescriptor).use { out ->
                merger.destinationStream = out
                merger.mergeDocuments(com.pdfchemy.app.jail.JailMemory.settings())
            }

            return JSONObject().put("success", true).toString()
        } catch (e: Exception) {
            return JSONObject().put("success", false).put("error", e.message).toString()
        } finally {
            inputStreams.forEach { runCatching { it.close() } }
        }
    }

    suspend fun splitPdf(
        context: Context, sourceFd: ParcelFileDescriptor?, targetFds: Array<out ParcelFileDescriptor>, paramsJson: String
    ): String = PageRewrite.write(requireNotNull(sourceFd), targetFds.toList()) { count ->
        PageRequests.split(count, JSONObject(paramsJson), targetFds.size)
    }

    suspend fun planSplitByBlankPages(context: Context, sourceFd: ParcelFileDescriptor?, paramsJson: String): String {
        if (sourceFd == null) return JSONObject().put("success", false).put("error", "No source fd").toString()

        var renderer: PdfRenderer? = null
        try {
            val params = JSONObject(paramsJson)
            val whiteThreshold = params.optDouble("whiteThreshold", 0.999).toFloat()

            renderer = PdfOcrEngineWorker.openRenderer(sourceFd)
            val totalPages = renderer.pageCount
            require(totalPages in 1..SecurityLimits.MAX_PAGE_COUNT)

            val splitGroups = mutableListOf<MutableList<Int>>()
            var currentGroup = mutableListOf<Int>()
            val sampleW = 72
            val sampleH = 96
            val sampleBmp = run { com.pdfchemy.app.security.SecurityLimits.requirePixels(sampleW, sampleH); createBitmap(sampleW, sampleH) }
            val pixels = IntArray(sampleW * sampleH)

            try {
                for (i in 0 until totalPages) {
                    currentCoroutineContext().ensureActive()
                    var page: PdfRenderer.Page? = null
                    val isBlank = try {
                        page = renderer.openPage(i)
                        sampleBmp.eraseColor(Color.WHITE)
                        page.render(sampleBmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        sampleBmp.getPixels(pixels, 0, sampleW, 0, 0, sampleW, sampleH)

                        // 5% margin inset to ignore scanner feed edge shadows, staple holes, and roller marks
                        val insetX = (sampleW * 0.05f).toInt().coerceAtLeast(2)
                        val insetY = (sampleH * 0.05f).toInt().coerceAtLeast(2)
                        var evaluatedPixels = 0
                        var nonWhite = 0

                        for (y in insetY until (sampleH - insetY)) {
                            val rowOffset = y * sampleW
                            for (x in insetX until (sampleW - insetX)) {
                                val p = pixels[rowOffset + x]
                                val r = (p shr 16) and 0xFF
                                val g = (p shr 8) and 0xFF
                                val b = p and 0xFF
                                val lum = (0.299f * r + 0.587f * g + 0.114f * b)
                                if (lum < 235f) {
                                    nonWhite++
                                }
                                evaluatedPixels++
                            }
                        }
                        val whiteRatio = if (evaluatedPixels > 0) {
                            (evaluatedPixels - nonWhite).toFloat() / evaluatedPixels.toFloat()
                        } else 1.0f

                        val effectiveThreshold = minOf(whiteThreshold, 0.992f)
                        whiteRatio >= effectiveThreshold
                    } catch (e: Exception) {
                        false
                    } finally {
                        page?.close()
                    }

                    if (isBlank) {
                        if (currentGroup.isNotEmpty()) {
                            splitGroups.add(currentGroup)
                            currentGroup = mutableListOf()
                        }
                    } else {
                        currentGroup.add(i)
                    }
                }
                if (currentGroup.isNotEmpty()) {
                    splitGroups.add(currentGroup)
                }
            } finally {
                sampleBmp.recycle()
            }

            if (splitGroups.size > com.pdfchemy.app.jail.engines.JailQuotas.MAX_OUTPUT_FILES) {
                return JSONObject().put("success", false).put("error", "Too many groups planned").toString()
            }
            val groupsArray = JSONArray()
            for (g in splitGroups) {
                val arr = JSONArray()
                for (pIdx in g) arr.put(pIdx)
                groupsArray.put(arr)
            }
            return JSONObject().put("success", true).put("groups", groupsArray).toString()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            return JSONObject().put("success", false).put("error", e.message).toString()
        } finally {
            try { renderer?.close() } catch (e: Exception) {}
        }
    }

    suspend fun planSplitByBookmarks(context: Context, sourceFd: ParcelFileDescriptor?): String {
        val job = currentCoroutineContext()
        val check = { job.ensureActive() }
        return FileInputStream(requireNotNull(sourceFd).fileDescriptor).use { input ->
            PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { pdf ->
                require(pdf.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT)
                PageGraph(pdf, check).preflight()
                val pages = pdf.pages.toList()
                val starts = PageReferences(pdf, pages, pages.indices.toSet(), check).chapterStarts()
                val groups = JSONArray()
                for ((i, start) in starts.withIndex()) {
                    check()
                    val end = starts.getOrNull(i + 1) ?: pages.size
                    val group = JSONArray()
                    for (page in start until end) group.put(page)
                    groups.put(group)
                }
                JSONObject().put("success", true).put("groups", groups).toString()
            }
        }
    }

    suspend fun deletePages(
        context: Context, sourceFd: ParcelFileDescriptor?, targetFd: ParcelFileDescriptor?, paramsJson: String
    ): String = PageRewrite.write(requireNotNull(sourceFd), listOf(requireNotNull(targetFd))) { count ->
        listOf(PageRequests.delete(count, JSONObject(paramsJson)))
    }

    suspend fun rotatePdf(
        context: Context, sourceFd: ParcelFileDescriptor?, targetFd: ParcelFileDescriptor?, paramsJson: String
    ): String = PageRewrite.write(requireNotNull(sourceFd), listOf(requireNotNull(targetFd))) { count ->
        listOf(PageRequests.rotate(count, JSONObject(paramsJson)))
    }

    fun protectPdf(context: Context, sourceFd: ParcelFileDescriptor?, targetFd: ParcelFileDescriptor?, paramsJson: String): String {
        if (sourceFd == null || targetFd == null) return JSONObject().put("success", false).put("error", "Missing FDs").toString()
        var document: PDDocument? = null
        try {
            val params = JSONObject(paramsJson)
            val userPassword = params.optString("userPassword", "")
            var ownerPassword = params.optString("ownerPassword", "")

            // Remove ambiguity: if owner password is empty or identical to user password,
            // opening with user password grants owner rights. Generate a secure random owner password.
            if (ownerPassword.isEmpty() || ownerPassword == userPassword) {
                ownerPassword = java.util.UUID.randomUUID().toString() + java.util.UUID.randomUUID().toString()
            }

            FileInputStream(sourceFd.fileDescriptor).use { inputStream ->
                document = PDDocument.load(inputStream, com.pdfchemy.app.jail.JailMemory.settings())

                val accessPermission = com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission()
                accessPermission.setCanPrint(params.optBoolean("canPrint", true))
                accessPermission.setCanPrintFaithful(if (params.has("canPrintFaithful")) params.optBoolean("canPrintFaithful", true) else params.optBoolean("canPrintDegraded", true))
                accessPermission.setCanModify(params.optBoolean("canModify", true))
                accessPermission.setCanModifyAnnotations(params.optBoolean("canModifyAnnotations", true))
                accessPermission.setCanExtractContent(params.optBoolean("canExtractContent", true))
                accessPermission.setCanExtractForAccessibility(params.optBoolean("canExtractForAccessibility", true))
                accessPermission.setCanAssembleDocument(params.optBoolean("canAssembleDocument", true))
                accessPermission.setCanFillInForm(params.optBoolean("canFillInForm", true))

                val spp = com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy(ownerPassword, userPassword, accessPermission)
                spp.encryptionKeyLength = 256 // Enforce 256-bit AES
                spp.permissions = accessPermission

                document!!.protect(spp)

                FileOutputStream(targetFd.fileDescriptor).use { out ->
                    document!!.save(out)
                }
            }
            return JSONObject().put("success", true).toString()
        } catch (e: Exception) {
            return JSONObject().put("success", false).put("error", e.message).toString()
        } finally {
            try { document?.close() } catch (e: Exception) {}
        }
    }

    fun unlockPdf(context: Context, sourceFd: ParcelFileDescriptor?, targetFd: ParcelFileDescriptor?, paramsJson: String): String {
        if (sourceFd == null || targetFd == null) return JSONObject().put("success", false).put("error", "Missing FDs").toString()
        var document: PDDocument? = null
        try {
            val params = JSONObject(paramsJson)
            val password = params.optString("password", "")

            FileInputStream(sourceFd.fileDescriptor).use { inputStream ->
                document = PDDocument.load(inputStream, password, com.pdfchemy.app.jail.JailMemory.settings())
                document!!.isAllSecurityToBeRemoved = true

                FileOutputStream(targetFd.fileDescriptor).use { out ->
                    document!!.save(out)
                }
            }
            return JSONObject().put("success", true).toString()
        } catch (e: Exception) {
            return JSONObject().put("success", false).put("error", e.message).toString()
        } finally {
            try { document?.close() } catch (e: Exception) {}
        }
    }

    fun checkEncryption(context: Context, sourceFd: ParcelFileDescriptor?): String {
        if (sourceFd == null) return JSONObject().put("success", false).put("error", "Missing source Fd").toString()
        try {
            FileInputStream(sourceFd.fileDescriptor).use { inputStream ->
                PDDocument.load(inputStream, "", com.pdfchemy.app.jail.JailMemory.settings()).use { doc ->
                    return JSONObject().put("success", true).put("isEncrypted", doc.isEncrypted).toString()
                }
            }
        } catch (e: com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException) {
            return JSONObject().put("success", true).put("isEncrypted", true).toString()
        } catch (e: Exception) {
            return JSONObject().put("success", false).put("error", e.message).toString()
        }
    }

    fun pdfToImages(context: Context, sourceFd: ParcelFileDescriptor?, targetFds: Array<out ParcelFileDescriptor>, paramsJson: String): String {
        if (sourceFd == null) return JSONObject().put("success", false).put("error", "Missing source Fd").toString()
        var renderer: PdfRenderer? = null
        try {
            val params = JSONObject(paramsJson)
            val quality = params.optInt("quality", 100)
            val formatStr = params.optString("format", "jpeg").lowercase()
            val format = if (formatStr == "png") Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            val scale = params.optDouble("scale", 2.0)
            if (scale <= 0) {
                return JSONObject().put("success", false).put("error", "Invalid scale").toString()
            }

            renderer = PdfRenderer(sourceFd)
            val totalPages = renderer.pageCount

            // Require exact targetFds count matching
            if (targetFds.size != totalPages) {
                return JSONObject().put("success", false).put("error", "Target FDs do not match page count").toString()
            }

            val count = targetFds.size
            for (i in 0 until count) {
                var page: PdfRenderer.Page? = null
                var bitmap: Bitmap? = null
                try {
                    page = renderer.openPage(i)
                    val expectedW = (page.width * scale).toLong()
                    val expectedH = (page.height * scale).toLong()

                    if (expectedW > com.pdfchemy.app.jail.engines.JailQuotas.MAX_RENDER_DIMENSION || expectedH > com.pdfchemy.app.jail.engines.JailQuotas.MAX_RENDER_DIMENSION) {
                        return JSONObject().put("success", false).put("error", "Page dimensions exceed maximum allowed").toString()
                    }
                    if (expectedW * expectedH > com.pdfchemy.app.jail.engines.JailQuotas.MAX_RENDER_PIXELS) {
                        return JSONObject().put("success", false).put("error", "Page pixel count exceeds maximum allowed").toString()
                    }

                    val w = expectedW.toInt()
                    val h = expectedH.toInt()
                    bitmap = run { com.pdfchemy.app.security.SecurityLimits.requirePixels(w, h); createBitmap(w, h) }
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                    FileOutputStream(targetFds[i].fileDescriptor).use { out ->
                        bitmap.compress(format, quality, out)
                    }
                } finally {
                    try { bitmap?.recycle() } catch (e: Exception) {}
                    try { page?.close() } catch (e: Exception) {}
                }
            }
            return JSONObject().put("success", true).put("renderedCount", count).put("totalPages", totalPages).toString()
        } catch (e: Exception) {
            return JSONObject().put("success", false).put("error", e.message).toString()
        } finally {
            try { renderer?.close() } catch (e: Exception) {}
        }
    }

    fun getPageCount(context: Context, sourceFd: ParcelFileDescriptor): String {
        var renderer: android.graphics.pdf.PdfRenderer? = null
        return try {
            renderer = android.graphics.pdf.PdfRenderer(sourceFd)
            val pageCount = renderer.pageCount
            org.json.JSONObject().put("pageCount", pageCount).toString()
        } catch (e: Exception) {
            org.json.JSONObject().put("pageCount", 0).put("error", e.message).toString()
        } finally {
            renderer?.close()
        }
    }
}
