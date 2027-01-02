package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorN
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingColorSpace
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceRGBColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceGrayColor
import com.tom_roush.pdfbox.contentstream.operator.color.SetNonStrokingDeviceCMYKColor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import java.util.IdentityHashMap
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlin.math.abs
import kotlin.math.roundToInt

internal object PdfOfficeText {
    // Use the same eight-bit precision for visibility and editable run colors.
    fun channel8(value: Float): Int {
        require(value.isFinite()) { "Invalid PDF color component" }
        return (value.coerceIn(0f, 1f) * 255f).roundToInt()
    }

    data class Style(
        val size: Int,
        val bold: Boolean,
        val italic: Boolean,
        val family: String? = null,
        val color: Int? = null,
        val widthPercent: Int = 100
    )
    data class Run(val text: String, val style: Style)
    data class Line(val runs: List<Run>, val left: Float, val right: Float, val baseline: Float) {
        val characterCount = runs.sumOf { run -> run.text.length }
        val size = runs.maxOf { run -> run.style.size }
        val points = size / 2f
    }
    data class Page(val width: Float, val height: Float, val lines: List<Line>)
    data class Paragraph(
        val runs: List<Run>,
        val heading: Boolean,
        val left: Float,
        val top: Float = 0f,
        val bottom: Float = 0f,
        val sourceLines: List<Line> = emptyList()
    )

