package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfOfficeText.Line
import com.pdfchemy.app.jail.engines.PdfTableExtractorWorker.SpatialCell
import com.pdfchemy.app.security.SecurityLimits
import java.util.IdentityHashMap
import kotlin.math.abs

/** Coordinates are zero-based. Only explicitly drawn, closed rectangular grids can merge cells. */
internal data class SheetSpan(val top: Int, val left: Int, val bottom: Int, val right: Int)

internal data class OfficeSheet(val rows: List<List<String>>, val merges: List<SheetSpan>) {
    companion object {
        fun from(page: OfficePageContent, bodySize: Int, checkActive: () -> Unit): OfficeSheet {
            check(page.source == OfficePageContent.Source.NATIVE)
            require(page.text.lines.isNotEmpty() || page.graphics.images.isEmpty()) {
                "Run OCR on image-only pages before exporting table data"
            }
            val lines = page.text.lines.sortedBy { it.baseline }
            require(lines.size <= SecurityLimits.MAX_GRAPH_NODES) { "Too many rows on this page" }
            val tables = WordLayout.blocks(page.text, emptyList(), bodySize, page.graphics.frames)
                .filterIsInstance<WordLayout.Grid>()
            val used = IdentityHashMap<Line, Boolean>()
            for (table in tables) for (row in table.rows) for (cell in row) for (line in cell) {
                require(used.put(line, true) == null) { "Overlapping table regions" }
            }
            val loose = lines.filterNot { used.containsKey(it) }
            val out = ArrayList<List<String>>()
            val spans = mutableListOf<SheetSpan>()
            var capacity = SecurityLimits.MAX_GRAPH_NODES
            fun append(row: List<String>) {
                require(row.size <= 256 && row.size <= capacity) { "Table region exceeds cell budget" }
                capacity -= row.size.coerceAtLeast(1)
                require(capacity >= 0)
                out.add(row)
            }
            fun separate() {
                if (out.isNotEmpty()) append(emptyList())
            }
            fun text(line: Line) = line.runs.joinToString("") { it.text }.trim()
            var cursor = 0
            fun ordinary(until: Float) {
                val group = mutableListOf<MutableList<SpatialCell>>()
                fun publish() {
                    if (group.isEmpty()) return
                    require(group.size.toLong() * group.maxOf { it.size } <= capacity) {
                        "Spreadsheet region exceeds cell budget"
                    }
                    group.forEach { it.sortBy(SpatialCell::left) }
                    separate()
                    PdfSpreadsheetRows.align(group).forEach(::append)
                    group.clear()
                }
                var previous: Line? = null
                var baseline = 0f
                while (cursor < loose.size && loose[cursor].baseline < until) {
                    if (cursor % 128 == 0) checkActive()
                    val line = loose[cursor++]
                    val prior = previous
                    if (prior != null && line.baseline - prior.baseline > maxOf(32f, prior.points * 3f)) publish()
                    if (group.isEmpty() || abs(line.baseline - baseline) > minOf(3f, line.points * .3f)) {
                        group.add(mutableListOf())
                        baseline = line.baseline
                    }
                    group.last().add(SpatialCell(text(line), line.left, line.right))
                    previous = line
                }
                publish()
            }
            for (table in tables) {
                checkActive()
                val frame = table.frame
                val top = frame?.y?.first() ?: table.rows.first().flatten().minOf { it.baseline }
                ordinary(top)
                separate()
                val offset = out.size
                for ((r, row) in table.rows.withIndex()) {
                    append(row.map { cell -> cell.joinToString(" ", transform = ::text) })
                    if (frame == null) continue
                    for ((c, cell) in frame.cells[r].withIndex()) {
                        if (cell.row != r || cell.column != c || (cell.width == 1 && cell.height == 1)) continue
                        require(r + cell.height <= table.rows.size && c + cell.width <= row.size)
                        spans.add(SheetSpan(offset + r, c, offset + r + cell.height - 1, c + cell.width - 1))
                    }
                }
            }
            ordinary(Float.POSITIVE_INFINITY)
            return OfficeSheet(out, spans)
        }
    }
}
