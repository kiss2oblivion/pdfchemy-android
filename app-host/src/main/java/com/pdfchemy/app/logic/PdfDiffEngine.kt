package com.pdfchemy.app.logic

import kotlinx.coroutines.ensureActive
import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.createBitmap

enum class VisualDiffStatus { IDENTICAL, DIFFERENT, UNKNOWN }

data class PageDiffResult(
    val pageIndex: Int,
    val diffPercent: Float,
    val diffBitmap: Bitmap?,
    val textAddedLines: List<String>,
    val textRemovedLines: List<String>,
    val doc1PageIndex: Int? = pageIndex,
    val doc2PageIndex: Int? = pageIndex,
    val alignmentLabel: String = "",
    val textShownAsBlock: Boolean = false,
    val geometryChanged: Boolean = false,
    val reordered: Boolean = false,
    val visualDiffStatus: VisualDiffStatus = if (diffPercent == 0f) VisualDiffStatus.IDENTICAL else VisualDiffStatus.DIFFERENT
) {
    fun isIdentical(): Boolean = visualDiffStatus == VisualDiffStatus.IDENTICAL && !isModified()

    fun isModified(): Boolean = geometryChanged || reordered || visualDiffStatus == VisualDiffStatus.DIFFERENT ||
        textAddedLines.isNotEmpty() || textRemovedLines.isNotEmpty() ||
        doc1PageIndex == null || doc2PageIndex == null
}

data class DocumentDiffSummary(
    val totalPagesDoc1: Int,
    val totalPagesDoc2: Int,
    val identicalPages: Int,
    val modifiedPages: Int,
    val pageDiffs: List<PageDiffResult>,
    val rangeDoc1: IntRange = 0 until totalPagesDoc1,
    val rangeDoc2: IntRange = 0 until totalPagesDoc2
) {
    val inconclusivePages: Int get() = pageDiffs.size - identicalPages - modifiedPages

    fun recyclePreviews() { pageDiffs.forEach { it.diffBitmap?.recycle() } }
}

object PdfDiffEngine {

    data class PageAlignment(
        val doc1PageIndex: Int?,
        val doc2PageIndex: Int?,
        val similarity: Float,
        val reordered: Boolean = false
    )

    internal data class VisualDiffResult(
        val diffPercent: Float,
        val bitmap: Bitmap?,
        val status: VisualDiffStatus
    )

    const val MAX_PAGES_PER_DOCUMENT = ComparePagesContract.MAX_PAGES
    private const val PREVIEW_BUDGET_BYTES = 40L * 1024 * 1024
    internal class ComparisonRangeTooLarge : IllegalArgumentException()
    internal class InvalidPageRange(val documentNumber: Int, val pageCount: Int) : IllegalArgumentException()

    internal fun parseRange(input: String, pageCount: Int, documentNumber: Int): IntRange {
        val matching = if (input.isBlank()) 1..pageCount else {
            val bounds = input.trim().split('-', limit = 3).map { it.trim().toIntOrNull() }
            val start = bounds.firstOrNull() ?: throw InvalidPageRange(documentNumber, pageCount)
            val end = if (bounds.size == 1) start else bounds.getOrNull(1)
            if (bounds.size > 2 || end == null) throw InvalidPageRange(documentNumber, pageCount)
            start..end
        }
        if (matching.isEmpty() || matching.first < 1 || matching.last > pageCount) {
            throw InvalidPageRange(documentNumber, pageCount)
        }
        return (matching.first - 1)..(matching.last - 1)
    }

