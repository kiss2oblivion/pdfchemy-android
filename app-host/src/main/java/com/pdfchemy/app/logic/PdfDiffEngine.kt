package com.pdfchemy.app.logic

import kotlinx.coroutines.ensureActive
import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.graphics.createBitmap

enum class VisualDiffStatus {
    IDENTICAL,
    DIFFERENT,
    UNKNOWN
}

data class PageDiffResult(
    val pageIndex: Int,
    val diffPercent: Float,
    val diffBitmap: Bitmap?,
    val textAddedLines: List<String>,
    val textRemovedLines: List<String>,
    val doc1PageIndex: Int? = pageIndex,
    val doc2PageIndex: Int? = pageIndex,
    val alignmentLabel: String = "",
    val visualDiffStatus: VisualDiffStatus = if (diffPercent < 0.05f) VisualDiffStatus.IDENTICAL else VisualDiffStatus.DIFFERENT,
    val textDiffTruncated: Boolean = false
) {
    fun isIdentical(): Boolean = visualDiffStatus == VisualDiffStatus.IDENTICAL &&
        !textDiffTruncated &&
        textAddedLines.isEmpty() &&
        textRemovedLines.isEmpty() &&
        doc1PageIndex != null &&
        doc2PageIndex != null
}

data class DocumentDiffSummary(
    val totalPagesDoc1: Int,
    val totalPagesDoc2: Int,
    val identicalPages: Int,
    val modifiedPages: Int,
    val pageDiffs: List<PageDiffResult>
)

object PdfDiffEngine {

    data class PageAlignment(
        val doc1PageIndex: Int?,
        val doc2PageIndex: Int?,
        val similarity: Float
    )

    internal data class VisualDiffResult(
        val diffPercent: Float,
        val bitmap: Bitmap?,
        val status: VisualDiffStatus
    )

    internal data class TextDiffResult(
        val added: List<String>,
        val removed: List<String>,
        val truncated: Boolean
    )

