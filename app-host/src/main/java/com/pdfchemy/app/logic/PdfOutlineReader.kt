package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import com.pdfchemy.app.utils.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class OutlineBookmark(
    val title: String,
    val pageNumber: Int,
    val children: List<OutlineBookmark> = emptyList()
)

data class ReflowSection(
    val pageNumber: Int,
    val title: String?,
    val paragraphs: List<String>
)

data class ReflowDocumentData(
    val sections: List<ReflowSection>,
    val bookmarks: List<OutlineBookmark>,
    val isScannedOnly: Boolean = false,
    val totalPages: Int = 0,
    val pageLabels: Map<Int, String> = emptyMap()
)

object PdfOutlineReader {

    internal fun isEpub(context: Context, uri: Uri): Boolean {
        val name = com.pdfchemy.app.utils.FileUtils.getFileName(context, uri) ?: uri.lastPathSegment ?: ""
        if (name.endsWith(".epub", ignoreCase = true)) return true
        val type = try { context.contentResolver.getType(uri) } catch (_: Exception) { null }
        return type?.contains("epub", ignoreCase = true) == true
    }

    suspend fun loadReflowDocument(
        context: Context,
        sourceUri: Uri,
        includeSections: Boolean = true,
        ocrMissingText: Boolean = false
    ): ReflowDocumentData = withContext(Dispatchers.IO) {
        val tempFile = java.io.File.createTempFile("outline_", ".json", context.cacheDir)
        try {
            val isEpubDoc = isEpub(context, sourceUri)
            val params = JSONObject().apply {
                put("isEpub", isEpubDoc)
                put("includeSections", includeSections)
                if (ocrMissingText) {
                    put("ocrMissingText", true)
                    put("language", OcrLanguagePreference.get(context).model)
                }
            }.toString()
            
            val destUri = Uri.fromFile(tempFile)
            PdfGateway.executeEngine(context, "OUTLINE_READ", sourceUri, destUri, params)
            
            val contract = com.pdfchemy.app.jail.WorkerResponseValidator.parseOutlineFile(tempFile)
            
            fun mapBookmark(b: OutlineBookmarkContract): OutlineBookmark {
                return OutlineBookmark(
                    title = b.title,
                    pageNumber = b.pageNumber,
                    children = b.children.map(::mapBookmark)
                )
            }
            
            ReflowDocumentData(
                sections = contract.sections.map { s ->
                    ReflowSection(
                        pageNumber = s.pageNumber,
                        title = s.title,
                        paragraphs = s.paragraphs
                    )
                },
                bookmarks = contract.bookmarks.map(::mapBookmark),
                isScannedOnly = contract.isScannedOnly,
                totalPages = contract.totalPages,
                pageLabels = contract.pageLabels
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            AppLogger.e("PdfOutlineReader: Failed to extract reflow document", e)
            ReflowDocumentData(emptyList(), emptyList(), false, 0)
        } finally {
            tempFile.delete()
        }
    }

    suspend fun extractOutline(context: Context, sourceUri: Uri): List<OutlineBookmark> = loadReflowDocument(context, sourceUri, includeSections = false).bookmarks
    suspend fun extractReflowContent(context: Context, sourceUri: Uri): List<ReflowSection> = loadReflowDocument(context, sourceUri).sections
}
