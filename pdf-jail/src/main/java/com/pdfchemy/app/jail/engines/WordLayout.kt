package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfOfficeText.Line
import com.pdfchemy.app.jail.engines.PdfOfficeText.Page
import com.pdfchemy.app.jail.engines.PdfOfficeText.Paragraph
import kotlin.math.abs

/** Logical blocks in reading order. Never guess a grid from just one wide line. */
internal object WordLayout {
    sealed interface Block
    data class Text(val paragraph: Paragraph) : Block
    data class Drawing(val image: WordDrawing) : Block
    data class Grid(
        val rows: List<List<List<Line>>>,
        val starts: List<Float>,
        val rightEdges: List<Float?>,
        val frame: WordFrame? = null
    ) : Block
    data class Columns(val columns: List<List<Paragraph>>, val starts: List<Float>) : Block

    private data class Row(val baseline: Float, val cells: MutableList<Line>) {
        val points get() = cells.maxOf { it.points }
    }

    fun blocks(page: Page, drawings: List<WordDrawing>, bodySize: Int, frames: List<WordFrame>): List<Block> {
        if (frames.isEmpty()) return flow(page.lines, drawings, page.width, bodySize)
        val lines = page.lines.sortedBy { it.baseline }
        val images = drawings.sortedBy { it.bounds.top }
        val result = mutableListOf<Block>()
        var firstLine = 0
        var firstImage = 0
        fun flush(endLine: Int, endImage: Int) {
            result.addAll(flow(lines.subList(firstLine, endLine), images.subList(firstImage, endImage), page.width, bodySize))
            firstLine = endLine
            firstImage = endImage
        }
        var end = 0
        var picture = 0
        for (frame in frames) {
            val top = frame.y.first()
            val bottom = frame.y.last()
            while (end < lines.size && lines[end].baseline < top) end++
            val start = end
            while (end < lines.size && lines[end].baseline < bottom) end++
            while (picture < images.size && images[picture].bounds.top < top) picture++
            if (end - start < 2 || picture < images.size && images[picture].bounds.top < bottom) continue
            val grid = ruledGrid(frame, lines.subList(start, end)) ?: continue
            flush(start, picture)
            result.add(grid)
            firstLine = end
        }
        flush(lines.size, images.size)
        return result
    }

    private fun ruledGrid(frame: WordFrame, lines: List<Line>): Grid? {
        val content = frame.cells.map { row -> row.map { mutableListOf<Line>() } }
        var first: WordCell? = null
        var multipleRows = false
        var multipleColumns = false
        for (line in lines) {
            val row = frame.y.indexOfLast { it <= line.baseline }
            val col = frame.x.indexOfLast { it <= line.left + 1f }
            val cell = frame.cells.getOrNull(row)?.getOrNull(col) ?: return null
            if (line.right > frame.x[cell.column + cell.width] + 1f) return null
            content[cell.row][cell.column].add(line)
            if (first == null) first = cell
            if (first.row != cell.row) multipleRows = true
            if (first.column != cell.column) multipleColumns = true
        }
        if (!multipleRows || !multipleColumns) return null
        return Grid(content, frame.x.dropLast(1), emptyList(), frame)
    }

