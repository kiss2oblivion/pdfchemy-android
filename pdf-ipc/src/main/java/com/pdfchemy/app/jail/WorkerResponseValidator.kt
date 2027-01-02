package com.pdfchemy.app.jail

import com.pdfchemy.app.logic.*
import com.pdfchemy.app.security.SecurityLimits
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File

/**
 * Universal, fail-closed worker response validator.
 * Enforces transport framing, maximum depth, node budgets, single root value,
 * zero trailing non-whitespace, and strict operation-specific typed schemas.
 */
object WorkerResponseValidator {

    val KNOWN_OPERATIONS: Set<String> = setOf(
        "DEBUG_IDENTITY", "DEBUG_SCRATCH", "METADATA_READ", "GET_PAGE_COUNT",
        "SANITIZE_AUDIT", "READER_INSPECT", "SANITIZE_CLEAN", "FLATTEN_INSPECT", "CHECK_ENCRYPTION",
        "LINEARIZE_CHECK", "ARCHIVE_INSPECT", "FONT_INSPECT", "BOOKMARK_READ",
        "ATTACHMENT_LIST", "SEARCH_REDACT", "PLAN_SPLIT_BLANK", "PLAN_SPLIT_BOOKMARKS",
        "ACRO_FORM", "REPAIR_DIAGNOSE", "REPAIR_APPLY", "DESKEW", "IMAGE_ANALYZE",
        "IMAGE_BOUNDS", "IMAGE_COMPRESS", "IMAGE_TARGET", "IMAGE_LIST", "TEXT_PAGES", "COMPARE_PAGES", "READER_CROP",
        "FIND_OCCURRENCES", "REPLACE_ALL", "TEXT_FORMAT", "PDF_TO_MARKDOWN",
        "COMPRESS", "ANALYZE_PDF", "OFFICE_WORD", "OFFICE_EXCEL", "OFFICE_PPT",
        "METADATA_WRITE", "DELETE_PAGES", "ROTATE", "PROTECT", "UNLOCK",
        "BOOKMARK_WRITE", "TEXT_EXTRACT", "IMAGE_EXTRACT_FRAMED", "IMAGE_EXTRACT",
        "ARCHIVE_CONVERT", "FONT_EXTRACT", "LINEARIZE_OPTIMIZE", "PAGE_ORGANIZE", "COMIC_BOOK",
        "CROP", "FLATTEN_APPLY", "REDACT",
        "ATTACHMENT_EXTRACT", "ATTACHMENT_REMOVE", "ATTACHMENT_EMBED", "BOOKLET_GENERATE",
        "TABLE_EXTRACT", "WATERMARK", "PAGE_NUMBERS", "BATES_STAMP",
        "NUP_GENERATE", "OCR_PROCESS",
        "SIGNATURE_DIGITAL", "PDF_TO_EPUB", "EPUB_TO_PDF", "EDITOR_EXPORT",
        "SPLIT", "MERGE", "IMAGES_TO_PDF", "PDF_TO_IMAGES", "LAYOUT_RESIZE",
        "LAYOUT_NUP", "HEADER_FOOTER", "GRAYSCALE_CONVERT", "GRAYSCALE_PREVIEW",
        "TEXT_TO_PDF", "MARKDOWN_TO_PDF", "IMAGE_DECODE", "IMAGE_REPLACE",
        "OUTLINE_READ",
        "DEBUG_OUTPUT_BLOCK", "DEBUG_RETAIN_OUTPUT", "DEBUG_DUPLICATE_OUTPUT_SUCCESS",
        "DEBUG_OUTPUT_OVERFLOW", "DEBUG_UNTRUSTED_OUTPUT_OVERFLOW", "DEBUG_FAIL", "DEBUG_THROW_FATAL", "DEBUG_BLOCK", "DEBUG_EARLY_SUCCESS", "SIGNATURE_APPLY"
    )

    fun validateOperation(operation: String) {
        if (!KNOWN_OPERATIONS.contains(operation)) {
            throw SecurityException("Unknown or unsupported worker operation: $operation")
        }
    }

    private const val MAX_FILE_RESULT_BYTES = 2 * 1024 * 1024L // 2 MiB for result files
    private const val MAX_TOTAL_NODES = 50_000
    private const val MAX_STRING_LENGTH = 1024
    private const val MAX_LONG_STRING_LENGTH = 1_000_000

    fun validate(operation: String, rawJson: String, targetCount: Int = 0): OperationContract {
        validateOperation(operation)
        when (operation) {
            "LINEARIZE_OPTIMIZE" -> throw UnsupportedOperationException("Fast Web View generation is not supported by the local engine")
            "ARCHIVE_CONVERT" -> throw UnsupportedOperationException("PDF/A conversion is not supported by the local engine")
        }
        if (operation == "READER_INSPECT") {
            require(targetCount == 0 && rawJson.length <= ReaderInspectionContract.MAX_INLINE_CHARS)
        }
        SecurityLimits.enforceResultSize(rawJson)

        // 1. Structural check: balanced quotes, braces, brackets, and nesting depth
        var depth = 0
        var quoted = false
        var escaped = false
        for (char in rawJson) {
            if (quoted) {
                if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
            } else when (char) {
                '"' -> quoted = true
                '\'', '/' -> throw IllegalArgumentException("Invalid JSON token outside string: '$char'")
                '{', '[' -> {
                    depth++
                    require(depth <= SecurityLimits.MAX_RESPONSE_DEPTH) { "Result nesting quota exceeded" }
                }
                '}', ']' -> {
                    depth--
                    require(depth >= 0) { "Invalid worker result: unbalanced closing delimiter" }
                }
            }
        }
        require(depth == 0 && !quoted) { "Invalid worker result: unclosed delimiter" }

        // 2. Parse root value and reject trailing non-whitespace
        val tokener = JSONTokener(rawJson)
        val root = tokener.nextValue()
        val trailing = tokener.nextClean()
        require(trailing == '\u0000') { "Trailing non-whitespace after JSON root: '$trailing'" }

        // 3. Check error presence if root is JSONObject
        if (root is JSONObject) {
            require(!root.has("error")) { "Worker reported error: ${root.optString("error")}" }
            if (root.has("success")) {
                require(root.getBoolean("success")) { "Worker reported failure: success=false" }
            }
            if (root.has("isSuccess")) {
                require(root.getBoolean("isSuccess")) { "Worker reported failure: isSuccess=false" }
            }
        }

        // 4. Node count budget enforcement
        var nodeCount = 0
        fun countNodes(value: Any?) {
            nodeCount++
            require(nodeCount <= MAX_TOTAL_NODES) { "Worker result exceeded node limit of $MAX_TOTAL_NODES" }
            when (value) {
                is JSONObject -> {
                    val keys = value.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        countNodes(value.get(k))
                    }
                }
                is JSONArray -> {
                    for (i in 0 until value.length()) {
                        countNodes(value.get(i))
                    }
                }
            }
        }
        countNodes(root)

