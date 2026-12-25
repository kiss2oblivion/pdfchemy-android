package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import java.util.IdentityHashMap
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlin.math.abs
import kotlin.math.roundToInt

internal object PdfOfficeText {
    data class Style(val size: Int, val bold: Boolean, val italic: Boolean)
    data class Run(val text: String, val style: Style)
    data class Line(val runs: List<Run>, val left: Float, val right: Float, val baseline: Float) {
        val characterCount = runs.sumOf { run -> run.text.length }
        val size = runs.maxOf { run -> run.style.size }
        val points = size / 2f
    }
    data class Page(val width: Float, val height: Float, val lines: List<Line>)
    data class Paragraph(val runs: List<Run>, val heading: Boolean)

    fun extract(document: PDDocument): List<Page> {
        require(document.numberOfPages in 1..SecurityLimits.MAX_OUTPUT_FILES) { "Office page count limit exceeded" }
        val stripper = LineStripper(document.numberOfPages).apply { sortByPosition = true }
        stripper.writeText(document, DiscardingWriter)
        return document.pages.mapIndexed { index, page ->
            val box = page.cropBox
            val sideways = Math.floorMod(page.rotation, 180) == 90
            val width = if (sideways) box.height else box.width
            val height = if (sideways) box.width else box.height
            Page(width, height, stripper.pages[index].orEmpty())
        }
    }

    fun bodySize(pages: List<Page>): Int {
        val frequencies = mutableMapOf<Int, Int>()
        for (page in pages) {
            for (line in page.lines) {
                for (run in line.runs) {
                    frequencies[run.style.size] = frequencies.getOrDefault(run.style.size, 0) + run.text.length
                }
            }
        }
        return frequencies.maxByOrNull { it.value }?.key ?: 22
    }

    fun paragraphs(page: Page, bodySize: Int): List<Paragraph> {
        val paragraphs = mutableListOf<Paragraph>()
        var previous: Line? = null
        var currentRuns = mutableListOf<Run>()
        var currentHeading = false
        for (line in page.lines) {
            val heading = line.size >= bodySize + 5 && line.characterCount <= 120
            val prior = previous
            val gap = prior?.let { line.baseline - it.baseline } ?: 0f
            val continues = prior != null && !heading && !currentHeading &&
                abs(prior.left - line.left) <= line.points * .6f &&
                abs(prior.points - line.points) <= 1f && gap > 0f && gap <= line.points * 1.45f
            if (continues) {
                currentRuns.add(Run(" ", currentRuns.last().style))
            } else {
                if (currentRuns.isNotEmpty()) paragraphs.add(Paragraph(currentRuns, currentHeading))
                currentRuns = mutableListOf()
                currentHeading = heading
            }
            currentRuns.addAll(line.runs)
            previous = line
        }
        if (currentRuns.isNotEmpty()) paragraphs.add(Paragraph(currentRuns, currentHeading))
        return paragraphs
    }

    private object DiscardingWriter : java.io.Writer() {
        override fun write(chars: CharArray, offset: Int, length: Int) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    private class LineStripper(pageCount: Int) : PDFTextStripper() {
        val pages = arrayOfNulls<List<Line>>(pageCount)
        private var lines = mutableListOf<Line>()
        private var remainingBytes = SecurityLimits.MAX_TEXT_BYTES
        private val stylesByFont = IdentityHashMap<PDFont, MutableMap<Int, Style>>()
        private val runs = mutableListOf<Run>()
        private val part = StringBuilder()
        private var style: Style? = null
        private var left = 0f
        private var right = 0f
        private var baseline = 0f

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            if (text.isEmpty() || textPositions.isEmpty()) return
            val first = textPositions.first()
            if (style == null) {
                left = first.xDirAdj
                baseline = first.yDirAdj
                right = left
            }
            for (position in textPositions) {
                if (position.dir != first.dir) continue
                right = maxOf(right, position.xDirAdj + position.widthDirAdj)
            }
            // Use PDFBox's normalized text as the source of truth for ligatures and bidi text.
            if (textPositions.joinToString("") { it.unicode } == text) {
                for (position in textPositions) add(position.unicode, position.style())
            } else {
                add(text, first.style())
            }
        }

        override fun writeWordSeparator() {
            style?.let { add(" ", it) }
        }

        override fun writeLineSeparator() = finishLine()

        override fun endPage(page: PDPage) {
            finishLine()
            pages[currentPageNo - 1] = lines
            lines = mutableListOf()
            stylesByFont.clear()
        }

        private fun add(text: String, newStyle: Style) {
            require(text.length <= remainingBytes) { "Office text limit exceeded" }
            remainingBytes -= if (text.length == 1 && text[0] < '\u0080') 1 else text.toByteArray(Charsets.UTF_8).size
            require(remainingBytes >= 0) { "Office text limit exceeded" }
            if (style != newStyle) {
                finishRun()
                style = newStyle
            }
            part.append(text)
        }

        private fun finishRun() {
            if (part.isNotEmpty()) runs.add(Run(part.toString(), checkNotNull(style)))
            part.clear()
        }

        private fun finishLine() {
            finishRun()
            if (runs.any { it.text.isNotBlank() }) lines.add(Line(runs.toList(), left, right, baseline))
            runs.clear()
            style = null
        }

        private fun TextPosition.style(): Style {
            val points = fontSizeInPt.takeIf { it.isFinite() && it > 0 } ?: 11f
            val size = (points * 2).coerceIn(2f, 3276f).roundToInt()
            return stylesByFont.getOrPut(font) { mutableMapOf() }.getOrPut(size) {
                val name = font.name.orEmpty().lowercase()
                Style(
                    size,
                    "bold" in name || "black" in name || "demi" in name,
                    "italic" in name || "oblique" in name
                )
            }
        }
    }
}