    suspend fun compareDocuments(
        context: Context,
        uri1: Uri,
        uri2: Uri,
        range1: String = "",
        range2: String = ""
    ): DocumentDiffSummary {
        val stager = com.pdfchemy.app.utils.DocumentStager
        val snapshots = mutableListOf<com.pdfchemy.app.jail.StagedPdf>()
        val leases = mutableListOf<java.io.Closeable>()
        val diffs = mutableListOf<PageDiffResult>()
        var completed = false
        try {
            val first = stager.stageDocumentCancellableWithLease(context, uri1).also { snapshots.add(it.document); leases.add(it.lease) }.document
            val second = stager.stageDocumentCancellableWithLease(context, uri2).also { snapshots.add(it.document); leases.add(it.lease) }.document
            val count1 = PdfEditor.getPageCount(context, first.uri)
            val count2 = PdfEditor.getPageCount(context, second.uri)
            val selected1 = parseRange(range1, count1, 1)
            val selected2 = parseRange(range2, count2, 2)
            if (selected1.count() > MAX_PAGES_PER_DOCUMENT || selected2.count() > MAX_PAGES_PER_DOCUMENT) {
                throw ComparisonRangeTooLarge()
            }

            suspend fun readSelected(uri: Uri, pages: IntRange) =
                JailEngineBridge.callTyped<ComparePagesContract>(
                    context, "COMPARE_PAGES", uri, null,
                    params = mapOf("firstPage" to pages.first + 1, "lastPage" to pages.last + 1)
                ).also { check(it.firstPage == pages.first + 1 && it.pages.size == pages.count()) }

            val a = readSelected(first.uri, selected1)
            val b = readSelected(second.uri, selected2)
            val texts1 = a.pages
            val texts2 = b.pages
            val comparisonContext = kotlinx.coroutines.currentCoroutineContext()
            suspend fun renderPage(uri: Uri, page: Int, width: Int): Bitmap? =
                try {
                    PdfEditor.renderPageBitmap(context, uri, page, width)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }

            val repeated = CompareSampling.repeatedText(texts1, texts2)
            suspend fun samples(uri: Uri, selected: IntRange, texts: List<String>) = texts.mapIndexed { i, text ->
                comparisonContext.ensureActive()
                if (text.isNotBlank() && text.trim() !in repeated) null else {
                    val thumb = renderPage(uri, selected.first + i, CompareSampling.FINGERPRINT_WIDTH)
                    try {
                        thumb?.let { CompareSampling.fingerprint(it) { comparisonContext.ensureActive() } }
                    } finally {
                        thumb?.recycle()
                    }
                }
            }

            val alignments = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                val scans1 = samples(first.uri, selected1, texts1)
                val scans2 = samples(second.uri, selected2, texts2)
                alignPagesChecked(texts1, texts2, scans1, scans2) { comparisonContext.ensureActive() }
            }
            var previewBytes = 0L
            for ((idx, pair) in alignments.withIndex()) {
                comparisonContext.ensureActive()
                val p1 = pair.doc1PageIndex?.plus(selected1.first)
                val p2 = pair.doc2PageIndex?.plus(selected2.first)
                var bmp1: Bitmap? = null
                var bmp2: Bitmap? = null
                try {
                    val g1 = pair.doc1PageIndex?.let(a.geometry::get)
                    val g2 = pair.doc2PageIndex?.let(b.geometry::get)
                    val geometryChanged = g1 != null && g2 != null && CompareSampling.changed(g1, g2)
                    bmp1 = p1?.let { renderPage(first.uri, it, CompareSampling.targetWidth(requireNotNull(g1))) }
                    bmp2 = p2?.let { renderPage(second.uri, it, CompareSampling.targetWidth(requireNotNull(g2))) }

                    val lines1 = if (p1 != null) texts1.getOrNull(p1 - selected1.first)?.lines()?.map(String::trim)?.filter(String::isNotBlank).orEmpty() else emptyList()
                    val lines2 = if (p2 != null) texts2.getOrNull(p2 - selected2.first)?.lines()?.map(String::trim)?.filter(String::isNotBlank).orEmpty() else emptyList()

                    val textDiff = computeLineDiff(lines1, lines2) { comparisonContext.ensureActive() }
                    val visual = when {
                        bmp1 != null && bmp2 != null -> {
                            val result = generateVisualDiff(bmp1, bmp2) { comparisonContext.ensureActive() }
                            if (result.status == VisualDiffStatus.IDENTICAL &&
                                (!CompareSampling.sufficient(requireNotNull(g1), bmp1.width, bmp1.height) ||
                                    !CompareSampling.sufficient(requireNotNull(g2), bmp2.width, bmp2.height))) {
                                result.bitmap?.recycle()
                                VisualDiffResult(0f, null, VisualDiffStatus.UNKNOWN)
                            } else result
                        }
                        bmp1 == null && bmp2 == null -> VisualDiffResult(0f, null, VisualDiffStatus.UNKNOWN)
                        p1 == null || p2 == null -> {
                            val preview = if (p1 == null) {
                                bmp2?.let { generateSinglePageTinted(it, Color.argb(160, 46, 125, 50)) }
                            } else {
                                bmp1?.let { generateSinglePageTinted(it, Color.argb(160, 198, 40, 40)) }
                            }
                            VisualDiffResult(100f, preview, VisualDiffStatus.DIFFERENT)
                        }
                        else -> VisualDiffResult(0f, null, VisualDiffStatus.UNKNOWN)
                    }

                    val label = when {
                        p1 != null && p2 != null -> "Page ${p1 + 1} vs ${p2 + 1}"
                        p1 != null -> "Page ${p1 + 1} (Removed in Doc 2)"
                        p2 != null -> "Page ${p2 + 1} (Added in Doc 2)"
                        else -> "Page ${idx + 1}"
                    }

                    val preview = visual.bitmap?.let { bitmap ->
                        val bytes = bitmap.allocationByteCount.toLong()
                        if (bytes > PREVIEW_BUDGET_BYTES - previewBytes) {
                            bitmap.recycle()
                            null
                        } else {
                            previewBytes += bytes
                            bitmap
                        }
                    }
                    diffs.add(
                        PageDiffResult(
                            pageIndex = idx,
                            diffPercent = visual.diffPercent,
                            visualDiffStatus = visual.status,
                            geometryChanged = geometryChanged,
                            reordered = pair.reordered,
                            diffBitmap = preview,
                            textAddedLines = textDiff.added,
                            textRemovedLines = textDiff.removed,
                            textShownAsBlock = textDiff.shownAsBlock,
                            doc1PageIndex = p1,
                            doc2PageIndex = p2,
                            alignmentLabel = label
                        )
                    )
                } finally {
                    bmp1?.recycle()
                    bmp2?.recycle()
                }
            }

            val identical = diffs.count(PageDiffResult::isIdentical)
            val modified = diffs.count(PageDiffResult::isModified)
            completed = true
            return DocumentDiffSummary(count1, count2, identical, modified, diffs, selected1, selected2)
        } finally {
            if (!completed) diffs.forEach { it.diffBitmap?.recycle() }
            snapshots.zip(listOf(uri1, uri2)).filter { (snapshot, original) -> snapshot.uri != original }.forEach { stager.release(it.first) }
            leases.forEach { it.close() }
        }
    }

    internal fun writeReport(
        output: java.io.Writer,
        summary: DocumentDiffSummary,
        originalName: String,
        revisedName: String,
        checkCancellation: () -> Unit = {}
    ) {
        fun name(value: String) = value.filterNot { it.isISOControl() }.take(256)
        fun pages(range: IntRange, total: Int) = "${range.first + 1}-${range.last + 1} of $total"
        output.appendLine("PDF comparison report")
        output.appendLine("Matches cover extracted lines, page boxes (0.01 pt), rotation, UserUnit and sampled pixels.")
        output.appendLine("At least one sample per point is required for a visual match. Previews are illustrative.")
        output.appendLine("Byte identity, finer detail and other PDF semantics are outside this comparison.")
        output.appendLine("Original ${name(originalName)} (${pages(summary.rangeDoc1, summary.totalPagesDoc1)})")
        output.appendLine("Revised ${name(revisedName)} (${pages(summary.rangeDoc2, summary.totalPagesDoc2)})")
        output.appendLine("${summary.modifiedPages} changed, ${summary.identicalPages} identical")
        if (summary.inconclusivePages > 0) output.appendLine("${summary.inconclusivePages} inconclusive")
        for (page in summary.pageDiffs) {
            checkCancellation()
            output.appendLine()
            output.appendLine(page.alignmentLabel)
            if (page.geometryChanged) output.appendLine("Page geometry changed")
            if (page.reordered) output.appendLine("Page order changed")
            when {
                page.visualDiffStatus == VisualDiffStatus.UNKNOWN -> output.appendLine("Visual comparison unavailable")
                page.diffPercent > 0f && page.diffPercent < 0.01f -> output.appendLine("Visual difference <0.01%")
                else -> output.appendLine("Visual difference ${String.format(java.util.Locale.ROOT, "%.2f%%", page.diffPercent)}")
            }
            if (page.textShownAsBlock) output.appendLine("Large text difference shown as changed blocks")
            for (line in page.textAddedLines) {
                checkCancellation()
                output.appendLine("+ $line")
            }
            for (line in page.textRemovedLines) {
                checkCancellation()
                output.appendLine("- $line")
            }
        }
    }

    fun alignPages(texts1: List<String>, texts2: List<String>): List<PageAlignment> =
        alignPagesChecked(texts1, texts2) {}

    internal fun alignPagesChecked(
        texts1: List<String>,
        texts2: List<String>,
        scans1: List<IntArray?> = emptyList(),
        scans2: List<IntArray?> = emptyList(),
        checkCancellation: () -> Unit
    ): List<PageAlignment> {
        checkCancellation()
        val n = texts1.size
        val m = texts2.size
        require(n <= com.pdfchemy.app.security.SecurityLimits.MAX_PAGE_COUNT &&
            m <= com.pdfchemy.app.security.SecurityLimits.MAX_PAGE_COUNT) { "Too many pages to compare" }
        require((n.toLong() + 1) * (m.toLong() + 1) <= 1_000_000L) {
            "Page alignment exceeds its memory budget; compare smaller page ranges"
        }

        if (n == 0 && m == 0) return emptyList()
        if (n == 0) return (0 until m).map { PageAlignment(null, it, 0f) }
        if (m == 0) return (0 until n).map { PageAlignment(it, null, 0f) }

        val tokens1 = texts1.map { extractPageTokens(it) }
        val tokens2 = texts2.map { extractPageTokens(it) }

        // A thumbnail alone cannot distinguish unrelated labels rendered below its resolution.
        val labels1 = texts1.map { it.trim() }
        val labels2 = texts2.map { it.trim() }
        val simMatrix = Array(n) { i ->
            checkCancellation()
            FloatArray(m) { j ->
                val left = scans1.getOrNull(i)
                val right = scans2.getOrNull(j)
                if (left != null && right != null) {
                    if (labels1[i] == labels2[j] && left.contentEquals(right)) 1f else 0f
                } else computePageSimilarity(tokens1[i], tokens2[j], texts1[i], texts2[j], i == j)
            }
        }

        val dp = Array(n + 1) { FloatArray(m + 1) }

        for (i in 1..n) {
            checkCancellation()
            for (j in 1..m) {
                val s = simMatrix[i - 1][j - 1]
                val matchScore = if (s >= 0.20f) {
                    (s * 10f) + (if (i == j) 0.5f else 0f)
                } else {
                    -1000f
                }
                val diag = dp[i - 1][j - 1] + matchScore
                val up = dp[i - 1][j]
                val left = dp[i][j - 1]
                dp[i][j] = maxOf(up, left, diag)
            }
        }

        val alignment = mutableListOf<PageAlignment>()
        var i = n
        var j = m

        while (i > 0 || j > 0) {
            if (i > 0 && j > 0) {
                val s = simMatrix[i - 1][j - 1]
                val matchScore = if (s >= 0.20f) (s * 10f) + (if (i == j) 0.5f else 0f) else -1000f
                if (s >= 0.20f && kotlin.math.abs(dp[i][j] - (dp[i - 1][j - 1] + matchScore)) < 0.001f) {
                    alignment.add(PageAlignment(i - 1, j - 1, s))
                    i--
                    j--
                    continue
                }
            }
            if (j > 0 && (i == 0 || kotlin.math.abs(dp[i][j] - dp[i][j - 1]) < 0.001f)) {
                alignment.add(PageAlignment(null, j - 1, 0f))
                j--
            } else if (i > 0) {
                alignment.add(PageAlignment(i - 1, null, 0f))
                i--
            } else {
                break
            }
        }

        alignment.reverse()
        if (scans1.isEmpty() || scans2.isEmpty()) return alignment

        // Recover unique exact image matches that cross the monotone alignment.
        // Leave ambiguous repetitions in sequence and verify every pair at full scale.
        val removed = alignment.filter { it.doc2PageIndex == null }.mapNotNull { it.doc1PageIndex }
        val added = alignment.filter { it.doc1PageIndex == null }.mapNotNull { it.doc2PageIndex }
        val moves = mutableMapOf<Int, Int>()
        for (i1 in removed) {
            checkCancellation()
            val sample = scans1[i1] ?: continue
            val j2 = added.singleOrNull { labels1[i1] == labels2[it] && sample.contentEquals(scans2[it]) } ?: continue
            if (removed.count { labels1[i1] == labels1[it] && sample.contentEquals(scans1[it]) } == 1) moves[i1] = j2
        }
        val result = mutableListOf<PageAlignment>()
        val pendingLeft = mutableListOf<Int>()
        val pendingRight = mutableListOf<Int>()
        fun flushGap() {
            if (pendingLeft.size == pendingRight.size && pendingLeft.all { scans1[it] != null } &&
                pendingRight.all { scans2[it] != null }) {
                // Changed scans between two reliable anchors still need pixel comparison.
                pendingLeft.zip(pendingRight) { l, r -> result.add(PageAlignment(l, r, 0f)) }
            } else {
                pendingLeft.forEach { result.add(PageAlignment(it, null, 0f)) }
                pendingRight.forEach { result.add(PageAlignment(null, it, 0f)) }
            }
            pendingLeft.clear()
            pendingRight.clear()
        }
        for (item in alignment) {
            val l = item.doc1PageIndex
            val r = item.doc2PageIndex
            when {
                l == null -> if (r != null && r !in moves.values) pendingRight.add(r)
                r == null && l !in moves -> pendingLeft.add(l)
                else -> {
                    flushGap()
                    result.add(if (r == null) PageAlignment(l, moves.getValue(l), 1f, reordered = true) else item)
                }
            }
        }
        flushGap()
        return result
    }

    private fun extractPageTokens(text: String): Set<String> {
        if (text.isBlank()) return emptySet()
        return text.lowercase()
            .split(Regex("[^\\p{L}\\p{Nd}]+"))
            .filter { it.length >= 2 }
            .toSet()
    }

    private fun computePageSimilarity(
        tokens1: Set<String>,
        tokens2: Set<String>,
        raw1: String,
        raw2: String,
        isSameIndex: Boolean
    ): Float {
        if (tokens1.isEmpty() && tokens2.isEmpty()) {
            return if (raw1.trim() == raw2.trim() && raw1.isNotBlank()) 1.0f
            else if (isSameIndex) 0.8f
            else 0.0f
        }
        if (tokens1.isEmpty() || tokens2.isEmpty()) return 0.0f
        val intersectionSize = tokens1.intersect(tokens2).size
        val unionSize = tokens1.union(tokens2).size
        if (unionSize == 0) return 1.0f
        return intersectionSize.toFloat() / unionSize.toFloat()
    }

    private fun generateSinglePageTinted(source: Bitmap, tintColor: Int): Bitmap? {
        return try {
            val bmp = createBitmap(source.width, source.height)
            val canvas = android.graphics.Canvas(bmp)
            canvas.drawBitmap(source, 0f, 0f, null)
            canvas.drawColor(tintColor)
            bmp
        } catch (_: Exception) {
            null
        }
    }
    internal fun generateVisualDiff(
        bmp1: Bitmap,
        bmp2: Bitmap,
        checkCancellation: () -> Unit = {}
    ): VisualDiffResult {
        var preview: Bitmap? = null
        try {
            val width = maxOf(bmp1.width, bmp2.width)
            val height = maxOf(bmp1.height, bmp2.height)
            com.pdfchemy.app.security.SecurityLimits.requirePixels(width, height)
            val diff = createBitmap(width, height)
            preview = diff
            val first = IntArray(bmp1.width)
            val second = IntArray(bmp2.width)
            val row = IntArray(width)
            var changedPixels = 0
            for (y in 0 until height) {
                checkCancellation()
                if (y < bmp1.height) bmp1.getPixels(first, 0, first.size, 0, y, first.size, 1)
                if (y < bmp2.height) bmp2.getPixels(second, 0, second.size, 0, y, second.size, 1)
                for (x in 0 until width) {
                    val inFirst = y < bmp1.height && x < bmp1.width
                    val inSecond = y < bmp2.height && x < bmp2.width
                    val c1 = if (inFirst) first[x] else Color.WHITE
                    val c2 = if (inSecond) second[x] else Color.WHITE
                    val changed = inFirst != inSecond || c1 != c2
                    row[x] = if (changed) {
                        changedPixels++
                        Color.argb(230, 235, 30, 100)
                    } else {
                        val gray = (Color.red(c2) + Color.green(c2) + Color.blue(c2)) / 3
                        Color.argb(120, gray, gray, gray)
                    }
                }
                diff.setPixels(row, 0, width, 0, y, width, 1)
            }
            val percent = changedPixels * 100f / (width.toLong() * height)
            val status = if (changedPixels == 0) VisualDiffStatus.IDENTICAL else VisualDiffStatus.DIFFERENT
            preview = null
            return VisualDiffResult(percent, diff, status)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return VisualDiffResult(0f, null, VisualDiffStatus.UNKNOWN)
        } finally {
            preview?.recycle()
        }
    }

    internal data class LineDiff(val added: List<String>, val removed: List<String>, val shownAsBlock: Boolean = false)

    internal fun computeLineDiff(
        lines1: List<String>,
        lines2: List<String>,
        checkCancellation: () -> Unit = {}
    ): LineDiff {
        var prefix = 0
        val shorter = minOf(lines1.size, lines2.size)
        while (prefix < shorter && lines1[prefix] == lines2[prefix]) prefix++
        var suffix = 0
        while (suffix < shorter - prefix && lines1[lines1.lastIndex - suffix] == lines2[lines2.lastIndex - suffix]) suffix++
        val l1 = lines1.subList(prefix, lines1.size - suffix)
        val l2 = lines2.subList(prefix, lines2.size - suffix)
        if (l1.isEmpty() || l2.isEmpty()) return LineDiff(l2, l1)

        val n = l1.size
        val m = l2.size
        if ((n + 1L) * (m + 1L) > 1_000_000L) return LineDiff(l2, l1, shownAsBlock = true)
        val dp = Array(n + 1) { IntArray(m + 1) }

        for (i in 1..n) {
            checkCancellation()
            val item1 = l1[i - 1]
            for (j in 1..m) {
                dp[i][j] = if (item1 == l2[j - 1]) {
                    dp[i - 1][j - 1] + 1
                } else {
                    maxOf(dp[i - 1][j], dp[i][j - 1])
                }
            }
        }

        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        var i = n
        var j = m

        while (i > 0 || j > 0) {
            if (i > 0 && j > 0 && l1[i - 1] == l2[j - 1]) {
                i--
                j--
            } else if (j > 0 && (i == 0 || dp[i][j - 1] >= dp[i - 1][j])) {
                added.add(l2[j - 1])
                j--
            } else {
                removed.add(l1[i - 1])
                i--
            }
        }

        added.reverse()
        removed.reverse()
        return LineDiff(added, removed)
    }
}