    suspend fun compareDocuments(context: Context, uri1: Uri, uri2: Uri): DocumentDiffSummary {
        val stager = com.pdfchemy.app.utils.DocumentStager
        val snapshots = mutableListOf<com.pdfchemy.app.jail.StagedPdf>()
        val leases = mutableListOf<java.io.Closeable>()
        val diffs = mutableListOf<PageDiffResult>()
        var completed = false
        try {
            val first = stager.stageDocumentCancellableWithLease(context, uri1).also { snapshots.add(it.document); leases.add(it.lease) }.document
            val second = stager.stageDocumentCancellableWithLease(context, uri2).also { snapshots.add(it.document); leases.add(it.lease) }.document
            val texts1 = JailEngineBridge.callTyped<TextPagesContract>(context, "TEXT_PAGES", first.uri, null).pages
            val texts2 = JailEngineBridge.callTyped<TextPagesContract>(context, "TEXT_PAGES", second.uri, null).pages

            val comparisonContext = kotlinx.coroutines.currentCoroutineContext()
            val alignments = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                alignPagesChecked(texts1, texts2) { comparisonContext.ensureActive() }
            }
            for ((idx, pair) in alignments.withIndex()) {
                val p1 = pair.doc1PageIndex
                val p2 = pair.doc2PageIndex
                var bmp1: Bitmap? = null
                var bmp2: Bitmap? = null
                try {
                    bmp1 = if (p1 != null) PdfEditor.renderPageBitmap(context, first.uri, p1, 720) else null
                    bmp2 = if (p2 != null) PdfEditor.renderPageBitmap(context, second.uri, p2, 720) else null

                    val lines1 = if (p1 != null) texts1.getOrNull(p1)?.lines()?.map(String::trim)?.filter(String::isNotBlank).orEmpty() else emptyList()
                    val lines2 = if (p2 != null) texts2.getOrNull(p2)?.lines()?.map(String::trim)?.filter(String::isNotBlank).orEmpty() else emptyList()

                    val textDiff = computeLineDiff(lines1, lines2)
                    val visual = if (bmp1 != null && bmp2 != null) {
                        generateVisualDiff(bmp1, bmp2)
                    } else if (bmp1 == null && bmp2 != null) {
                        VisualDiffResult(100f, generateSinglePageTinted(bmp2, Color.argb(160, 46, 125, 50)), VisualDiffStatus.DIFFERENT)
                    } else if (bmp1 != null && bmp2 == null) {
                        VisualDiffResult(100f, generateSinglePageTinted(bmp1, Color.argb(160, 198, 40, 40)), VisualDiffStatus.DIFFERENT)
                    } else {
                        VisualDiffResult(0f, null, VisualDiffStatus.UNKNOWN)
                    }

                    val label = when {
                        p1 != null && p2 != null -> "Page ${p1 + 1} vs ${p2 + 1}"
                        p1 != null -> "Page ${p1 + 1} (Removed in Doc 2)"
                        p2 != null -> "Page ${p2 + 1} (Added in Doc 2)"
                        else -> "Page ${idx + 1}"
                    }

                    diffs.add(
                        PageDiffResult(
                            pageIndex = idx,
                            diffPercent = visual.diffPercent,
                            diffBitmap = visual.bitmap,
                            textAddedLines = textDiff.added,
                            textRemovedLines = textDiff.removed,
                            doc1PageIndex = p1,
                            doc2PageIndex = p2,
                            alignmentLabel = label,
                            visualDiffStatus = visual.status,
                            textDiffTruncated = textDiff.truncated
                        )
                    )
                } finally {
                    bmp1?.recycle()
                    bmp2?.recycle()
                }
            }

            val identical = diffs.count(PageDiffResult::isIdentical)
            completed = true
            return DocumentDiffSummary(texts1.size, texts2.size, identical, diffs.size - identical, diffs)
        } finally {
            if (!completed) diffs.forEach { it.diffBitmap?.recycle() }
            snapshots.zip(listOf(uri1, uri2)).filter { (snapshot, original) -> snapshot.uri != original }.forEach { stager.release(it.first) }
            leases.forEach { it.close() }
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
    internal fun generateVisualDiff(bmp1: Bitmap, bmp2: Bitmap): VisualDiffResult {
        return try {
            val width1 = bmp1.width
            val height1 = bmp1.height
            val width2 = bmp2.width
            val height2 = bmp2.height
            com.pdfchemy.app.security.SecurityLimits.requirePixels(width1, height1)
            com.pdfchemy.app.security.SecurityLimits.requirePixels(width2, height2)

            // Compare on the union of both geometries. Any area present in only one
            // rendering is a difference, even when the overlapping pixels match.
            val width = maxOf(width1, width2)
            val height = maxOf(height1, height2)
            com.pdfchemy.app.security.SecurityLimits.requirePixels(width, height)
            val diffBmp = createBitmap(width, height)

            var diffPixelCount = 0
            val totalPixels = width * height
            val pixels1 = IntArray(width1 * height1)
            val pixels2 = IntArray(width2 * height2)
            val diffPixels = IntArray(totalPixels)

            bmp1.getPixels(pixels1, 0, width1, 0, 0, width1, height1)
            bmp2.getPixels(pixels2, 0, width2, 0, 0, width2, height2)

            for (y in 0 until height) {
                for (x in 0 until width) {
                    val idx = y * width + x
                    val inFirst = x < width1 && y < height1
                    val inSecond = x < width2 && y < height2
                    val c1 = if (inFirst) pixels1[y * width1 + x] else 0
                    val c2 = if (inSecond) pixels2[y * width2 + x] else 0
                    val different = !inFirst || !inSecond ||
                        kotlin.math.abs(Color.alpha(c1) - Color.alpha(c2)) > 30 ||
                        kotlin.math.abs(Color.red(c1) - Color.red(c2)) > 30 ||
                        kotlin.math.abs(Color.green(c1) - Color.green(c2)) > 30 ||
                        kotlin.math.abs(Color.blue(c1) - Color.blue(c2)) > 30

                    if (different) {
                        diffPixelCount++
                        diffPixels[idx] = Color.argb(230, 235, 30, 100)
                    } else {
                        val gray = (Color.red(c2) + Color.green(c2) + Color.blue(c2)) / 3
                        diffPixels[idx] = Color.argb(120, gray, gray, gray)
                    }
                }
            }

            diffBmp.setPixels(diffPixels, 0, width, 0, 0, width, height)
            val percent = (diffPixelCount.toFloat() / totalPixels.toFloat()) * 100f
            val status = if (percent < 0.05f) VisualDiffStatus.IDENTICAL else VisualDiffStatus.DIFFERENT
            VisualDiffResult(percent, diffBmp, status)
        } catch (_: Exception) {
            VisualDiffResult(0f, null, VisualDiffStatus.UNKNOWN)
        }
    }

    internal fun computeLineDiff(lines1: List<String>, lines2: List<String>): TextDiffResult {
        if (lines1.isEmpty()) return TextDiffResult(lines2, emptyList(), false)
        if (lines2.isEmpty()) return TextDiffResult(emptyList(), lines1, false)
        if (lines1 == lines2) return TextDiffResult(emptyList(), emptyList(), false)

        val maxLines = 600
        val truncated = lines1.size > maxLines || lines2.size > maxLines
        val l1 = if (lines1.size > maxLines) lines1.take(maxLines) else lines1
        val l2 = if (lines2.size > maxLines) lines2.take(maxLines) else lines2

        val n = l1.size
        val m = l2.size
        val dp = Array(n + 1) { IntArray(m + 1) }

        for (i in 1..n) {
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
            } else if (i > 0 && (j == 0 || dp[i][j - 1] < dp[i - 1][j])) {
                removed.add(l1[i - 1])
                i--
            }
        }

        added.reverse()
        removed.reverse()
        return TextDiffResult(added, removed, truncated)
    }
}
