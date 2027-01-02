package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfOfficeText.Paragraph
import com.pdfchemy.app.jail.engines.PdfOfficeText.Run
import com.pdfchemy.app.security.SecurityLimits
import java.io.Writer
import kotlin.math.abs

/** Infer a flat list only from a contiguous sequence of aligned, matching markers.
 * Keep leading zeros, decimal values, singletons and ambiguous markers literal. */
internal class WordNumbering {
    private data class Marker(val kind: Int, val start: Int, val length: Int)
    private val groups = mutableListOf<Marker>()
    data class Item(val id: Int, val body: List<Run>)

    companion object {
        private val prefix = Regex("""^(?:([1-9][0-9]{0,2})([.)])|(\u2022))[ \t]+(?=\S)""")

        private val literalId = Regex("""^0[0-9]{1,8}[.)][ \t]+""")

        private fun marker(runs: List<Run>): Marker? {
            val first = runs.firstOrNull()?.text?.firstOrNull() ?: return null
            if (first !in '1'..'9' && first != '\u2022') return null
            val sample = buildString {
                for (run in runs) {
                    append(run.text.take(16 - length))
                    if (length == 16) break
                }
            }
            val match = prefix.find(sample) ?: return null
            val kind = when (match.groupValues[2]) { "." -> 0; ")" -> 1; else -> 2 }
            return Marker(kind, match.groupValues[1].toIntOrNull() ?: 1, match.value.length)
        }

        fun possible(pages: List<OfficePageContent>) =
            pages.any { page -> page.text.lines.any { marker(it.runs) != null || literalId.containsMatchIn(it.runs.first().text) } }
    }

    /** Closely spaced items may have been joined by paragraph reflow. Use original
     * line breaks to recover each marker before deciding on list membership. */
    fun separate(blocks: List<WordLayout.Block>, bodySize: Int): List<WordLayout.Block> = buildList {
        for (block in blocks) {
            val lines = (block as? WordLayout.Text)?.paragraph?.sourceLines
            if (lines == null || lines.size < 2) {
                add(block)
                continue
            }
            var start = 0
            for (i in 1 until lines.size) {
                if (marker(lines[i].runs) == null && !literalId.containsMatchIn(lines[i].runs.first().text)) continue
                PdfOfficeText.paragraphs(lines.subList(start, i), bodySize).forEach { add(WordLayout.Text(it)) }
                start = i
            }
            if (start == 0) add(block)
            else PdfOfficeText.paragraphs(lines.subList(start, lines.size), bodySize).forEach { add(WordLayout.Text(it)) }
        }
    }

    private fun body(runs: List<Run>, length: Int): List<Run> {
        var skip = length
        return runs.mapNotNull { run ->
            if (skip == 0) run
            else if (skip >= run.text.length) {
                skip -= run.text.length
                null
            } else run.copy(text = run.text.drop(skip)).also { skip = 0 }
        }.also { require(it.isNotEmpty() && skip == 0) }
    }

    fun identify(blocks: List<WordLayout.Block>): Map<Int, Item> {
        fun paragraph(i: Int): Paragraph? = (blocks[i] as? WordLayout.Text)?.paragraph?.takeUnless { it.heading }
        val items = mutableMapOf<Int, Item>()
        var first = 0
        while (first < blocks.size && groups.size < SecurityLimits.MAX_REQUEST_ITEMS) {
            val base = paragraph(first)
            val label = base?.let { marker(it.runs) }
            if (base == null || label == null) {
                first++
                continue
            }
            val size = base.runs.first().style.size
            var previous: Paragraph = base
            var limit = first + 1
            while (limit < blocks.size) {
                val next = paragraph(limit) ?: break
                val current = marker(next.runs) ?: break
                if (current.kind != label.kind ||
                    (label.kind != 2 && current.start != label.start + limit - first) ||
                    abs(next.left - base.left) > 2f || next.runs.first().style.size != size ||
                    next.top <= previous.top || next.top - previous.bottom > size * .85f) break
                previous = next
                limit++
            }
            if (limit - first >= 2) {
                groups.add(label)
                for (i in first until limit) {
                    val runs = checkNotNull(paragraph(i)).runs
                    items[i] = Item(groups.size, body(runs, checkNotNull(marker(runs)).length))
                }
            }
            first = limit
        }
        return items
    }

    fun write(writer: Writer) {
        writer.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        writer.write("""<w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">""")
        for ((kind, text) in listOf("%1.", "%1)", "\u2022").withIndex()) {
            val format = if (kind == 2) "bullet" else "decimal"
            writer.write("""<w:abstractNum w:abstractNumId="$kind"><w:multiLevelType w:val="singleLevel"/>""")
            writer.write("""<w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="$format"/>""")
            writer.write("""<w:suff w:val="space"/><w:lvlText w:val="$text"/><w:lvlJc w:val="left"/>""")
            if (kind == 2) writer.write("""<w:rPr><w:rFonts w:ascii="Arial" w:hAnsi="Arial"/></w:rPr>""")
            writer.write("</w:lvl></w:abstractNum>")
        }
        for ((index, group) in groups.withIndex()) {
            writer.write("""<w:num w:numId="${index + 1}"><w:abstractNumId w:val="${group.kind}"/>""")
            writer.write("""<w:lvlOverride w:ilvl="0"><w:startOverride w:val="${group.start}"/></w:lvlOverride></w:num>""")
        }
        writer.write("</w:numbering>")
    }
}
