package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfTableExtractorWorker.SpatialCell
import kotlin.math.abs

internal object PdfSpreadsheetRows {
    private const val MAX_COLUMNS = 256
    private const val COLUMN_TOLERANCE_POINTS = 12f
    const val MAX_DECIMAL_PLACES = 8
    private val decimal = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?")
    private val xmlEscapeToken = Regex("_[xX][0-9a-fA-F]{4}_")

    fun align(rows: List<List<SpatialCell>>): List<List<String>> {
        val columnCount = rows.maxOfOrNull { it.size } ?: return emptyList()
        require(columnCount <= MAX_COLUMNS) { "Excel column inference limit exceeded" }
        if (columnCount == 1) return readDelimitedRows(rows.map { it.single().text })

        // Full rows establish the common left and right edges of every column.
        // Right edges account for numeric columns aligned by the PDF producer.
        val references = rows.filter { it.size == columnCount }
        val bands = List(columnCount) { index ->
            references.map { row -> row[index] }.groupBy { cell ->
                (cell.left / COLUMN_TOLERANCE_POINTS).toInt() to (cell.right / COLUMN_TOLERANCE_POINTS).toInt()
            }.values.sortedByDescending { it.size }.take(8).map { it.first() }
        }
        return rows.map { row ->
            if (row.size == columnCount) return@map row.map(SpatialCell::text)
            val result = MutableList(columnCount) { "" }
            var next = 0
            for ((index, cell) in row.withIndex()) {
                val last = columnCount - (row.size - index)
                var best = next
                var distance = COLUMN_TOLERANCE_POINTS
                for (candidate in next..last) {
                    val delta = bands[candidate].minOf {
                        minOf(abs(cell.left - it.left), abs(cell.right - it.right))
                    }
                    if (delta < distance) {
                        best = candidate
                        distance = delta
                    }
                }
                result[best] = cell.text
                next = best + 1
            }
            result
        }
    }

    // A repeated comma-separated block can be a table even if the PDF has no positioned columns.
    private fun readDelimitedRows(rows: List<String>): List<List<String>> {
        val candidates = rows.map { line ->
            line.takeIf { '"' !in it }?.split(',')?.map(String::trim)?.takeIf { it.size >= 3 }
        }
        return rows.mapIndexed { index, line ->
            val cells = candidates[index]
            if (cells != null && (candidates.getOrNull(index - 1)?.size == cells.size ||
                    candidates.getOrNull(index + 1)?.size == cells.size)) cells
            else listOf(line)
        }
    }

    fun numberScale(value: String): Int? {
        // Keep leading-zero identifiers and numbers beyond Excel's precision as literal text.
        if (value.length > 17 || !decimal.matches(value) || value.count(Char::isDigit) > 15) return null
        val scale = value.substringAfter('.', "").length
        return scale.takeIf { scale <= MAX_DECIMAL_PLACES && !(value.startsWith('-') && value.toDouble() == 0.0) }
    }

    fun escapeLiteralCellText(value: String): String = xmlEscapeToken.replace(value) {
        "_x005F_" + it.value.drop(1)
    }
}
