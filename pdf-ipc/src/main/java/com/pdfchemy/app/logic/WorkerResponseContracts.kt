package com.pdfchemy.app.logic

/**
 * Universal marker interface for all typed, validated worker response contracts.
 * Untrusted JSON from worker processes must be converted into these typed contracts
 * in the IPC layer before being returned to Host callers.
 */
sealed interface OperationContract

/**
 * Standard contract for output-producing operations or operations reporting simple status.
 */
data class StandardOutputContract(
    val success: Boolean = true,
    val size: Long = 0L,
    val count: Int = 1
) : OperationContract

/** Per source page. A gained a search layer, E retained existing text,
 * N had no recognized words, S was outside the requested range.
 * A worker failure rejects the entire output before destination publication. */
data class OcrOutputContract(val pageResults: String) : OperationContract {
    val success = true
    val recognized = pageResults.count { it == 'A' }
    val existing = pageResults.count { it == 'E' }
    val noText = pageResults.count { it == 'N' }
    val skipped = pageResults.count { it == 'S' }

    fun verifySelection(options: com.pdfchemy.app.jail.OcrOptions) {
        val requested = options.selectedPages(pageResults.length)
        require(pageResults.indices.filter { pageResults[it] != 'S' } == requested) {
            "OCR result does not match the requested pages"
        }
    }
}

/**
 * Table extraction contract for TABLE_EXTRACT.
 * Distinguishes output file count from table row count, and reports whether extraction was empty.
 */
data class TableExtractContract(
    val success: Boolean = true,
    val empty: Boolean = false,
    val rowCount: Int = 0,
    val count: Int = 1
) : OperationContract


/**
 * Metadata read contract for METADATA_READ.
 */
data class MetadataReadContract(
    val title: String,
    val author: String,
    val subject: String,
    val keywords: String,
    val creator: String,
    val producer: String,
    val creationDate: String,
    val modificationDate: String,
    val pageCount: Int,
    val hasXmpMetadata: Boolean,
    val isEncrypted: Boolean
) : OperationContract

/**
 * Page count contract for GET_PAGE_COUNT.
 */
data class PageCountContract(
    val pageCount: Int
) : OperationContract

/**
 * Sanitizer audit contract for SANITIZE_AUDIT.
 * Fail-closed: threatsFound > 0 requires isClean == false.
 */
data class SanitizeAuditContract(
    val threatsFound: Int,
    val isClean: Boolean,
    val jsCount: Int,
    val launchActionsCount: Int,
    val otherActionsCount: Int,
    val untrustedUriCount: Int,
    val attachmentCount: Int,
    val uriCount: Int,
    val hasMetadata: Boolean,
    val isEncrypted: Boolean,
    val parseFailed: Boolean
) : OperationContract

/** Only a clean audit can carry navigation. A large outline stays on the FD path. */
data class ReaderInspectionContract(
    val audit: SanitizeAuditContract,
    val navigation: ReflowDocumentContract?
) : OperationContract {
    companion object {
        // Leave ample room for the UTF-16 Binder envelope and concurrent transactions.
        const val MAX_INLINE_CHARS = 128 * 1024
    }
}

/**
 * Sanitizer clean contract for SANITIZE_CLEAN.
 */
data class SanitizerCleanContract(
    val isSuccess: Boolean,
    val threatsRemoved: Int,
    val jsRemoved: Int,
    val actionsRemoved: Int,
    val metadataRemoved: Boolean,
    val attachmentsRemoved: Int
) : OperationContract

/**
 * Flatten inspection contract for FLATTEN_INSPECT.
 */
data class FlattenInspectContract(
    val fieldCount: Int,
    val annotationCount: Int,
    val hasSignatures: Boolean
) : OperationContract

/**
 * Encryption inspection contract for CHECK_ENCRYPTION.
 */
data class CheckEncryptionContract(
    val isEncrypted: Boolean
) : OperationContract

/**
 * Linearization status contract for LINEARIZE_CHECK.
 */