    private fun flow(lines: List<Line>, drawings: List<WordDrawing>, width: Float, bodySize: Int): List<Block> {
        val rows = mutableListOf<Row>()
        for (line in lines.sortedBy { it.baseline }) {
            val row = rows.lastOrNull()
            if (row == null || abs(row.baseline - line.baseline) > minOf(3f, line.points * .3f)) {
                rows.add(Row(line.baseline, mutableListOf(line)))
            } else row.cells.add(line)
        }
        rows.forEach { it.cells.sortBy(Line::left) }
        val blocks = mutableListOf<Block>()
        val pending = mutableListOf<Line>()
        fun flush() {
            if (pending.isNotEmpty()) {
                PdfOfficeText.paragraphs(pending, bodySize).mapTo(blocks, ::Text)
                pending.clear()
            }
        }
        val images = drawings.sortedWith(compareBy({ it.bounds.top }, { it.bounds.left }))
        var picture = 0
        var i = 0
        while (i < rows.size) {
            val row = rows[i]
            while (picture < images.size && images[picture].bounds.top <= row.baseline) {
                flush()
                blocks.add(Drawing(images[picture++]))
            }
            val until = images.getOrNull(picture)?.bounds?.top ?: Float.POSITIVE_INFINITY
            val prose = proseRegion(rows, i, until, width, bodySize)
            if (prose != null) {
                flush()
                blocks.add(prose.first)
                i = prose.second
                continue
            }
            val group = alignedRegion(rows, i, until)
            if (group == null) {
                pending.addAll(row.cells)
                i++
            } else {
                flush()
                val starts = row.cells.map(Line::left)
                if (isProse(group)) {
                    // A borderless row keeps the columns side by side in Word while preserving
                    // the natural top-to-bottom reading order within each editable cell.
                    blocks.add(Columns(starts.indices.map { col ->
                        PdfOfficeText.paragraphs(group.mapNotNull { it[col] }, bodySize)
                    }, starts))
                } else {
                    blocks.add(grid(group))
                }
                i += group.size
            }
        }
        flush()
        while (picture < images.size) blocks.add(Drawing(images[picture++]))
        return blocks
    }

    // A report may share only some baselines. Follow each repeated left edge
    // independently, stopping before artwork, spanning lines or another section.
    private fun proseRegion(rows: List<Row>, first: Int, until: Float, width: Float, bodySize: Int): Pair<Columns, Int>? {
        val a = rows[first]
        val b = rows.getOrNull(first + 1) ?: return null
        if (b.baseline >= until || b.baseline - a.baseline > a.points * 2f) return null
        val starts = when {
            a.cells.size in 2..3 -> a.cells.map(Line::left)
            a.cells.size != 1 -> return null
            b.cells.size in 2..3 -> b.cells.map(Line::left)
            b.cells.size == 1 -> listOf(a.cells.single().left, b.cells.single().left).sorted()
            else -> return null
        }
        if (starts.zipWithNext().any { (x, y) -> y - x < width * .25f }) return null
        val columns = starts.map { mutableListOf<Line>() }
        val slots = IntArray(starts.size)
        val tolerance = a.points
        var end = first
        scan@ while (end < rows.size) {
            val row = rows[end]
            if (row.baseline >= until || row.cells.size > starts.size || row.points > a.points * 1.3f) break
            if (row.cells.size == starts.size && row.cells.any(::numericCell)) break
            var last = -1
            for ((i, line) in row.cells.withIndex()) {
                val index = starts.indexOfFirst { abs(line.left - it) <= tolerance }
                if (index <= last || index < starts.lastIndex && line.right > starts[index + 1] - tolerance) break@scan
                val previous = columns[index].lastOrNull()
                if (previous != null && line.baseline - previous.baseline > line.points * 2f) break@scan
                slots[i] = index
                last = index
            }
            // Commit a whole row only after every fragment fits. Otherwise the
            // next block owns the entire row, including its first fragment.
            row.cells.forEachIndexed { i, line -> columns[slots[i]].add(line) }
            end++
            // Bound failed probes on long tables. A successful probe consumes
            // the region, so later rows are never scanned again as candidates.
            if (end - first == 6 && !proseColumns(columns)) return null
        }
        if (end - first < 6 && !proseColumns(columns)) return null
        return Columns(columns.map { PdfOfficeText.paragraphs(it, bodySize) }, starts) to end
    }

    private fun proseColumns(columns: List<List<Line>>) = columns.all { column ->
        column.size >= 2 && column.none(::numericCell) && column.count(::proseLine) * 2 >= column.size
    }

    private fun numericCell(line: Line): Boolean =
        line.runs.any { it.text.any(Char::isDigit) } && line.runs.none { it.text.any(Char::isLetter) }

    private fun proseLine(line: Line): Boolean =
        (line.characterCount >= 18 || line.runs.sumOf { it.text.count(Char::isWhitespace) } >= 3) &&
            line.runs.any { it.text.any(Char::isLetter) }