        // 5. Exhaustive operation validation (fail-closed for unknown operations)
        return when (operation) {
            "DEBUG_IDENTITY" -> parseDebugIdentity(root)
            "DEBUG_SCRATCH" -> parseDebugScratch(root)
            "METADATA_READ" -> parseMetadataRead(root)
            "GET_PAGE_COUNT" -> parsePageCount(root)
            "SANITIZE_AUDIT" -> parseSanitizeAudit(root)
            "READER_INSPECT" -> parseReaderInspection(requireObject(root))
            "SANITIZE_CLEAN" -> parseSanitizeClean(root)
            "FLATTEN_INSPECT" -> parseFlattenInspect(root)
            "CHECK_ENCRYPTION" -> parseCheckEncryption(root)
            "LINEARIZE_CHECK" -> parseLinearizeCheck(root)
            "ARCHIVE_INSPECT" -> parseArchiveInspect(root)
            "FONT_INSPECT" -> parseFontInspect(root)
            "BOOKMARK_READ" -> parseBookmarkRead(root)
            "ATTACHMENT_LIST" -> parseAttachmentList(root)
            "SEARCH_REDACT" -> parseSearchRedact(root)
            "PLAN_SPLIT_BLANK" -> parsePlanSplitBlank(root)
            "PLAN_SPLIT_BOOKMARKS" -> parsePlanSplitBookmarks(root)
            "ACRO_FORM" -> parseAcroForm(root)
            "REPAIR_DIAGNOSE" -> parseRepairDiagnose(root)
            "REPAIR_APPLY" -> parseRepairApply(root)
            "OCR_PROCESS" -> {
                val obj = requireObject(root)
                require(obj.requireBoolean("success"))
                val count = obj.requireInt("pages", 1, SecurityLimits.MAX_OUTPUT_FILES)
                val pages = obj.requireString("pageResults", count)
                require(pages.length == count && pages.all { it in "AENS" } && pages.any { it != 'S' })
                OcrOutputContract(pages)
            }
            "DESKEW" -> parseDeskew(root)
            "IMAGE_ANALYZE" -> parseImageAnalyze(root)
            "IMAGE_BOUNDS" -> parseImageBounds(root)
            "IMAGE_COMPRESS", "IMAGE_TARGET" -> parseImageCompression(root)
            "IMAGE_LIST" -> parseImageList(root)
            "TEXT_PAGES" -> parseTextPages(root)
            "READER_CROP" -> requireObject(root).let { obj ->
                ReaderCropContract(
                    obj.requireInt("index", 0, SecurityLimits.MAX_PAGE_COUNT - 1),
                    com.pdfchemy.app.security.DisplayCrop(
                        obj.requireDouble("left", -1e7, 1e7).toFloat(),
                        obj.requireDouble("bottom", -1e7, 1e7).toFloat(),
                        obj.requireDouble("width", 1.0, 1e7).toFloat(),
                        obj.requireDouble("height", 1.0, 1e7).toFloat(),
                        obj.requireInt("rotation", 0, 270)
                    ),
                    obj.requireBoolean("correctRaw")
                )
            }
            "COMPARE_PAGES" -> parseComparePages(requireObject(root))
            "FIND_OCCURRENCES" -> parseFindOccurrences(root)
            "REPLACE_ALL" -> parseReplaceAll(root)
            "TEXT_FORMAT" -> parseTextFormat(root)
            "PDF_TO_MARKDOWN" -> parseMarkdown(root)
            "COMPRESS" -> parseCompress(root)
            "ANALYZE_PDF" -> parsePdfAnalysis(root)
            "OFFICE_WORD", "OFFICE_EXCEL", "OFFICE_PPT" -> parseOfficeExport(root)
            "TABLE_EXTRACT" -> parseTableExtract(root, targetCount)
            "FONT_EXTRACT" -> parseFontExport(root, targetCount)

            // Standard output / status operations
            "METADATA_WRITE", "DELETE_PAGES", "ROTATE", "PROTECT", "UNLOCK",
            "BOOKMARK_WRITE", "TEXT_EXTRACT", "IMAGE_EXTRACT_FRAMED", "IMAGE_EXTRACT",
            "ARCHIVE_CONVERT", "LINEARIZE_OPTIMIZE", "PAGE_ORGANIZE", "COMIC_BOOK",
            "CROP", "FLATTEN_APPLY", "REDACT",
            "ATTACHMENT_EXTRACT", "ATTACHMENT_REMOVE", "ATTACHMENT_EMBED", "BOOKLET_GENERATE",
            "WATERMARK", "PAGE_NUMBERS", "BATES_STAMP",
            "NUP_GENERATE",
            "SIGNATURE_DIGITAL", "PDF_TO_EPUB", "EPUB_TO_PDF", "EDITOR_EXPORT",
            "SPLIT", "MERGE", "IMAGES_TO_PDF", "PDF_TO_IMAGES", "LAYOUT_RESIZE",
            "LAYOUT_NUP", "HEADER_FOOTER", "GRAYSCALE_CONVERT", "GRAYSCALE_PREVIEW",
            "TEXT_TO_PDF", "MARKDOWN_TO_PDF", "IMAGE_DECODE", "IMAGE_REPLACE",
            "OUTLINE_READ",
            "DEBUG_OUTPUT_BLOCK", "DEBUG_RETAIN_OUTPUT", "DEBUG_DUPLICATE_OUTPUT_SUCCESS",
            "DEBUG_OUTPUT_OVERFLOW", "DEBUG_UNTRUSTED_OUTPUT_OVERFLOW", "DEBUG_FAIL", "DEBUG_THROW_FATAL", "DEBUG_BLOCK", "DEBUG_EARLY_SUCCESS", "SIGNATURE_APPLY" -> parseStandardOutput(root, targetCount)

            else -> throw SecurityException("Unknown or unsupported worker operation: $operation")
        }
    }

    private fun parseFontExport(root: Any?, targetCount: Int): StandardOutputContract {
        require(targetCount == 1) { "Font export requires one archive output" }
        val obj = requireObject(root)
        val count = obj.requireInt("extractedCount", min = 1, max = 256)
        val files = obj.getJSONArray("fontFiles")
        require(files.length() == count) { "Font export count mismatch" }
        val seen = HashSet<String>()
        for (index in 0 until files.length()) {
            val name = files.get(index)
            require(name is String && Regex("[A-Za-z0-9_.-]{1,100}[.](ttf|otf|pfb)").matches(name)) {
                "Invalid exported font filename"
            }
            require(seen.add(name)) { "Duplicate exported font filename" }
        }
        return parseStandardOutput(root, targetCount)
    }

    // --- Operation Parsers ---

    private fun parseDebugIdentity(root: Any?): DebugIdentityContract {
        val obj = requireObject(root)
        val pid = obj.requireInt("pid", min = 1)
        val uid = obj.requireInt("uid", min = 1)
        return DebugIdentityContract(pid = pid, uid = uid)
    }

    private fun parseDebugScratch(root: Any?): DebugScratchContract {
        val obj = requireObject(root)
        val capability = obj.requireBoolean("scratchCapability")
        require(capability) { "scratchCapability must be true" }
        return DebugScratchContract(scratchCapability = true)
    }

    private fun parseMetadataRead(root: Any?): MetadataReadContract {
        val obj = requireObject(root)
        require(obj.length() > 0) { "Empty METADATA_READ response is invalid" }
        val title = obj.requireString("title")
        val author = obj.requireString("author")
        val subject = obj.requireString("subject")
        val keywords = obj.requireString("keywords")
        val creator = obj.requireString("creator")
        val producer = obj.requireString("producer")
        val creationDate = obj.requireString("creationDate")
        val modificationDate = obj.requireString("modificationDate")
        val pageCount = obj.requireInt("pageCount", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)
        val hasXmpMetadata = obj.requireBoolean("hasXmpMetadata")
        val isEncrypted = obj.requireBoolean("isEncrypted")
        return MetadataReadContract(
            title = title,
            author = author,
            subject = subject,
            keywords = keywords,
            creator = creator,
            producer = producer,
            creationDate = creationDate,
            modificationDate = modificationDate,
            pageCount = pageCount,
            hasXmpMetadata = hasXmpMetadata,
            isEncrypted = isEncrypted
        )
    }

    private fun parsePageCount(root: Any?): PageCountContract {
        val obj = requireObject(root)
        val count = obj.requireInt("pageCount", min = 1, max = SecurityLimits.MAX_PAGE_COUNT)
        return PageCountContract(pageCount = count)
    }

    private fun parseReaderInspection(root: JSONObject): ReaderInspectionContract {
        val fields = requireObject(root.opt("audit"))
        require(fields.length() == 11)
        val audit = parseSanitizeAudit(fields)
        val threats = audit.jsCount.toLong() + audit.launchActionsCount +
            audit.otherActionsCount + audit.untrustedUriCount
        if (audit.parseFailed || audit.isEncrypted) {
            require(!(audit.parseFailed && audit.isEncrypted))
            require(!audit.parseFailed || threats == 0L)
            require(audit.threatsFound.toLong() == maxOf(1L, threats))
        } else {
            require(threats == audit.threatsFound.toLong()) { "Inconsistent Reader audit" }
        }
        val mode = root.requireString("mode", maxLength = 8)
        require(root.length() == if (mode == "inline") 3 else 2)
        require(if (audit.isClean) mode == "inline" || mode == "deferred" else mode == "blocked")
        val navigation = if (mode == "inline") {
            val obj = requireObject(root.opt("navigation"))
            require(obj.length() == 5 && obj.has("pageLabels"))
            obj.requireArray("sections", 0)
            val data = parseOutlineObject(obj)
            require(data.totalPages > 0 && !data.isScannedOnly)
            fun checkPages(items: List<OutlineBookmarkContract>) {
                for (item in items) {
                    require(item.pageNumber in 1..data.totalPages)
                    checkPages(item.children)
                }
            }
            checkPages(data.bookmarks)
            data
        } else null
        return ReaderInspectionContract(audit, navigation)
    }

    private fun parseSanitizeAudit(root: Any?): SanitizeAuditContract {
        val obj = requireObject(root)
        require(obj.length() > 0) { "Empty SANITIZE_AUDIT response is invalid" }
        val threatsFound = obj.requireInt("threatsFound", min = 0)
        val isClean = obj.requireBoolean("isClean")
        val isEncrypted = obj.requireBoolean("isEncrypted")
        val parseFailed = obj.requireBoolean("parseFailed")

        // Fail-closed invariant: (isEncrypted || parseFailed) => !isClean
        if (isEncrypted || parseFailed) {
            require(!isClean) { "Encrypted or failed parse must never report isClean=true" }
            require(threatsFound >= 1) { "Encrypted or failed parse must report at least 1 threat" }
        }

        // Canonical schema requires all detailed fields explicitly
        val jsCount = obj.requireInt("jsCount", min = 0)
        val launchActionsCount = obj.requireInt("launchActionsCount", min = 0)
        val otherActionsCount = obj.requireInt("otherActionsCount", min = 0)
        val untrustedUriCount = obj.requireInt("untrustedUriCount", min = 0)
        val attachmentCount = obj.requireInt("attachmentCount", min = 0)
        val uriCount = obj.requireInt("uriCount", min = 0)
        val hasMetadata = obj.requireBoolean("hasMetadata")

        if (threatsFound > 0) {
            require(!isClean) { "Audit reporting threatsFound=$threatsFound cannot report isClean=true" }
        } else {
            require(isClean) { "Audit reporting zero threats must report isClean=true" }
            require(!isEncrypted && !parseFailed) { "isClean=true cannot be encrypted or failed parse" }
        }

        return SanitizeAuditContract(
            threatsFound = threatsFound,
            isClean = isClean,
            jsCount = jsCount,
            launchActionsCount = launchActionsCount,
            otherActionsCount = otherActionsCount,
            untrustedUriCount = untrustedUriCount,
            attachmentCount = attachmentCount,
            uriCount = uriCount,
            hasMetadata = hasMetadata,
            isEncrypted = isEncrypted,
            parseFailed = parseFailed
        )
    }

    private fun parseSanitizeClean(root: Any?): SanitizerCleanContract {
        val obj = requireObject(root)
        val isSuccess = obj.requireBoolean("isSuccess")
        require(isSuccess) { "Worker reported failure: isSuccess=false" }
        return SanitizerCleanContract(
            isSuccess = true,
            threatsRemoved = obj.requireInt("threatsRemoved", min = 0),
            jsRemoved = obj.requireInt("jsRemoved", min = 0),
            actionsRemoved = obj.requireInt("actionsRemoved", min = 0),
            metadataRemoved = obj.requireBoolean("metadataRemoved"),
            attachmentsRemoved = obj.requireInt("attachmentsRemoved", min = 0)
        )
    }

    private fun parseFlattenInspect(root: Any?): FlattenInspectContract {
        val obj = requireObject(root)
        val fieldCount = obj.requireInt("fieldCount", min = 0, max = SecurityLimits.MAX_FORM_FIELDS)
        val annotationCount = obj.requireInt("annotationCount", min = 0, max = SecurityLimits.MAX_GRAPH_NODES)
        val hasSignatures = obj.requireBoolean("hasSignatures")
        return FlattenInspectContract(
            fieldCount = fieldCount,
            annotationCount = annotationCount,
            hasSignatures = hasSignatures
        )
    }

    private fun parseCheckEncryption(root: Any?): CheckEncryptionContract {
        val obj = requireObject(root)
        val isEncrypted = obj.requireBoolean("isEncrypted")
        return CheckEncryptionContract(isEncrypted = isEncrypted)
    }

    private fun parseLinearizeCheck(root: Any?): LinearizeCheckContract {
        val obj = requireObject(root)
        val isLinearized = obj.requireBoolean("isLinearized")
        require(!isLinearized) { "Linearization cannot be certified by this engine" }
        val status = obj.requireString("verificationStatus", maxLength = 32)
        require(status == "NOT_VERIFIED") { "Invalid linearization verification status" }
        val pageCount = obj.requireInt("pageCount", min = 1, max = SecurityLimits.MAX_PAGE_COUNT)
        val header = if (obj.has("headerStatus")) obj.requireString("headerStatus", maxLength = 32) else "NO_HEADER"
        require(header in setOf("NO_HEADER", "HEADER_PRESENT", "INCONSISTENT_HEADER")) { "Invalid linearization header status" }
        return LinearizeCheckContract(false, pageCount, status, header)
    }

    private fun parseArchiveInspect(root: Any?): ArchiveInspectContract {
        val obj = requireObject(root)
        val version = obj.requireString("pdfaVersionDetected", maxLength = 64)
        val score = obj.requireInt("complianceScore", min = 0, max = 100)
        val isCompliant = obj.requireBoolean("isCompliant")
        require(!isCompliant) { "Preliminary checks cannot certify PDF/A" }
        val status = obj.requireString("certificationStatus", maxLength = 32)
        require(status == "NOT_CERTIFIED") { "Invalid PDF/A certification status" }
        val scope = obj.requireString("assessmentScope", maxLength = 32)
        require(scope == "PRELIMINARY_PDF_A_CHECKS") { "Invalid PDF/A assessment scope" }
        require(version == "Unknown (not certified)") { "Unverified PDF/A version claim" }
        val checksArray = obj.requireArray("checks", maxItems = 100)
        val checks = mutableListOf<ArchiveCheckItemContract>()
        for (i in 0 until checksArray.length()) {
            val c = checksArray.getJSONObject(i)
            val rule = c.requireString("rule", maxLength = 128)
            val isPassed = c.requireBoolean("isPassed")
            val details = c.requireString("details", maxLength = 512)
            val severity = c.requireString("severity", maxLength = 16)
            require(severity in listOf("INFO", "WARNING", "ERROR")) { "Invalid check severity: $severity" }
            checks.add(ArchiveCheckItemContract(rule = rule, isPassed = isPassed, details = details, severity = severity))
        }
        return ArchiveInspectContract(
            pdfaVersionDetected = version,
            complianceScore = score,
            checks = checks,
            isCompliant = false,
            certificationStatus = status,
            assessmentScope = scope
        )
    }

    private fun parseFontInspect(root: Any?): FontInspectContract {
        val arr = requireArray(root, maxItems = 500)
        val fonts = mutableListOf<FontInfoContract>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            fonts.add(FontInfoContract(
                postscriptName = obj.requireString("postscriptName", maxLength = 256),
                familyName = obj.requireString("familyName", maxLength = 256),
                formatType = obj.requireString("formatType", maxLength = 256),
                isEmbedded = obj.requireBoolean("isEmbedded"),
                isSubset = obj.requireBoolean("isSubset"),
                encoding = obj.requireString("encoding", maxLength = 256),
                pageCountUsed = obj.requireInt("pageCountUsed", min = 0)
            ))
        }
        return FontInspectContract(fonts = fonts)
    }

    private fun parseBookmarkRead(root: Any?): BookmarkReadContract {
        val arr = requireArray(root, maxItems = 500)
        val bookmarks = mutableListOf<BookmarkItemContract>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            bookmarks.add(BookmarkItemContract(
                title = obj.requireString("title", maxLength = 256),
                pageIndex = obj.requireInt("pageIndex", min = 0, max = SecurityLimits.MAX_PAGE_COUNT),
                level = obj.optInt("level", 0).coerceIn(0, 10)
            ))
        }
        return BookmarkReadContract(bookmarks = bookmarks)
    }

    private fun parseAttachmentList(root: Any?): AttachmentListContract {
        val arr = requireArray(root, maxItems = 500)
        val list = mutableListOf<AttachmentItemContract>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(AttachmentItemContract(
                attachmentId = obj.requireString("attachmentId", maxLength = 1024),
                name = obj.requireString("name", maxLength = 256),
                sizeBytes = obj.requireLong("sizeBytes", min = 0, max = SecurityLimits.MAX_OUTPUT_BYTES),
                mimeType = obj.requireString("mimeType", maxLength = 128)
            ))
        }
        require(list.map { it.attachmentId }.toSet().size == list.size) { "Duplicate attachment identifiers" }
        return AttachmentListContract(attachments = list)
    }

    private fun parseSearchRedact(root: Any?): SearchRedactContract {
        val obj = requireObject(root)
        val arr = obj.requireArray("boxes", maxItems = 5000)
        val boxes = mutableListOf<RedactionBox>()
        for (i in 0 until arr.length()) {
            val b = arr.getJSONObject(i)
            val page = b.requireInt("pageIndex", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)
            val left = b.requireDouble("left", min = 0.0, max = 1.0).toFloat()
            val top = b.requireDouble("top", min = 0.0, max = 1.0).toFloat()
            val right = b.requireDouble("right", min = 0.0, max = 1.0).toFloat()
            val bottom = b.requireDouble("bottom", min = 0.0, max = 1.0).toFloat()
            require(right >= left) { "Invalid box bounds: right < left" }
            require(bottom >= top) { "Invalid box bounds: bottom < top" }
            val label = b.optString("overlayLabel", "REDACTED")
            require(label.length <= 256) { "Label exceeds 256 chars" }
            boxes.add(RedactionBox(
                pageIndex = page,
                xRatio = left,
                yRatio = top,
                widthRatio = right - left,
                heightRatio = bottom - top,
                overlayLabel = label
            ))
        }
        return SearchRedactContract(boxes = boxes)
    }

    private fun parsePlanSplitBlank(root: Any?): PlanSplitBlankContract {
        val obj = requireObject(root)
        require(obj.requireBoolean("success")) { "PLAN_SPLIT_BLANK reported failure" }
        val groupsArr = obj.requireArray("groups", maxItems = SecurityLimits.MAX_OUTPUT_FILES)
        val groups = parseGroupsArray(groupsArr)
        return PlanSplitBlankContract(success = true, groups = groups)
    }

    private fun parsePlanSplitBookmarks(root: Any?): PlanSplitBookmarksContract {
        val obj = requireObject(root)
        require(obj.requireBoolean("success")) { "PLAN_SPLIT_BOOKMARKS reported failure" }
        val groupsArr = obj.requireArray("groups", maxItems = SecurityLimits.MAX_OUTPUT_FILES)
        val groups = parseGroupsArray(groupsArr)
        return PlanSplitBookmarksContract(success = true, groups = groups)
    }

    private fun parseGroupsArray(groupsArr: JSONArray): List<List<Int>> {
        require(groupsArr.length() in 1..SecurityLimits.MAX_BATCH_FDS)
        var previous = -1
        return List(groupsArr.length()) { i ->
            val group = groupsArr.get(i)
            require(group is JSONArray && group.length() in 1..100) { "Invalid split group" }
            List(group.length()) { j ->
                val index = group.get(j)
                require(index is Int && index in 0 until SecurityLimits.MAX_PAGE_COUNT && index > previous) {
                    "Split pages must be ordered, unique zero-based integers"
                }
                previous = index
                index
            }
        }
    }

    private fun parseAcroForm(root: Any?): OperationContract {
        val obj = requireObject(root)
        if (obj.has("hasAcroForm")) {
            return AcroFormHasFormContract(hasAcroForm = obj.requireBoolean("hasAcroForm"))
        }
        if (obj.has("fields")) {
            val arr = obj.requireArray("fields", maxItems = 1000)
            val fields = mutableListOf<FormFieldInfo>()
            for (i in 0 until arr.length()) {
                val f = arr.getJSONObject(i)
                val typeName = f.requireString("type", maxLength = 32)
                val type = try { FormFieldType.valueOf(typeName) } catch (_: Exception) { FormFieldType.OTHER }
                val opts = mutableListOf<String>()
                if (f.has("possibleOptions") && !f.isNull("possibleOptions")) {
                    val oArr = f.getJSONArray("possibleOptions")
                    require(oArr.length() <= 256) { "Too many options" }
                    for (j in 0 until oArr.length()) {
                        val s = oArr.getString(j)
                        require(s.length <= 256) { "Option string exceeds 256 chars" }
                        opts.add(s)
                    }
                }
                if (f.has("pageIndex")) {
                    f.requireInt("pageIndex", min = 0, max = SecurityLimits.MAX_PAGE_COUNT - 1)
                }
                for (key in listOf("xRatio", "yRatio", "widthRatio", "heightRatio")) {
                    if (f.has(key)) {
                        val ratio = f.getDouble(key)
                        require(ratio.isFinite() && ratio in 0.0..1.0) { "Invalid form field geometry" }
                    }
                }
                fields.add(FormFieldInfo(
                    name = f.requireString("name", maxLength = 256),
                    fullyQualifiedName = f.requireString("fullyQualifiedName", maxLength = 512),
                    type = type,
                    value = f.requireString("value", maxLength = 4096),
                    possibleOptions = opts,
                    isReadOnly = f.optBoolean("isReadOnly", false),
                    isRequired = f.optBoolean("isRequired", false),
                    pageIndex = f.optInt("pageIndex", 0),
                    xRatio = f.optDouble("xRatio", 0.0).toFloat(),
                    yRatio = f.optDouble("yRatio", 0.0).toFloat(),
                    widthRatio = f.optDouble("widthRatio", 0.0).toFloat(),
                    heightRatio = f.optDouble("heightRatio", 0.0).toFloat()
                ))
            }
            return AcroFormFieldsContract(fields = fields)
        }
        // Fill or create returns success/size
        return parseStandardOutput(root, 0)
    }

    private fun parseRepairDiagnose(root: Any?): RepairDiagnoseContract {
        val obj = requireObject(root)
        return RepairDiagnoseContract(
            hasValidHeader = obj.requireBoolean("hasValidHeader"),
            hasValidEof = obj.requireBoolean("hasValidEof"),
            recoveredPages = obj.requireInt("recoveredPages", min = 0, max = SecurityLimits.MAX_PAGE_COUNT),
            isEncrypted = obj.requireBoolean("isEncrypted"),
            pageTreeReadable = obj.requireBoolean("pageTreeReadable"),
            issueSummary = obj.requireString("issueSummary", maxLength = 1024),
            stageSummary = obj.requireString("stageSummary", maxLength = 1024)
        )
    }

    private fun parseRepairApply(root: Any?): RepairApplyContract {
        val obj = requireObject(root)
        require(obj.requireBoolean("success")) { "REPAIR_APPLY reported failure: success=false" }
        val sourcePages = obj.requireInt("sourcePages", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)
        val pages = obj.requireInt("recoveredPages", min = 1, max = SecurityLimits.MAX_PAGE_COUNT)
        require(obj.requireBoolean("rebuildVerified")) { "REPAIR_APPLY output was not reopened and verified" }
        // Older rebuilds only checked the page tree. They carry no evidence of readable content.
        val checks = if (obj.has("pageChecks")) obj.requireString("pageChecks", pages) else "U".repeat(pages)
        require(checks.length == pages && checks.all { it in "RDUF" })
        require(checks.count { it != 'U' } <= SecurityLimits.MAX_REPAIR_CHECKS)
        return RepairApplyContract(
            success = true,
            sourcePages = sourcePages,
            recoveredPages = pages,
            headerRestored = obj.requireBoolean("headerRestored"),
            eofRestored = obj.requireBoolean("eofRestored"),
            rebuildVerified = true,
            pageChecks = checks
        )
    }

    private fun parseDeskew(root: Any?): DeskewContract {
        val obj = requireObject(root)
        val count = obj.requireInt("straightenedCount", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)
        return DeskewContract(success = true, straightenedCount = count)
    }

    private fun parseOfficeExport(root: Any?): OfficeExportContract {
        val obj = requireObject(root)
        require(obj.requireBoolean("success")) { "Office export reported failure: success=false" }
        return OfficeExportContract(
            success = true,
            pageCount = obj.requireInt("pageCount", min = 0, max = SecurityLimits.MAX_PAGE_COUNT),
            outputSizeBytes = obj.requireLong("outputSizeBytes", min = 0),
            itemsExtracted = obj.requireInt("itemsExtracted", min = 0)
        )
    }

    private fun parseTableExtract(root: Any?, targetCount: Int): TableExtractContract {
        val obj = requireObject(root)
        require(!obj.has("error")) { "Worker reported error" }
        val success = if (obj.has("success")) obj.requireBoolean("success") else true
        require(success) { "Worker reported failure: success=false" }
        val empty = if (obj.has("empty")) obj.requireBoolean("empty") else false
        val rowCount = obj.requireInt("rowCount", min = 0, max = CsvParser.MAX_ROWS)
        val count = if (obj.has("count") && !obj.isNull("count")) {
            obj.requireInt("count", min = 0)
        } else {
            if (empty) 0 else 1
        }
        if (empty) {
            require(rowCount == 0) { "Table extraction marked empty but rowCount is $rowCount" }
        }
        return TableExtractContract(
            success = true,
            empty = empty,
            rowCount = rowCount,
            count = count
        )
    }


    private fun parseImageAnalyze(root: Any?): ImageAnalysisContract {
        val obj = requireObject(root)
        val size = obj.requireLong("originalSizeBytes", min = 0)
        val mime = obj.requireString("mimeType", maxLength = 128)
        val formatName = obj.requireString("formatName", maxLength = 64)
        val isSupported = obj.requireBoolean("isSupported")
        val statusName = obj.requireString("validationStatus", maxLength = 64)
        val status = ImageValidationStatus.valueOf(statusName)

        val width = obj.requireInt("width", min = 0, max = 8192)
        val height = obj.requireInt("height", min = 0, max = 8192)

        when (status) {
            ImageValidationStatus.ALLOWED,
            ImageValidationStatus.WARNING_ALREADY_COMPRESSED -> {
                require(isSupported) { "isSupported must be true for status $status" }
                require(width > 0 && height > 0) { "Dimensions must be positive for status $status: ${width}x${height}" }
            }
            ImageValidationStatus.DENIED_UNSUPPORTED_FORMAT,
            ImageValidationStatus.DENIED_CORRUPT -> {
                require(!isSupported) { "isSupported must be false for status $status" }
                require(width == 0 && height == 0) { "Dimensions must be 0x0 for status $status: ${width}x${height}" }
            }
            ImageValidationStatus.DENIED_TOO_SMALL -> {
                require(!isSupported) { "isSupported must be false for status $status" }
                require(width > 0 && height > 0) { "Dimensions must be positive for status $status: ${width}x${height}" }
            }
        }

        val valMsg = if (obj.has("validationMessage") && !obj.isNull("validationMessage")) obj.requireString("validationMessage", maxLength = 1024) else null
        val altSug = if (obj.has("alternativeSuggestion") && !obj.isNull("alternativeSuggestion")) obj.requireString("alternativeSuggestion", maxLength = 1024) else null
        val estBytes = obj.requireLong("estimatedCompressedBytes", min = 0)
        val estSavings = obj.requireInt("estimatedSavingsPercent", min = 0, max = 100)

        // Canonical wire format: enum-string representation
        val qlStr = obj.requireString("qualityLoss", maxLength = 64)
        val qualityLoss = PerceivedQualityLoss.valueOf(qlStr)

        val analysis = ImageAnalysis(
            width = width,
            height = height,
            originalSizeBytes = size,
            mimeType = mime,
            formatName = formatName,
            isSupported = isSupported,
            validationStatus = status,
            validationMessage = valMsg,
            alternativeSuggestion = altSug,
            estimatedCompressedBytes = estBytes,
            estimatedSavingsPercent = estSavings,
            qualityLoss = qualityLoss
        )
        return ImageAnalysisContract(analysis = analysis)
    }

    private fun parseImageBounds(root: Any?): ImageBoundsContract {
        val obj = requireObject(root)
        val w = obj.requireInt("outWidth", min = 1, max = 8192)
        val h = obj.requireInt("outHeight", min = 1, max = 8192)
        return ImageBoundsContract(outWidth = w, outHeight = h)
    }

    private fun parseImageCompression(root: Any?): ImageCompressionResultContract {
        val obj = requireObject(root)
        val success = obj.requireBoolean("success")
        require(success) { "Image compression reported failure" }
        val orig = obj.requireLong("originalSize", min = 0)
        val comp = obj.requireLong("compressedSize", min = 0)
        val w = obj.requireInt("width", min = 0, max = 8192)
        val h = obj.requireInt("height", min = 0, max = 8192)
        val format = obj.requireString("format", maxLength = 32)
        val error = if (obj.has("error") && !obj.isNull("error")) obj.requireString("error", maxLength = 256) else null
        return ImageCompressionResultContract(
            result = ImageCompressionResult(
                success = true,
                originalSize = orig,
                compressedSize = comp,
                width = w,
                height = h,
                format = format,
                error = error
            )
        )
    }

    private fun parseImageList(root: Any?): ImageListContract {
        val arr = requireArray(root, maxItems = 500)
        val list = mutableListOf<EmbeddedImageInfo>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            list.add(EmbeddedImageInfo(
                id = obj.requireString("id", maxLength = 128),
                pageIndex = obj.requireInt("pageIndex", min = 0, max = SecurityLimits.MAX_PAGE_COUNT),
                resourceName = obj.requireString("resourceName", maxLength = 128),
                width = obj.requireInt("width", min = 1, max = 8192),
                height = obj.requireInt("height", min = 1, max = 8192),
                format = obj.requireString("format", maxLength = 32),
                thumbnailBitmap = null
            ))
        }
        return ImageListContract(images = list)
    }

    private fun parseComparePages(root: JSONObject): ComparePagesContract {
        val first = root.requireInt("firstPage", 1, SecurityLimits.MAX_PAGE_COUNT)
        val texts = root.requireArray("pages", ComparePagesContract.MAX_PAGES)
        val boxes = root.requireArray("geometry", ComparePagesContract.MAX_PAGES)
        require(texts.length() in 1..(SecurityLimits.MAX_PAGE_COUNT - first + 1))
        require(texts.length() == boxes.length())
        require((0 until texts.length()).all { texts.get(it) is String })
        fun box(obj: JSONObject): CompareBox {
            fun coordinate(name: String) = obj.requireDouble(name, -10_000_000.0, 10_000_000.0)
            val bounds = CompareBox(coordinate("left"), coordinate("bottom"), coordinate("right"), coordinate("top"))
            require(bounds.left < bounds.right && bounds.bottom < bounds.top)
            return bounds
        }
        val geometry = List(boxes.length()) { index ->
            val item = requireObject(boxes.get(index))
            val media = box(item.requireObject("media"))
            val crop = box(item.requireObject("crop"))
            require(crop.left >= media.left && crop.bottom >= media.bottom &&
                crop.right <= media.right && crop.top <= media.top)
            val rotation = item.requireInt("rotation", 0, 270)
            require(rotation % 90 == 0)
            CompareGeometry(media, crop, rotation, item.requireDouble("userUnit", 0.000001, 75_000.0))
        }
        return ComparePagesContract(first, parseTextPages(texts).pages, geometry)
    }

    private fun parseTextPages(root: Any?): TextPagesContract {
        val arr = requireArray(root, maxItems = SecurityLimits.MAX_PAGE_COUNT)
        val pages = mutableListOf<String>()
        var totalChars = 0L
        for (i in 0 until arr.length()) {
            val s = arr.getString(i)
            require(s.length <= MAX_LONG_STRING_LENGTH) { "Page text exceeds maximum length" }
            totalChars += s.length
            require(totalChars <= SecurityLimits.MAX_OUTPUT_BYTES) { "Aggregate extracted text exceeds limit" }
            pages.add(s)
        }
        return TextPagesContract(pages = pages)
    }

    private fun parseFindOccurrences(root: Any?): FindOccurrencesContract {
        val obj = requireObject(root)
        val total = obj.requireInt("totalMatches", min = 0)
        val affected = obj.requireInt("pagesAffected", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)
        val occArr = obj.requireArray("occurrences", maxItems = 5000)
        val occList = mutableListOf<TextMatchOccurrence>()
        for (i in 0 until occArr.length()) {
            val o = occArr.getJSONObject(i)
            val b = o.requireObject("bounds")
            val left = b.requireDouble("left").toFloat()
            val top = b.requireDouble("top").toFloat()
            val right = b.requireDouble("right").toFloat()
            val bottom = b.requireDouble("bottom").toFloat()
            occList.add(TextMatchOccurrence(
                pageIndex = o.requireInt("pageIndex", min = 0, max = SecurityLimits.MAX_PAGE_COUNT),
                matchedText = o.requireString("matchedText", maxLength = 256),
                snippet = o.requireString("snippet", maxLength = 512),
                bounds = android.graphics.RectF(left, top, right, bottom),
                fontSize = o.requireDouble("fontSize", min = 0.0).toFloat(),
                displayBounds = if (o.isNull("displayBounds")) null else {
                    val display = o.requireObject("displayBounds")
                    val x1 = display.requireDouble("left", min = 0.0, max = 1.0).toFloat()
                    val y1 = display.requireDouble("top", min = 0.0, max = 1.0).toFloat()
                    val x2 = display.requireDouble("right", min = 0.0, max = 1.0).toFloat()
                    val y2 = display.requireDouble("bottom", min = 0.0, max = 1.0).toFloat()
                    require(x1 < x2 && y1 < y2) { "Invalid match display bounds" }
                    android.graphics.RectF(x1, y1, x2, y2)
                }
            ))
        }
        return FindOccurrencesContract(summary = FindReplaceSummary(
            totalMatches = total,
            pagesAffected = affected,
            occurrences = occList
        ))
    }

    private fun parseReplaceAll(root: Any?): ReplaceAllContract {
        val count = when (root) {
            is Number -> {
                val value = assertIntegral(root, "replacementsCount")
                require(value in 0L..Int.MAX_VALUE.toLong()) { "replacementsCount out of integer range: $value" }
                value.toInt()
            }
            is JSONObject -> root.requireInt("count", min = 0)
            else -> throw IllegalArgumentException("Expected integer for REPLACE_ALL result")
        }
        return ReplaceAllContract(replacementsCount = count)
    }

    private fun parseTextFormat(root: Any?): TextFormatContract {
        val text = when (root) {
            is String -> root
            is JSONObject -> root.requireString("text", maxLength = MAX_LONG_STRING_LENGTH)
            else -> throw IllegalArgumentException("Expected string for TEXT_FORMAT result")
        }
        require(text.length <= MAX_LONG_STRING_LENGTH) { "Formatted text exceeds length limit" }
        return TextFormatContract(convertedText = text)
    }

    private fun parseMarkdown(root: Any?): MarkdownContract {
        val text = when (root) {
            is String -> root
            is JSONObject -> root.requireString("text", maxLength = MAX_LONG_STRING_LENGTH)
            else -> throw IllegalArgumentException("Expected string for MARKDOWN result")
        }
        require(text.length <= MAX_LONG_STRING_LENGTH) { "Markdown text exceeds length limit" }
        return MarkdownContract(markdownText = text)
    }

    private fun parseCompress(root: Any?): CompressContract {
        val obj = requireObject(root)
        val size = obj.requireLong("size", min = 0)
        val images = obj.requireInt("imagesProcessed", min = 0)
        val signatures = obj.requireBoolean("hasSignatures")
        return CompressContract(
            size = size,
            imagesProcessed = images,
            hasSignatures = signatures
        )
    }

    private fun parsePdfAnalysis(root: Any?): PdfAnalysisContract {
        val obj = requireObject(root)
        val pageCount = obj.requireInt("pageCount", min = 1, max = SecurityLimits.MAX_PAGE_COUNT)
        val imageCount = obj.requireInt("imageCount", min = 0)
        val hasSignatures = obj.requireBoolean("hasSignatures")
        val scenario = obj.requireString("scenario", maxLength = 64)
        require(scenario in listOf("SIGNED_OFFICIAL", "TEXT_VECTOR", "SCANNED_IMAGE_HEAVY", "MIXED")) {
            "Invalid analysis scenario: $scenario"
        }
        val quality = obj.requireDouble("recommendedQuality", min = 0.0, max = 1.0).toFloat()
        val reason = obj.requireString("recommendationReason", maxLength = 256)
        return PdfAnalysisContract(
            pageCount = pageCount,
            imageCount = imageCount,
            hasSignatures = hasSignatures,
            scenario = scenario,
            recommendedQuality = quality,
            recommendationReason = reason
        )
    }

    private fun parseStandardOutput(root: Any?, targetCount: Int): StandardOutputContract {
        when (root) {
            is JSONObject -> {
                require(!root.has("error")) { "Worker reported error" }
                if (root.has("renderedCount")) {
                    val count = root.requireInt("renderedCount", min = 0)
                    require(count == targetCount) { "Output count mismatch: expected $targetCount, got $count" }
                }
                val size = if (root.has("size") && !root.isNull("size")) {
                    root.requireLong("size", min = 0)
                } else if (root.has("outBytes") && !root.isNull("outBytes")) {
                    root.requireLong("outBytes", min = 0)
                } else {
                    0L
                }
                val count = if (root.has("count") && !root.isNull("count")) {
                    root.requireInt("count", min = 0)
                } else {
                    1
                }
                return StandardOutputContract(success = true, size = size, count = count)
            }
            is Boolean -> {
                require(root) { "Worker reported boolean false" }
                return StandardOutputContract(success = true)
            }
            is Number -> {
                val size = assertIntegral(root, "size")
                require(size >= 0) { "Output size must be non-negative: $size" }
                return StandardOutputContract(success = true, size = size)
            }
            else -> throw IllegalArgumentException("Unsupported or invalid standard output payload shape: ${root?.javaClass?.name}")
        }
    }

    // --- Result File Transports (F02) ---

    fun parseOutlineFile(file: File): ReflowDocumentContract {
        require(file.exists()) { "Outline file does not exist" }
        val length = file.length()
        require(length <= MAX_FILE_RESULT_BYTES) { "Outline file exceeds limit: $length bytes" }
        val text = file.readText(Charsets.UTF_8)
        return parseOutlineJson(text)
    }

    fun parseOutlineJson(text: String): ReflowDocumentContract {
        require(text.length <= MAX_FILE_RESULT_BYTES) { "Outline JSON string exceeds limit" }

        var depth = 0
        var quoted = false
        var escaped = false
        for (char in text) {
            if (quoted) {
                if (escaped) escaped = false else if (char == '\\') escaped = true else if (char == '"') quoted = false
            } else when (char) {
                '"' -> quoted = true
                '\'', '/' -> throw IllegalArgumentException("Invalid JSON token outside string: '$char'")
                '{', '[' -> {
                    depth++
                    require(depth <= SecurityLimits.MAX_RESPONSE_DEPTH) { "Outline JSON nesting exceeds limit" }
                }
                '}', ']' -> {
                    depth--
                    require(depth >= 0) { "Unbalanced delimiters in outline JSON" }
                }
            }
        }
        require(depth == 0 && !quoted) { "Unclosed delimiter in outline JSON" }

        val tokener = JSONTokener(text)
        val root = tokener.nextValue()
        val trailing = tokener.nextClean()
        require(trailing == '\u0000') { "Trailing non-whitespace in outline JSON: '$trailing'" }

        return parseOutlineObject(requireObject(root))
    }

    private fun parseOutlineObject(obj: JSONObject): ReflowDocumentContract {
        require(!obj.has("error")) { "Worker reported error in outline file" }

        val sectionsArr = obj.requireArray("sections", maxItems = 2000)
        val sections = mutableListOf<ReflowSectionContract>()
        var totalParagraphs = 0
        for (i in 0 until sectionsArr.length()) {
            val secObj = sectionsArr.getJSONObject(i)
            val pageNum = secObj.requireInt("pageNumber", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)
            val title = if (secObj.has("title") && !secObj.isNull("title")) secObj.requireString("title", maxLength = 256) else null
            val pArr = secObj.requireArray("paragraphs", maxItems = 500)
            val pars = mutableListOf<String>()
            for (j in 0 until pArr.length()) {
                totalParagraphs++
                require(totalParagraphs <= 10000) { "Total reflow paragraphs exceed 10000" }
                val p = pArr.getString(j)
                require(p.length <= 8192) { "Paragraph text exceeds 8192 chars" }
                pars.add(p)
            }
            sections.add(ReflowSectionContract(pageNumber = pageNum, title = title, paragraphs = pars))
        }

        val bookmarksArr = obj.requireArray("bookmarks", maxItems = SecurityLimits.MAX_OUTLINE_BOOKMARKS)
        var totalBookmarks = 0
        fun parseBookmarks(arr: JSONArray, currentDepth: Int): List<OutlineBookmarkContract> {
            if (arr.length() == 0) return emptyList()
            require(currentDepth <= SecurityLimits.MAX_OUTLINE_CHILD_DEPTH) { "Bookmark tree exceeds the outline depth limit" }
            val list = mutableListOf<OutlineBookmarkContract>()
            // At the last wire level only, deeper rows are encoded as a bounded preorder.
            val levels = mutableListOf(list)
            for (i in 0 until arr.length()) {
                totalBookmarks++
                require(totalBookmarks <= SecurityLimits.MAX_OUTLINE_BOOKMARKS) { "Too many outline bookmarks" }
                val b = arr.getJSONObject(i)
                val title = b.requireString("title", maxLength = 256)
                val page = b.requireInt("pageNumber", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)
                val children = if (b.has("children") && !b.isNull("children")) {
                    parseBookmarks(b.getJSONArray("children"), currentDepth + 1)
                } else emptyList()
                if (currentDepth == SecurityLimits.MAX_OUTLINE_CHILD_DEPTH) {
                    require(!b.has("children")) { "Unexpected children at outline depth limit" }
                    val extra = if (b.has("extraDepth")) b.requireInt(
                        "extraDepth", min = 1, max = SecurityLimits.MAX_READER_OUTLINE_DEPTH - currentDepth
                    ) else 0
                    require(extra < levels.size) { "Outline row has no parent" }
                    while (levels.size > extra + 1) levels.removeAt(levels.lastIndex)
                    val descendants = mutableListOf<OutlineBookmarkContract>()
                    levels[extra].add(OutlineBookmarkContract(title, page, descendants))
                    levels.add(descendants)
                } else {
                    require(!b.has("extraDepth")) { "Unexpected outline indentation" }
                    list.add(OutlineBookmarkContract(title = title, pageNumber = page, children = children))
                }
            }
            return list
        }
        val bookmarks = parseBookmarks(bookmarksArr, 0)

        val isScannedOnly = obj.requireBoolean("isScannedOnly")
        val totalPages = obj.requireInt("totalPages", min = 0, max = SecurityLimits.MAX_PAGE_COUNT)

        val labels = if (!obj.has("pageLabels")) emptyMap() else {
            val data = obj.getJSONObject("pageLabels")
            require(data.length() <= totalPages) { "Too many page labels" }
            buildMap {
                for (key in data.keys()) {
                    val page = key.toIntOrNull()
                    require(page != null && page in 0 until totalPages && page.toString() == key) {
                        "Invalid page label index"
                    }
                    val label = data.requireString(key, maxLength = 64)
                    require(label.isNotBlank() && label.none { it.isISOControl() }) { "Invalid page label" }
                    put(page, label)
                }
            }
        }

        return ReflowDocumentContract(
            sections = sections,
            bookmarks = bookmarks,
            isScannedOnly = isScannedOnly,
            totalPages = totalPages,
            pageLabels = labels
        )
    }

    fun parseCsvTableFile(file: File): String {
        require(file.exists()) { "CSV table file does not exist" }
        val length = file.length()
        require(length <= MAX_FILE_RESULT_BYTES) { "CSV file exceeds limit: $length bytes" }
        // The length check must also bound the read if the file changes afterwards.
        val bytes = ByteArray(length.toInt())
        file.inputStream().use { input ->
            var offset = 0
            while (offset < bytes.size) {
                val read = input.read(bytes, offset, bytes.size - offset)
                require(read > 0) { "CSV file changed during validation" }
                offset += read
            }
            require(input.read() == -1) { "CSV file changed during validation" }
        }
        return validateCsvTableBytes(bytes)
    }

    fun validateCsvTableBytes(bytes: ByteArray): String {
        require(bytes.size <= MAX_FILE_RESULT_BYTES) { "CSV file exceeds limit" }
        return validateCsvTable(bytes.toString(Charsets.UTF_8))
    }

    fun validateCsvTable(csvText: String): String {
        require(csvText.length <= MAX_FILE_RESULT_BYTES) { "CSV text exceeds limit" }
        var rowCount = 0
        var totalCells = 0
        var columns = 0
        var cellChars = 0
        var started = false
        var quoted = false
        var closedQuote = false
        fun character() {
            cellChars++
            require(cellChars <= 1024) { "CSV cell character limit exceeded (max 1024)" }
        }
        fun cell() {
            columns++; totalCells++
            require(columns <= 128) { "CSV column limit exceeded (max 128)" }
            require(totalCells <= 20000) { "CSV total cells limit exceeded (max 20000)" }
            cellChars = 0; started = false; closedQuote = false
        }
        fun row() {
            rowCount++
            require(rowCount <= 5000) { "CSV row limit exceeded (max 5000)" }
            columns = 0
        }
        var index = 0
        while (index < csvText.length) {
            val ch = csvText[index]
            if (quoted) {
                if (ch == '"') {
                    if (index + 1 < csvText.length && csvText[index + 1] == '"') {
                        character(); index++ // Two encoded quotes are one decoded character.
                    } else { quoted = false; closedQuote = true }
                } else character() // Embedded CR/LF are cell characters, not records.
            } else when (ch) {
                ',' -> cell()
                '\r', '\n' -> {
                    cell(); row()
                    if (ch == '\r' && index + 1 < csvText.length && csvText[index + 1] == '\n') index++
                }
                '"' -> {
                    require(!started && !closedQuote) { "Malformed CSV: quote in unquoted field" }
                    quoted = true; started = true
                }
                else -> {
                    require(!closedQuote) { "Malformed CSV: character after closing quote" }
                    started = true; character()
                }
            }
            index++
        }
        require(!quoted) { "Malformed CSV: unclosed quote" }
        if (started || closedQuote || columns > 0) { cell(); row() }
        return csvText
    }

    // --- JSON Helper Extensions ---

    private fun requireObject(root: Any?): JSONObject {
        require(root is JSONObject) { "Expected JSONObject root, got ${root?.javaClass?.name ?: "null"}" }
        return root
    }

    private fun requireArray(root: Any?, maxItems: Int): JSONArray {
        require(root is JSONArray) { "Expected JSONArray root, got ${root?.javaClass?.name ?: "null"}" }
        require(root.length() <= maxItems) { "Array length ${root.length()} exceeds limit of $maxItems" }
        return root
    }

    private fun JSONObject.requireString(key: String, maxLength: Int = MAX_STRING_LENGTH): String {
        require(has(key) && !isNull(key)) { "Missing required string property '$key'" }
        val v = get(key)
        require(v is String) { "Property '$key' must be string, got ${v.javaClass.name}" }
        require(v.length <= maxLength) { "Property '$key' exceeds max length of $maxLength" }
        return v
    }

    private fun assertIntegral(v: Number, key: String): Long {
        when (v) {
            is Int -> return v.toLong()
            is Long -> return v
            is Short -> return v.toLong()
            is Byte -> return v.toLong()
            is Double -> {
                require(v.isFinite() && !v.isNaN() && v == Math.floor(v)) {
                    "Property '$key' must be an exact integer, got fractional or non-finite double: $v"
                }
                require(v >= -9223372036854775808.0 && v < 9223372036854775808.0) {
                    "Property '$key' with value $v is outside representable Long range"
                }
                val l = v.toLong()
                require(l.toDouble() == v) { "Property '$key' with value $v exceeds exact integer representation" }
                return l
            }
            is Float -> {
                val d = v.toDouble()
                require(v.isFinite() && !v.isNaN() && d == Math.floor(d)) {
                    "Property '$key' must be an exact integer, got fractional or non-finite float: $v"
                }
                require(d >= -9223372036854775808.0 && d < 9223372036854775808.0) {
                    "Property '$key' with value $v is outside representable Long range"
                }
                val l = v.toLong()
                require(l.toFloat() == v) { "Property '$key' with value $v exceeds exact integer representation" }
                return l
            }
            is java.math.BigInteger -> {
                require(v >= java.math.BigInteger.valueOf(Long.MIN_VALUE) && v <= java.math.BigInteger.valueOf(Long.MAX_VALUE)) {
                    "Property '$key' with value $v is outside representable Long range"
                }
                return v.toLong()
            }
            is java.math.BigDecimal -> {
                try {
                    val bi = v.toBigIntegerExact()
                    require(bi >= java.math.BigInteger.valueOf(Long.MIN_VALUE) && bi <= java.math.BigInteger.valueOf(Long.MAX_VALUE)) {
                        "Property '$key' with value $v is outside representable Long range"
                    }
                    return bi.toLong()
                } catch (_: ArithmeticException) {
                    throw IllegalArgumentException("Property '$key' must be an exact integer, got fractional decimal: $v")
                }
            }
            else -> {
                val s = v.toString()
                try {
                    val bd = java.math.BigDecimal(s)
                    val bi = bd.toBigIntegerExact()
                    require(bi >= java.math.BigInteger.valueOf(Long.MIN_VALUE) && bi <= java.math.BigInteger.valueOf(Long.MAX_VALUE)) {
                        "Property '$key' with value $v is outside representable Long range"
                    }
                    return bi.toLong()
                } catch (e: IllegalArgumentException) {
                    throw e
                } catch (_: ArithmeticException) {
                    throw IllegalArgumentException("Property '$key' must be an exact integer, got fractional value: $v")
                } catch (_: Exception) {
                    val d = v.toDouble()
                    require(d.isFinite() && !d.isNaN() && d == Math.floor(d)) {
                        "Property '$key' must be an exact integer, got $v"
                    }
                    require(d >= -9223372036854775808.0 && d < 9223372036854775808.0) {
                        "Property '$key' with value $v is outside representable Long range"
                    }
                    val l = d.toLong()
                    require(l.toDouble() == d) { "Property '$key' with value $v exceeds exact integer representation" }
                    return l
                }
            }
        }
    }

    private fun JSONObject.requireInt(key: String, min: Int = Int.MIN_VALUE, max: Int = Int.MAX_VALUE): Int {
        require(has(key) && !isNull(key)) { "Missing required int property '$key'" }
        val v = get(key)
        require(v is Number) { "Property '$key' must be number, got ${v.javaClass.name}" }
        val longVal = assertIntegral(v, key)
        require(longVal in min.toLong()..max.toLong()) { "Property '$key' with value $longVal out of range $min..$max" }
        return longVal.toInt()
    }

    private fun JSONObject.requireLong(key: String, min: Long = Long.MIN_VALUE, max: Long = Long.MAX_VALUE): Long {
        require(has(key) && !isNull(key)) { "Missing required long property '$key'" }
        val v = get(key)
        require(v is Number) { "Property '$key' must be number, got ${v.javaClass.name}" }
        val longVal = assertIntegral(v, key)
        require(longVal in min..max) { "Property '$key' with value $longVal out of range $min..$max" }
        return longVal
    }

    private fun JSONObject.requireDouble(key: String, min: Double = Double.NEGATIVE_INFINITY, max: Double = Double.POSITIVE_INFINITY): Double {
        require(has(key) && !isNull(key)) { "Missing required double property '$key'" }
        val v = get(key)
        require(v is Number) { "Property '$key' must be number, got ${v.javaClass.name}" }
        val d = v.toDouble()
        require(d.isFinite() && d in min..max) { "Property '$key' with value $d out of range $min..$max" }
        return d
    }

    private fun JSONObject.requireBoolean(key: String): Boolean {
        require(has(key) && !isNull(key)) { "Missing required boolean property '$key'" }
        val v = get(key)
        require(v is Boolean) { "Property '$key' must be boolean, got ${v.javaClass.name}" }
        return v
    }

    private fun JSONObject.requireArray(key: String, maxItems: Int): JSONArray {
        require(has(key) && !isNull(key)) { "Missing required array property '$key'" }
        val v = get(key)
        require(v is JSONArray) { "Property '$key' must be JSONArray, got ${v.javaClass.name}" }
        require(v.length() <= maxItems) { "Array '$key' length ${v.length()} exceeds limit of $maxItems" }
        return v
    }

    private fun JSONObject.requireObject(key: String): JSONObject {
        require(has(key) && !isNull(key)) { "Missing required object property '$key'" }
        val v = get(key)
        require(v is JSONObject) { "Property '$key' must be JSONObject, got ${v.javaClass.name}" }
        return v
    }
}