data class LinearizeCheckContract(
    val isLinearized: Boolean,
    val pageCount: Int,
    val verificationStatus: String,
    val headerStatus: String = "NO_HEADER"
) : OperationContract

/**
 * Individual compliance check item for ARCHIVE_INSPECT.
 */
data class ArchiveCheckItemContract(
    val rule: String,
    val isPassed: Boolean,
    val details: String,
    val severity: String
)

/**
 * Archive compliance inspection report for ARCHIVE_INSPECT.
 */
data class ArchiveInspectContract(
    val pdfaVersionDetected: String,
    val complianceScore: Int,
    val checks: List<ArchiveCheckItemContract>,
    val isCompliant: Boolean,
    val certificationStatus: String,
    val assessmentScope: String
) : OperationContract

/**
 * Font descriptor for FONT_INSPECT.
 */
data class FontInfoContract(
    val postscriptName: String,
    val familyName: String,
    val formatType: String,
    val isEmbedded: Boolean,
    val isSubset: Boolean,
    val encoding: String,
    val pageCountUsed: Int
)

/**
 * Font inspection report for FONT_INSPECT.
 */
data class FontInspectContract(
    val fonts: List<FontInfoContract>
) : OperationContract

/**
 * Bookmark item for BOOKMARK_READ.
 */
data class BookmarkItemContract(
    val title: String,
    val pageIndex: Int,
    val level: Int = 0
)

/**
 * Bookmark list report for BOOKMARK_READ.
 */
data class BookmarkReadContract(
    val bookmarks: List<BookmarkItemContract>
) : OperationContract

/**
 * Attachment item for ATTACHMENT_LIST.
 */
data class AttachmentItemContract(
    val attachmentId: String,
    val name: String,
    val sizeBytes: Long,
    val mimeType: String
)

/**
 * Attachment list report for ATTACHMENT_LIST.
 */
data class AttachmentListContract(
    val attachments: List<AttachmentItemContract>
) : OperationContract

/**
 * Redaction target box contract for SEARCH_REDACT.
 */
data class SearchRedactContract(
    val boxes: List<RedactionBox>
) : OperationContract

/**
 * Blank page split plan for PLAN_SPLIT_BLANK.
 */
data class PlanSplitBlankContract(
    val success: Boolean,
    val groups: List<List<Int>>
) : OperationContract

/**
 * Bookmark split plan for PLAN_SPLIT_BOOKMARKS.
 */
data class PlanSplitBookmarksContract(
    val success: Boolean,
    val groups: List<List<Int>>
) : OperationContract

/**
 * AcroForm presence check contract.
 */
data class AcroFormHasFormContract(
    val hasAcroForm: Boolean
) : OperationContract

/**
 * AcroForm fields extraction contract.
 */
data class AcroFormFieldsContract(
    val fields: List<FormFieldInfo>
) : OperationContract

/**
 * PDF repair diagnostic contract for REPAIR_DIAGNOSE.
 */
data class RepairDiagnoseContract(
    val hasValidHeader: Boolean,
    val hasValidEof: Boolean,
    val recoveredPages: Int,
    val isEncrypted: Boolean,
    val pageTreeReadable: Boolean,
    val issueSummary: String,
    val stageSummary: String
) : OperationContract

/**
 * PDF repair application contract for REPAIR_APPLY.
 */
data class RepairApplyContract(
    val success: Boolean = true,
    val sourcePages: Int,
    val recoveredPages: Int,
    val headerRestored: Boolean,
    val eofRestored: Boolean,
    val rebuildVerified: Boolean,
    val pageChecks: String
) : OperationContract

/**
 * Deskew contract for DESKEW.
 */
data class DeskewContract(
    val success: Boolean = true,
    val straightenedCount: Int
) : OperationContract

/**
 * Office export contract for OFFICE_WORD, OFFICE_EXCEL, and OFFICE_PPT.
 */