    // A numeric column often has a stable right edge and a varying left edge.
    // Keep at least one consistent edge per column throughout the region.
    private fun alignedRegion(rows: List<Row>, first: Int, until: Float): List<List<Line?>>? {
        val row = rows[first]
        val header = row.cells
        if (header.size !in 2..32 || first == rows.lastIndex) return null
        val tolerance = maxOf(6f, row.points * .75f)
        val left = BooleanArray(header.size) { true }
        val right = BooleanArray(header.size) { true }
        val minima = header.map(Line::left).toFloatArray()
        val maxima = header.map(Line::right).toFloatArray()
        val result = mutableListOf<List<Line?>>(header)
        var complete = 1
        var lastFull = 0
        var lastData = 0
        for (i in first + 1..rows.lastIndex) {
            val next = rows[i]
            if (next.baseline >= until || next.baseline - rows[i - 1].baseline > maxOf(24f, row.points * 2.4f)) break
            if (next.cells.size > header.size) break
            val cells = MutableList<Line?>(header.size) { null }
            var matches = true
            var previous = -1
            for (cell in next.cells) {
                val index = header.indices.firstOrNull { col ->
                    col > previous && (
                        left[col] && abs(header[col].left - cell.left) <= tolerance ||
                            right[col] && abs(header[col].right - cell.right) <= tolerance
                    )
                }
                if (index == null || index > 0 && cell.left < maxima[index - 1] ||
                    index < header.lastIndex && cell.right > minima[index + 1]) {
                    matches = false
                    break
                }
                cells[index] = cell
                previous = index
                minima[index] = minOf(minima[index], cell.left)
                maxima[index] = maxOf(maxima[index], cell.right)
                left[index] = left[index] && abs(header[index].left - cell.left) <= tolerance
                right[index] = right[index] && abs(header[index].right - cell.right) <= tolerance
            }
            if (!matches) break
            result.add(cells)
            if (next.cells.size == header.size) {
                complete++
                lastFull = result.lastIndex
            }
            if (next.cells.size >= 2) lastData = result.lastIndex
            if (result.lastIndex - lastFull > 2) break
        }
        if (complete < 2) return null
        // Retain a sparse total row, but leave a following single-line footer outside.
        return result.subList(0, lastData + 1)
    }

    private fun grid(rows: List<List<Line?>>): Grid {
        val columns = rows.first().indices
        val rightEdges = columns.map { col ->
            val values = rows.mapNotNull { it[col] }
            val leftSpread = values.maxOf { it.left } - values.minOf { it.left }
            val rightSpread = values.maxOf { it.right } - values.minOf { it.right }
            values.maxOf { it.right }.takeIf { rightSpread <= 3f && leftSpread > rightSpread + 2f }
        }
        val starts = columns.map { col ->
            val left = rows.minOf { it[col]?.left ?: Float.MAX_VALUE }
            // Leave room for variable-length numbers between the two adjacent columns.
            if (col > 0 && rightEdges[col] != null) {
                (rows.maxOf { it[col - 1]?.right ?: 0f } + left) / 2f
            } else left
        }
        val logical = mutableListOf<List<MutableList<Line>>>()
        for ((i, row) in rows.withIndex()) {
            val col = row.indexOfFirst { it != null }
            val line = checkNotNull(row[col])
            val preceding = logical.lastOrNull()?.get(col)
            val previous = preceding?.lastOrNull()
            // Wrapped descriptions sit closer to their own row than the next item.
            if (i >= 2 && i < rows.lastIndex && row.count { it != null } == 1 && rightEdges[col] == null &&
                previous != null && line.baseline - previous.baseline <= line.points * 1.45f &&
                abs(previous.left - line.left) <= line.points * .6f &&
                abs(previous.points - line.points) <= 1f &&
                rows[i + 1].filterNotNull().minOf { it.baseline } - line.baseline > line.points * 1.45f) {
                preceding.add(line)
            } else {
                logical.add(row.map { listOfNotNull(it).toMutableList() })
            }
        }
        return Grid(logical, starts, rightEdges)
    }

    private fun isProse(rows: List<List<Line?>>): Boolean {
        if (rows.first().size > 3) return false
        // Long descriptions alone must not separate values from their labels.
        return proseColumns(rows.first().indices.map { col -> rows.mapNotNull { it[col] } })
    }
}
