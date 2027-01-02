package com.pdfchemy.app.jail.engines

import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.abs

/** A rectangular cell may cover several grid columns and several successive rows. */
internal data class WordCell(val row: Int, val column: Int, val width: Int, val height: Int)
internal data class WordFrame(val x: List<Float>, val y: List<Float>, val cells: List<List<WordCell>>)
internal data class WordGraphics(
    val images: List<WordDrawing>,
    val frames: List<WordFrame>,
    val composite: Boolean = false,
    val uncertainText: Boolean = false,
    val vectorRegions: List<RectF> = emptyList()
) {
    fun requireReadableText() {
        require(!uncertainText) { "Text may be clipped, hidden or covered. Use page images for this document." }
    }
}

/** Collect straight painted edges in display coordinates. Ambiguous diagrams fall back to text layout. */
internal class WordTableRules(private val display: Matrix) {
    private data class BorderSegment(val horizontal: Boolean, val at: Float, val from: Float, val to: Float) {
        val top get() = if (horizontal) at else from
        val bottom get() = if (horizontal) at else to
    }

    private val pending = mutableListOf<BorderSegment>()
    private val fills = mutableListOf<BorderSegment>()
    private val painted = mutableListOf<BorderSegment>()
    private var overflow = false

    fun line(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (overflow || abs(x1 - x2) > .25f && abs(y1 - y2) > .25f) return
        val p = floatArrayOf(x1, y1, x2, y2)
        display.mapPoints(p)
        if (!p.all { it.isFinite() }) return
        val dx = abs(p[0] - p[2])
        val dy = abs(p[1] - p[3])
        val rule = when {
            dx >= MIN && dy < .25f -> BorderSegment(true, p[1], minOf(p[0], p[2]), maxOf(p[0], p[2]))
            dy >= MIN && dx < .25f -> BorderSegment(false, p[0], minOf(p[1], p[3]), maxOf(p[1], p[3]))
            else -> return
        }
        pending.add(rule)
        if (pending.size + painted.size > MAX_RULES) overflow = true
    }

    // Some PDF generators use filled strips instead of stroked lines.
    fun rectangle(x1: Float, y1: Float, x2: Float, y2: Float) {
        if (overflow) return
        val rect = RectF(x1, y1, x2, y2).apply { sort() }
        display.mapRect(rect)
        if (rect.height() in .05f..3f && rect.width() >= MIN) {
            fills.add(BorderSegment(true, rect.centerY(), rect.left, rect.right))
        } else if (rect.width() in .05f..3f && rect.height() >= MIN) {
            fills.add(BorderSegment(false, rect.centerX(), rect.top, rect.bottom))
        }
        if (fills.size + painted.size > MAX_RULES) overflow = true
    }

    fun paint(stroke: Boolean, clips: Iterable<Path>) {
        val source = if (stroke) pending else fills
        if (overflow || source.isEmpty()) return
        val clip = RectF(-Float.MAX_VALUE, -Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        for (path in clips) {
            val rect = RectF()
            if (!path.isRect(rect)) return
            display.mapRect(rect)
            if (!clip.intersect(rect)) return
        }
        for (r in source) {
            val visible = if (r.horizontal) {
                if (r.at !in clip.top..clip.bottom) continue
                r.copy(from = maxOf(clip.left, r.from), to = minOf(clip.right, r.to))
            } else {
                if (r.at !in clip.left..clip.right) continue
                r.copy(from = maxOf(clip.top, r.from), to = minOf(clip.bottom, r.to))
            }
            if (visible.to - visible.from >= MIN) painted.add(visible)
        }
    }

    fun clearPath() {
        pending.clear()
        fills.clear()
    }

    fun frames(): List<WordFrame> {
        if (overflow || painted.size < 6) return emptyList()
        val bands = mutableListOf<MutableList<BorderSegment>>()
        var bottom = Float.NEGATIVE_INFINITY
        for (rule in painted.sortedBy { it.top }) {
            if (bands.isEmpty() || rule.top > bottom + SNAP) bands.add(mutableListOf())
            bands.last().add(rule)
            bottom = maxOf(bottom, rule.bottom)
        }
        return bands.mapNotNull(::frame)
    }

    private fun frame(band: List<BorderSegment>): WordFrame? {
        val (horizontal, vertical) = band.partition { it.horizontal }
        fun coordinates(lines: List<BorderSegment>): List<Float> {
            val result = mutableListOf<Float>()
            for (p in lines.map { it.at }.sorted()) {
                if (result.isEmpty() || p - result.last() > SNAP) result.add(p)
            }
            return result
        }
        val x = coordinates(vertical)
        val y = coordinates(horizontal)
        if (x.size !in 3..33 || y.size !in 3..129) return null
        if ((x.zipWithNext() + y.zipWithNext()).any { (a, b) -> b - a < MIN }) return null

        // Join collinear fragments and record which cell boundaries are actually present.
        fun walls(lines: List<BorderSegment>, across: List<Float>, along: List<Float>): List<BooleanArray> {
            val sorted = lines.sortedBy { it.from }
            return across.map { at ->
                val segments = sorted.filter { abs(it.at - at) <= SNAP }
                BooleanArray(along.lastIndex) { i ->
                    var end = along[i]
                    for (s in segments) {
                        if (s.from > end + SNAP) break
                        end = maxOf(end, s.to)
                    }
                    end >= along[i + 1] - SNAP
                }
            }
        }
        val h = walls(horizontal, y, x)
        val v = walls(vertical, x, y)
        if (listOf(h.first(), h.last(), v.first(), v.last()).any { edge -> edge.any { !it } }) return null
        val cells = List(y.lastIndex) { arrayOfNulls<WordCell>(x.lastIndex) }
        for (r in cells.indices) for (c in cells[r].indices) {
            if (cells[r][c] != null) continue
            var endCol = c + 1
            var endRow = r + 1
            while (!v[endCol][r]) endCol++
            while (!h[endRow][c]) endRow++
            val cell = WordCell(r, c, endCol - c, endRow - r)
            for (i in r until endRow) for (j in c until endCol) {
                // Refuse open and non-rectangular merges instead of shifting text across cells.
                if (cells[i][j] != null || v[j][i] != (j == c) || v[j + 1][i] != (j + 1 == endCol) ||
                    h[i][j] != (i == r) || h[i + 1][j] != (i + 1 == endRow)) return null
                cells[i][j] = cell
            }
        }
        return WordFrame(x, y, cells.map { it.requireNoNulls().toList() })
    }

    private companion object {
        const val SNAP = 1.5f
        const val MIN = 8f
        const val MAX_RULES = 1024
    }
}