data class OfficeExportContract(
    val success: Boolean = true,
    val pageCount: Int,
    val outputSizeBytes: Long,
    val itemsExtracted: Int
) : OperationContract

/**
 * Image analysis contract for IMAGE_ANALYZE.
 */
data class ImageAnalysisContract(
    val analysis: ImageAnalysis
) : OperationContract

/**
 * Image compression result contract for IMAGE_COMPRESS and IMAGE_TARGET.
 */
data class ImageCompressionResultContract(
    val result: ImageCompressionResult
) : OperationContract

/**
 * Image bounds contract for IMAGE_BOUNDS.
 */
data class ImageBoundsContract(
    val outWidth: Int,
    val outHeight: Int
) : OperationContract

/**
 * Embedded images list contract for IMAGE_LIST.
 */
data class ImageListContract(
    val images: List<EmbeddedImageInfo>
) : OperationContract

/** Coordinates are PDF user-space units before page rotation. */
data class CompareBox(val left: Double, val bottom: Double, val right: Double, val top: Double)

data class CompareGeometry(
    val media: CompareBox,
    val crop: CompareBox,
    val rotation: Int,
    val userUnit: Double
)

/** Isolated metadata for a single legacy Reader tile, without extracting any text. */
data class ReaderCropContract(
    val index: Int, val crop: com.pdfchemy.app.security.DisplayCrop, val correctRaw: Boolean
) : OperationContract

data class ComparePagesContract(
    val firstPage: Int,
    val pages: List<String>,
    val geometry: List<CompareGeometry>
) : OperationContract {
    companion object { const val MAX_PAGES = 32 }
}

/**
 * Extracted text pages contract for TEXT_PAGES.
 */
data class TextPagesContract(
    val pages: List<String>
) : OperationContract

/**
 * Find occurrences contract for FIND_OCCURRENCES.
 */
data class FindOccurrencesContract(
    val summary: FindReplaceSummary
) : OperationContract

/**
 * Replace all contract for REPLACE_ALL.
 */
data class ReplaceAllContract(
    val replacementsCount: Int
) : OperationContract

/**
 * Text format conversion contract for TEXT_FORMAT.
 */
data class TextFormatContract(
    val convertedText: String
) : OperationContract

/**
 * Markdown conversion contract for PDF_TO_MARKDOWN.
 */
data class MarkdownContract(
    val markdownText: String
) : OperationContract

/**
 * Compression result contract for COMPRESS.
 */
data class CompressContract(
    val size: Long,
    val imagesProcessed: Int,
    val hasSignatures: Boolean
) : OperationContract

/**
 * PDF analysis contract for ANALYZE_PDF.
 */
data class PdfAnalysisContract(
    val pageCount: Int,
    val imageCount: Int,
    val hasSignatures: Boolean,
    val scenario: String,
    val recommendedQuality: Float,
    val recommendationReason: String
) : OperationContract

/**
 * Debug identity contract for DEBUG_IDENTITY.
 */
data class DebugIdentityContract(
    val pid: Int,
    val uid: Int
) : OperationContract

/**
 * Debug scratch capability contract for DEBUG_SCRATCH.
 */
data class DebugScratchContract(
    val scratchCapability: Boolean
) : OperationContract

/**
 * Reflow section contract for OUTLINE_READ.
 */
data class ReflowSectionContract(
    val pageNumber: Int,
    val title: String?,
    val paragraphs: List<String>
)

/**
 * Outline hierarchical bookmark contract for OUTLINE_READ.
 */
data class OutlineBookmarkContract(
    val title: String,
    val pageNumber: Int,
    val children: List<OutlineBookmarkContract>
)

/**
 * Reflow document data contract for OUTLINE_READ.
 */
data class ReflowDocumentContract(
    val sections: List<ReflowSectionContract>,
    val bookmarks: List<OutlineBookmarkContract>,
    val isScannedOnly: Boolean,
    val totalPages: Int,
    val pageLabels: Map<Int, String> = emptyMap()
) : OperationContract
