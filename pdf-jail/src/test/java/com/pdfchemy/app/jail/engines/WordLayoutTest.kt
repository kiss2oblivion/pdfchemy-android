package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfOfficeText.Line
import com.pdfchemy.app.jail.engines.PdfOfficeText.Page
import com.pdfchemy.app.jail.engines.PdfOfficeText.Run
import com.pdfchemy.app.jail.engines.PdfOfficeText.Style
import org.junit.Assert.*
import org.junit.Test

class WordLayoutTest {
    private fun line(x: Int, y: Int, text: String = "Sample text for the report", width: Int = 140) =
        Line(listOf(Run(text, Style(24, false, false))), x.toFloat(), (x + width).toFloat(), y.toFloat())

    private fun blocks(lines: List<Line>) = WordLayout.blocks(
        Page(600f, 800f, lines), emptyList(), 24, emptyList()
    )

    @Test fun threeColumnsWithIndependentBaselinesAndATrailingLineKeepTheirSourceOrder() {
        val columns = listOf(
            listOf(line(30, 60), line(30, 74), line(30, 88), line(30, 102, "End.")),
            listOf(line(215, 60), line(215, 78), line(215, 96)),
            listOf(line(405, 60), line(405, 74))
        )
        val heading = line(30, 118, "Summary for the whole report", 420)
        val result = blocks(columns.flatten().reversed() + heading)
        assertEquals(2, result.size)
        val first = result.first() as WordLayout.Columns
        assertEquals(columns, first.columns.map { col -> col.flatMap { it.sourceLines } })
        assertSame(heading, (result.last() as WordLayout.Text).paragraph.sourceLines.single())
    }

    @Test fun partiallyMatchingRowIsNotConsumedOrCopiedIntoThePreviousBlock() {
        val lines = listOf(line(40, 60), line(320, 60), line(40, 75), line(320, 75),
            line(40, 91, "Reviewer"), line(450, 91, "Initials"))
        val result = blocks(lines)
        val first = result.first() as WordLayout.Columns
        assertEquals(listOf(2, 2), first.columns.map { col -> col.sumOf { it.sourceLines.size } })
        assertEquals(lines.takeLast(2), result.drop(1).flatMap { (it as WordLayout.Text).paragraph.sourceLines })
    }

    @Test fun longDescriptionsAndNumericIdentifiersStayRowMajor() {
        val lines = (1..50).flatMap { index ->
            listOf(line(40, index * 14), line(320, index * 14, index.toString().padStart(18, '0')))
        }
        val table = blocks(lines).single() as WordLayout.Grid
        assertEquals(50, table.rows.size)
        assertEquals(lines, table.rows.flatten().flatten())
    }
}
