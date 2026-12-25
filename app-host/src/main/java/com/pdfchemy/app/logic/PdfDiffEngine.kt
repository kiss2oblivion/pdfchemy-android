package com.pdfchemy.app.logic

import kotlinx.coroutines.ensureActive
import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.createBitmap

data class PageDiffResult(
    val pageIndex: Int,
    val diffPercent: Float,
    val diffBitmap: Bitmap?,
    val textAddedLines: List<String>,
    val textRemovedLines: List<String>,
    val doc1PageIndex: Int? = pageIndex,
    val doc2PageIndex: Int? = pageIndex,
    val alignmentLabel: String = "",
    val textShownAsBlock: Boolean = false
)

data class DocumentDiffSummary(
    val totalPagesDoc1: Int,
    val totalPagesDoc2: Int,
    val identicalPages: Int,
    val modifiedPages: Int,
    val pageDiffs: List<PageDiffResult>,
    val rangeDoc1: IntRange = 0 until totalPagesDoc1,
    val rangeDoc2: IntRange = 0 until totalPagesDoc2
) {
    fun recyclePreviews() { pageDiffs.forEach { it.diffBitmap?.recycle() } }
}

object PdfDiffEngine {

    data class PageAlignment(
        val doc1PageIndex: Int?,
        val doc2PageIndex: Int?,
        val similarity: Float
    )

    const val MAX_PAGES_PER_DOCUMENT = 32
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

            suspend fun readSelectedText(uri: Uri, pages: IntRange): List<String> =
                JailEngineBridge.callTyped<TextPagesContract>(
                    context, "TEXT_PAGES", uri, null,
                    params = mapOf("firstPage" to pages.first + 1, "lastPage" to pages.last + 1)
                ).pages.also { check(it.size == pages.count()) { "Page text count changed during comparison" } }

            val texts1 = readSelectedText(first.uri, selected1)
            val texts2 = readSelectedText(second.uri, selected2)

            val comparisonContext = kotlinx.coroutines.currentCoroutineContext()
            val alignments = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                alignPagesChecked(texts1, texts2) { comparisonContext.ensureActive() }
            }
            var previewBytes = 0L
            for ((idx, pair) in alignments.withIndex()) {
                comparisonContext.ensureActive()
                val p1 = pair.doc1PageIndex?.plus(selected1.first)
                val p2 = pair.doc2PageIndex?.plus(selected2.first)
                var bmp1: Bitmap? = null
                var bmp2: Bitmap? = null
                try {
                    bmp1 = p1?.let { checkNotNull(PdfEditor.renderPageBitmap(context, first.uri, it, 720)) }
                    bmp2 = p2?.let { checkNotNull(PdfEditor.renderPageBitmap(context, second.uri, it, 720)) }

                    val lines1 = if (p1 != null) texts1.getOrNull(p1 - selected1.first)?.lines()?.map(String::trim)?.filter(String::isNotBlank).orEmpty() else emptyList()
                    val lines2 = if (p2 != null) texts2.getOrNull(p2 - selected2.first)?.lines()?.map(String::trim)?.filter(String::isNotBlank).orEmpty() else emptyList()

                    val textDiff = computeLineDiff(lines1, lines2) { comparisonContext.ensureActive() }
                    val visual = if (bmp1 != null && bmp2 != null) {
                        generateVisualDiff(bmp1, bmp2) { comparisonContext.ensureActive() }
                    } else if (bmp1 == null && bmp2 != null) {
                        100f to generateSinglePageTinted(bmp2, Color.argb(160, 46, 125, 50))
                    } else if (bmp1 != null && bmp2 == null) {
                        100f to generateSinglePageTinted(bmp1, Color.argb(160, 198, 40, 40))
                    } else {
                        100f to null
                    }

                    val label = when {
                        p1 != null && p2 != null -> "Page ${p1 + 1} vs ${p2 + 1}"
                        p1 != null -> "Page ${p1 + 1} (Removed in Doc 2)"
                        p2 != null -> "Page ${p2 + 1} (Added in Doc 2)"
                        else -> "Page ${idx + 1}"
                    }

                    val preview = visual.second?.let { bitmap ->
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
                            diffPercent = visual.first,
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

            val identical = diffs.count {
                it.diffPercent < 0.05f &&
                    it.textAddedLines.isEmpty() &&
                    it.textRemovedLines.isEmpty() &&
                    it.doc1PageIndex != null &&
                    it.doc2PageIndex != null
            }
            completed = true
            return DocumentDiffSummary(count1, count2, identical, diffs.size - identical, diffs, selected1, selected2)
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
        output.appendLine("Original ${name(originalName)} (${pages(summary.rangeDoc1, summary.totalPagesDoc1)})")
        output.appendLine("Revised ${name(revisedName)} (${pages(summary.rangeDoc2, summary.totalPagesDoc2)})")
        output.appendLine("${summary.modifiedPages} changed, ${summary.identicalPages} identical")
        for (page in summary.pageDiffs) {
            checkCancellation()
            output.appendLine()
            output.appendLine(page.alignmentLabel)
            output.appendLine("Visual difference ${String.format(java.util.Locale.ROOT, "%.2f%%", page.diffPercent)}")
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

    private fun alignPagesChecked(texts1: List<String>, texts2: List<String>, checkCancellation: () -> Unit): List<PageAlignment> {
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

        val simMatrix = Array(n) { i ->
            checkCancellation()
            FloatArray(m) { j ->
                computePageSimilarity(tokens1[i], tokens2[j], texts1[i], texts2[j], i == j)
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
        return alignment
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
    private fun generateVisualDiff(
        bmp1: Bitmap,
        bmp2: Bitmap,
        checkCancellation: () -> Unit
    ): Pair<Float, Bitmap> {
        val width = maxOf(bmp1.width, bmp2.width)
        val height = maxOf(bmp1.height, bmp2.height)
        com.pdfchemy.app.security.SecurityLimits.requirePixels(width, height)
        val diff = createBitmap(width, height)
        try {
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
                    val changed = inFirst != inSecond ||
                        kotlin.math.abs(Color.red(c1) - Color.red(c2)) > 30 ||
                        kotlin.math.abs(Color.green(c1) - Color.green(c2)) > 30 ||
                        kotlin.math.abs(Color.blue(c1) - Color.blue(c2)) > 30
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
            return changedPixels * 100f / (width.toLong() * height) to diff
        } catch (error: Throwable) {
            diff.recycle()
            throw error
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
