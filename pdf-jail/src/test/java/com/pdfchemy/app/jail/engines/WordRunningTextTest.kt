package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfOfficeText.Line
import com.pdfchemy.app.jail.engines.PdfOfficeText.Page
import com.pdfchemy.app.jail.engines.PdfOfficeText.Run
import com.pdfchemy.app.jail.engines.PdfOfficeText.Style
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test

class WordRunningTextTest {
    private fun line(text: String, y: Float, x: Float = 50f) =
        Line(listOf(Run(text, Style(20, false, false))), x, x + 120f, y)

    private fun report(footer: (Int) -> String = { "Page $it of 3" }) = List(3) { index ->
        val lines = listOf(line("Report", 24f), line("Record $index", 96f), line(footer(index + 1), 768f))
        OfficePageContent(index, OfficePageGeometry(0f, 0f, 612f, 792f, 0, 1f),
            Page(612f, 792f, lines), WordGraphics(emptyList(), emptyList()), OfficePageContent.Source.NATIVE)
    }

    private fun detect(pages: List<OfficePageContent>) = WordRunningText.detect(pages) {}

    @Test fun onlyConfirmedMarginsLeaveBodyFlow() {
        val pages = report()
        val running = detect(pages)
        assertTrue(requireNotNull(running.footer).pageNumbers)
        assertFalse(requireNotNull(running.header).pageNumbers)
        for (page in pages) assertSame(page.text.lines[1], running.body(page.text).lines.single())
        assertFalse(requireNotNull(detect(report { "Restricted copy" }).footer).pageNumbers)
    }

    @Test fun discontinuousOrPaddedCountersRemainLiteral() {
        for (values in listOf(
            listOf("Page 1 of 3", "Page 3 of 3", "Page 2 of 3"),
            listOf("Page 1 of 4", "Page 2 of 4", "Page 3 of 4"),
            listOf("Page 01 of 03", "Page 02 of 03", "Page 03 of 03")
        )) {
            val pages = report { values[it - 1] }
            val running = detect(pages)
            assertNull(running.footer)
            for (page in pages) assertSame(page.text.lines.last(), running.body(page.text).lines.last())
        }
    }

    @Test fun shortMixedOrRotatedDocumentsDoNotAcquireRepeatingParts() {
        val pages = report()
        assertTrue(detect(pages.take(2)).parts.isEmpty())
        val first = pages.first()
        for (changed in listOf(
            first.copy(source = OfficePageContent.Source.OCR),
            first.copy(geometry = first.geometry.copy(cropLeft = 10f))
        )) assertTrue(detect(listOf(changed) + pages.drop(1)).parts.isEmpty())
        assertTrue(detect(pages.map { it.copy(geometry = it.geometry.copy(rotation = 180)) }).parts.isEmpty())
    }

    @Test fun secondColumnAndNearbyTableDisqualifyTheWholeMargin() {
        val pages = report()
        val first = pages.first()
        val frame = WordFrame(listOf(50f, 150f), listOf(740f, 780f), emptyList())
        val crowded = first.copy(
            text = first.text.copy(lines = first.text.lines + line("Code", 24f, 350f)),
            graphics = WordGraphics(emptyList(), listOf(frame))
        )
        val running = detect(listOf(crowded) + pages.drop(1))
        assertTrue(running.parts.isEmpty())
        assertSame(first.text, running.body(first.text))
    }

    @Test fun cancellationInterruptsDetection() {
        var calls = 0
        assertThrows(CancellationException::class.java) {
            WordRunningText.detect(report()) { if (++calls == 2) throw CancellationException() }
        }
        assertEquals(2, calls)
    }
}
