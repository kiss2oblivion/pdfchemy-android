// =================================================================================================
// [FEATURE: Page Studio & PDF Manipulation Engine] (FEATURES_REGISTRY Android Â§2 & Â§5)
// Merge, split, delete, rotate, reorder, blank-page split, bookmark split, protect, and unlock.
// =================================================================================================

package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream

object PdfManipulator {

    suspend fun mergePdfs(context: Context, sourceUris: List<Uri>, outputUri: Uri) {
        withContext(Dispatchers.IO) {
            try {
                PdfGateway.executeEngineBatch(
                    context,
                    "MERGE",
                    sourceUris,
                    listOf(outputUri),
                    "{}"
                )
            } catch (e: Exception) {
                com.pdfchemy.app.utils.AppLogger.e("Failed to merge PDFs via Gateway", e)
                throw e
            }
        }
    }

    suspend fun splitPdf(context: Context, sourceUri: Uri, outputDirectory: DocumentFile, baseName: String, pageRange: String? = null): List<Uri> {
        return withContext(Dispatchers.IO) {
            var pagesToKeep = emptySet<Int>()
            // Need a fast way to get total pages. If we don't know it, we have a problem.
            var totalPages = getPageCountFromGateway(context, sourceUri)
            require(totalPages > 0) { "No readable pages to split" }
            
            pagesToKeep = parsePageRange(pageRange, totalPages)
            require(pagesToKeep.isNotEmpty()) { "No pages selected to split" }

            com.pdfchemy.app.security.SecurityLimits.requireBatchDescriptorCounts(1, pagesToKeep.size)

            val destUris = mutableListOf<Uri>()
            val createdOutputs = mutableListOf<DocumentFile>()
            val pagesList = pagesToKeep.toList()
            try {
                for (pageNumber in pagesList) {
                    val fileName = "${baseName}_page_${pageNumber}.pdf"
                    val newFile = OutputPolicy.createCopy(outputDirectory, "application/pdf", fileName)
                    createdOutputs.add(newFile)
                    destUris.add(newFile.uri)
                }

                val paramsJson = org.json.JSONObject().apply {
                    put("pagesToKeep", pagesList.joinToString(","))
                }.toString()

                PdfGateway.executeEngineBatch(
                    context,
                    "SPLIT",
                    listOf(sourceUri),
                    destUris,
                    paramsJson
                )
                destUris.toList()
            } catch (e: Exception) {
                createdOutputs.forEach { runCatching { OutputPolicy.deleteIfFresh(context, it.uri) } }
                com.pdfchemy.app.utils.AppLogger.e("Failed to split PDF via Gateway", e)
                throw e
            }
        }
    }

    suspend fun splitByBlankPages(
        context: Context,
        sourceUri: Uri,
        outputDirectory: DocumentFile,
        baseName: String,
        whiteThreshold: Float = 0.999f
    ): List<Uri> = withContext(Dispatchers.IO) {
        val outputUris = mutableListOf<Uri>()
        val createdOutputs = mutableListOf<DocumentFile>()
        try {
            val paramsJson = org.json.JSONObject().apply {
                put("whiteThreshold", whiteThreshold.toDouble())
            }.toString()
            val plan = PdfGateway.executeEngineTyped<PlanSplitBlankContract>(context, "PLAN_SPLIT_BLANK", sourceUri, null, paramsJson)
            if (!plan.success) {
                throw Exception("PLAN_SPLIT_BLANK reported failure")
            }

            val groups = plan.groups
            com.pdfchemy.app.security.SecurityLimits.requireBatchDescriptorCounts(1, groups.size)

            for (i in 0 until groups.size) {
                val fileName = "${baseName}_part_${i + 1}.pdf"
                val newFile = OutputPolicy.createCopy(outputDirectory, "application/pdf", fileName)
                createdOutputs.add(newFile)
                outputUris.add(newFile.uri)
            }

            if (outputUris.isNotEmpty()) {
                val groupsArray = org.json.JSONArray()
                for (g in groups) {
                    val gArr = org.json.JSONArray()
                    for (item in g) gArr.put(item)
                    groupsArray.put(gArr)
                }
                val splitParamsJson = org.json.JSONObject().apply {
                    put("multiGroups", groupsArray.toString())
                }.toString()
                PdfGateway.executeEngineBatch(context, "SPLIT", listOf(sourceUri), outputUris, splitParamsJson)
            }
        } catch (e: Exception) {
            createdOutputs.forEach { runCatching { OutputPolicy.deleteIfFresh(context, it.uri) } }
            com.pdfchemy.app.utils.AppLogger.e("Error splitting by blank pages via Gateway", e)
            throw e
        }
        outputUris
    }