    fun extract(document: PDDocument, forWord: Boolean = false, captureInk: Boolean = false): List<Page> {
        require(document.numberOfPages in 1..SecurityLimits.MAX_OUTPUT_FILES) { "Office page count limit exceeded" }
        val stripper = LineStripper(document.numberOfPages, forWord, captureInk).apply { sortByPosition = true }
        stripper.writeText(document, DiscardingWriter)
        return document.pages.mapIndexed { index, page ->
            val geometry = OfficePageGeometry.read(page)
            Page(geometry.width, geometry.height, stripper.pages[index].orEmpty())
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

    fun paragraphs(lines: List<Line>, bodySize: Int): List<Paragraph> {
        val paragraphs = mutableListOf<Paragraph>()
        var previous: Line? = null
        var currentRuns = mutableListOf<Run>()
        var sourceLines = mutableListOf<Line>()
        var currentHeading = false
        var left = 0f
        var top = 0f
        fun publish() {
            val last = previous ?: return
            paragraphs.add(Paragraph(currentRuns, currentHeading, left, top, last.baseline + last.points * .25f, sourceLines))
        }
        for (line in lines) {
            val heading = line.size >= bodySize + 5 && line.characterCount <= 120
            val prior = previous
            val gap = prior?.let { line.baseline - it.baseline } ?: 0f
            val continues = prior != null && !heading && !currentHeading &&
                abs(prior.left - line.left) <= line.points * .6f &&
                abs(prior.points - line.points) <= 1f && gap > 0f && gap <= line.points * 1.45f
            if (continues) {
                currentRuns.add(Run(" ", currentRuns.last().style))
            } else {
                publish()
                left = line.left
                top = line.baseline - line.points
                currentRuns = mutableListOf()
                sourceLines = mutableListOf()
                currentHeading = heading
            }
            currentRuns.addAll(line.runs)
            sourceLines.add(line)
            previous = line
        }
        publish()
        return paragraphs
    }

    private val SUBSET = Regex("^[A-Z]{6}\\+")
    private val FACE = Regex("(?i)[ ,_-]*(?:bolditalic|boldoblique|bold|italic|oblique|regular|roman|medium|semibold)(?:mt)?$")

    private fun fontFamily(name: String): String? {
        // PDF base fonts and common PostScript names need their Word family names.
        val family = name.replace(FACE, "").trimEnd('-', ',', ' ')
        return when (family.lowercase()) {
            "times", "timesnewromanps", "timesnewromanpsmt", "timesnewroman" -> "Times New Roman"
            "helvetica", "arialmt", "arial", "liberationsans" -> "Arial"
            "courier", "couriernewpsmt", "couriernewps" -> "Courier New"
            "dejavusans" -> "DejaVu Sans"
            "dejavuserif" -> "DejaVu Serif"
            "dejavusansmono" -> "DejaVu Sans Mono"
            else -> family.takeIf { it.isNotBlank() && it.length <= 31 && it.all { c ->
                c.isLetterOrDigit() || c in " ._-"
            } }
        }
    }

    private object DiscardingWriter : java.io.Writer() {
        override fun write(chars: CharArray, offset: Int, length: Int) = Unit
        override fun flush() = Unit
        override fun close() = Unit
    }

    private class LineStripper(
        pageCount: Int, private val forWord: Boolean, captureInk: Boolean
    ) : PDFTextStripper() {
        // PDFTextStripper sorts after painting. Capture the fill on the original
        // position, before a form returns or a later operator changes the color.
        private val ink = if (captureInk) IdentityHashMap<TextPosition, Int>() else null

        init {
            if (captureInk) {
                addOperator(SetNonStrokingColorSpace())
                addOperator(SetNonStrokingColor())
                addOperator(SetNonStrokingColorN())
                addOperator(SetNonStrokingDeviceRGBColor())
                addOperator(SetNonStrokingDeviceGrayColor())
                addOperator(SetNonStrokingDeviceCMYKColor())
            }
        }

        override fun processTextPosition(text: TextPosition) {
            ink?.let { colors ->
                val color = graphicsState.nonStrokingColor
                val values = color.components
                fun component(i: Int) = channel8(values[i])
                val rgb = when (color.colorSpace.name) {
                    "DeviceRGB" -> (component(0) shl 16) or (component(1) shl 8) or component(2)
                    "DeviceGray" -> component(0) * 0x010101
                    else -> null
                }
                // Black is the common case and is already cached with the font.
                if (rgb != null && rgb != 0) {
                    require(colors.size < SecurityLimits.MAX_GRAPH_NODES) { "Too many colored glyphs" }
                    colors[text] = rgb
                }
            }
            super.processTextPosition(text)
        }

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
        private var pendingSpace = false

        override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
            if (text.isEmpty() || textPositions.isEmpty()) return
            val first = textPositions.first()
            // PDFBox can emit several columns on one baseline. Preserve gaps before merging words.
            if (forWord && style != null) {
                val gap = first.xDirAdj - right
                if (gap > maxOf(12f, first.fontSizeInPt * 1.25f, first.widthOfSpace * 3f)) {
                    finishLine()
                } else if (pendingSpace) {
                    add(" ", checkNotNull(style))
                }
            }
            pendingSpace = false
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
            if (forWord) pendingSpace = true else style?.let { add(" ", it) }
        }

        override fun writeLineSeparator() = finishLine()

        override fun endPage(page: PDPage) {
            finishLine()
            pages[currentPageNo - 1] = lines
            lines = mutableListOf()
            stylesByFont.clear()
            ink?.clear()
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
            if (runs.any { it.text.isNotBlank() }) {
                if (forWord) require(left.isFinite() && right.isFinite() && baseline.isFinite()) { "Invalid Word text position" }
                lines.add(Line(runs.toList(), left, right, baseline))
            }
            runs.clear()
            style = null
            pendingSpace = false
        }

        private fun TextPosition.style(): Style {
            val points = fontSizeInPt.takeIf { it.isFinite() && it > 0 } ?: 11f
            val size = (points * 2).coerceIn(2f, 3276f).roundToInt()
            val base = stylesByFont.getOrPut(font) { mutableMapOf() }.getOrPut(size) {
                val original = font.name.orEmpty().replace(SUBSET, "")
                val name = original.lowercase()
                Style(
                    size,
                    "bold" in name || "black" in name || "demi" in name,
                    "italic" in name || "oblique" in name,
                    if (forWord) fontFamily(original) else null,
                    color = if (ink != null) 0 else null
                )
            }
            return ink?.get(this)?.let { base.copy(color = it) } ?: base
        }
    }
}