    suspend fun splitByBookmarks(
        context: Context,
        sourceUri: Uri,
        outputDirectory: DocumentFile,
        baseName: String
    ): List<Uri> = withContext(Dispatchers.IO) {
        val outputUris = mutableListOf<Uri>()
        val createdOutputs = mutableListOf<DocumentFile>()
        try {
            val plan = PdfGateway.executeEngineTyped<PlanSplitBookmarksContract>(context, "PLAN_SPLIT_BOOKMARKS", sourceUri, null, "{}")
            if (!plan.success) {
                throw Exception("PLAN_SPLIT_BOOKMARKS reported failure")
            }

            val groups = plan.groups
            com.pdfchemy.app.security.SecurityLimits.requireBatchDescriptorCounts(1, groups.size)

            for (i in 0 until groups.size) {
                val fileName = "${baseName}_part_${i + 1}.pdf"
                val newFile = OutputPolicy.createCopy(outputDirectory, "application/pdf", fileName)
                createdOutputs.add(newFile)
                outputUris.add(newFile.uri)
            }

            if (outputUris.isNotEmpty()) {
                val groupsArray = org.json.JSONArray()
                for (g in groups) {
                    val gArr = org.json.JSONArray()
                    for (item in g) gArr.put(item)
                    groupsArray.put(gArr)
                }
                val splitParamsJson = org.json.JSONObject().apply {
                    put("multiGroups", groupsArray.toString())
                }.toString()
                PdfGateway.executeEngineBatch(context, "SPLIT", listOf(sourceUri), outputUris, splitParamsJson)
            }
        } catch (e: Exception) {
            createdOutputs.forEach { runCatching { OutputPolicy.deleteIfFresh(context, it.uri) } }
            com.pdfchemy.app.utils.AppLogger.e("Error splitting by bookmarks via Gateway", e)
            throw e
        }
        outputUris
    }

    suspend fun deletePages(context: Context, sourceUri: Uri, destUri: Uri, pageRange: String) {
        withContext(Dispatchers.IO) {
            try {
                // We need to parse pageRange here or in the worker. The worker can do it if we pass it, but wait, worker doesn't have totalPages yet.
                // We'll pass total pages to the worker? Wait, the worker has the PDDocument so it knows total pages.
                // But worker's deletePages doesn't support complex range parsing yet.
                // Actually, I can use parsePageRange here and pass the explicit list to the worker!
                
                val totalPages = getPageCountFromGateway(context, sourceUri)
                
                val pagesToDelete = parsePageRange(pageRange, totalPages, intersect = false)
                if (pagesToDelete.size >= totalPages) {
                    throw IllegalArgumentException("Cannot delete all pages. A PDF must contain at least one page.")
                }

                val paramsJson = org.json.JSONObject().apply {
                    put("pagesToDelete", pagesToDelete.joinToString(","))
                }.toString()
                
                PdfGateway.executeEngine(context, "DELETE_PAGES", sourceUri, destUri, paramsJson)
            } catch (e: Exception) {
                com.pdfchemy.app.utils.AppLogger.e("Failed to delete pages via Gateway", e)
                throw e
            }
        }
    }

    suspend fun rotatePdf(context: Context, sourceUri: Uri, destUri: Uri, degrees: Int, pageRange: String? = null) {
        withContext(Dispatchers.IO) {
            try {
                val totalPages = getPageCountFromGateway(context, sourceUri)

                require(degrees % 90 == 0) { "Invalid rotation" }
                val pagesToRotate = parsePageRange(pageRange, totalPages, intersect = false)
                val paramsJson = org.json.JSONObject().apply {
                    put("degrees", degrees)
                    put("pagesToRotate", pagesToRotate.joinToString(","))
                }.toString()
                
                PdfGateway.executeEngine(context, "ROTATE", sourceUri, destUri, paramsJson)
            } catch (e: Exception) {
                com.pdfchemy.app.utils.AppLogger.e("Failed to rotate PDF via Gateway", e)
                throw e
            }
        }
    }

    suspend fun protectPdf(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        userPassword: String,
        ownerPassword: String = userPassword,
        keyLength: Int = 256
    ) = withContext(Dispatchers.IO) {
        try {
            val paramsJson = org.json.JSONObject().apply {
                put("userPassword", userPassword)
                put("ownerPassword", ownerPassword)
                put("keyLength", keyLength)
            }.toString()
            PdfGateway.executeEngine(context, "PROTECT", sourceUri, destUri, paramsJson)
        } catch (e: Exception) {
            com.pdfchemy.app.utils.AppLogger.e("Failed to protect PDF via Gateway", e)
            throw e
        }
    }

    suspend fun unlockPdf(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        password: String
    ) = withContext(Dispatchers.IO) {
        try {
            val paramsJson = org.json.JSONObject().apply {
                put("password", password)
            }.toString()
            PdfGateway.executeEngine(context, "UNLOCK", sourceUri, destUri, paramsJson)
        } catch (e: Exception) {
            com.pdfchemy.app.utils.AppLogger.e("Failed to unlock PDF via Gateway", e)
            throw e
        }
    }

    suspend fun isPdfPasswordProtected(context: Context, sourceUri: Uri): Boolean = withContext(Dispatchers.IO) {
        try {
            val contract = PdfGateway.executeEngineTyped<CheckEncryptionContract>(context, "CHECK_ENCRYPTION", sourceUri, null, "{}")
            contract.isEncrypted
        } catch (e: Exception) {
            false
        }
    }

    suspend fun convertPdfToImages(
        context: Context,
        sourceUri: Uri,
        outputDirectory: DocumentFile,
        baseName: String,
        formatName: String = "JPEG",
        quality: Int = 90,
        targetWidth: Int = 1440
    ): List<Uri> = withContext(Dispatchers.IO) {
        val outputUris = mutableListOf<Uri>()
        val createdOutputs = mutableListOf<DocumentFile>()
        try {
            var totalPages = getPageCountFromGateway(context, sourceUri)
            require(totalPages > 0) { "No readable pages to export" }
            com.pdfchemy.app.security.SecurityLimits.requireBatchDescriptorCounts(1, totalPages)
            
            val isPng = formatName.equals("PNG", ignoreCase = true)
            val mimeType = if (isPng) "image/png" else "image/jpeg"
            val extension = if (isPng) "png" else "jpg"

            for (i in 0 until totalPages) {
                val fileName = "${baseName}_page_${i + 1}.$extension"
                val newFile = OutputPolicy.createCopy(outputDirectory, mimeType, fileName)
                createdOutputs.add(newFile)
                outputUris.add(newFile.uri)
            }

            if (outputUris.isNotEmpty()) {
                val scale = targetWidth / 720.0f // heuristic
                val paramsJson = org.json.JSONObject().apply {
                    put("format", if (isPng) "png" else "jpeg")
                    put("quality", quality)
                    put("scale", scale.toDouble())
                }.toString()

                PdfGateway.executeEngineBatch(context, "PDF_TO_IMAGES", listOf(sourceUri), outputUris, paramsJson)
            }
        } catch (e: Exception) {
            createdOutputs.forEach { runCatching { OutputPolicy.deleteIfFresh(context, it.uri) } }
            com.pdfchemy.app.utils.AppLogger.e("Failed to convert PDF to images via Gateway", e)
            throw e
        }
        outputUris
    }

    private suspend fun getPageCountFromGateway(context: Context, sourceUri: Uri): Int {
        return PdfGateway.executeEngineTyped<PageCountContract>(context, "GET_PAGE_COUNT", sourceUri, null, "{}").pageCount
    }

    // Split ranges intersect the available pages. Edits require an exact selection.
    private fun parsePageRange(rangeStr: String?, totalPages: Int): Set<Int> =
        parsePageRange(rangeStr, totalPages, intersect = true)

    private fun parsePageRange(rangeStr: String?, totalPages: Int, intersect: Boolean): Set<Int> {
        require(totalPages in 1..com.pdfchemy.app.security.SecurityLimits.MAX_PAGE_COUNT)
        if (rangeStr.isNullOrBlank()) {
            return (1..totalPages).toSet()
        }
        require(rangeStr.length <= com.pdfchemy.app.security.SecurityLimits.MAX_PARAMS_JSON_BYTES)
        val pages = linkedSetOf<Int>()
        var remaining = com.pdfchemy.app.security.SecurityLimits.MAX_PAGE_COUNT
        for (part in rangeStr.split(',')) {
            val bounds = part.split('-', limit = 3)
            require(bounds.size in 1..2) { "Invalid page range" }
            val start = requireNotNull(bounds.first().trim().toIntOrNull()) { "Invalid page number" }
            val end = requireNotNull(bounds.last().trim().toIntOrNull()) { "Invalid page number" }
            require(start <= end) { "Invalid page range" }
            if (!intersect || bounds.size == 1) {
                require(start >= 1 && end <= totalPages) { "Page selection is outside this document" }
            }
            val first = maxOf(1, start)
            val last = minOf(totalPages, end)
            if (first > last) continue
            remaining -= last - first + 1
            require(remaining >= 0) { "Page selection is too large" }
            pages.addAll(first..last)
        }
        return pages
    }
}

