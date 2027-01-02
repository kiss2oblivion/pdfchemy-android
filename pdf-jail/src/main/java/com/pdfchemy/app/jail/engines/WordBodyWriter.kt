package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfOfficeText.Page
import com.pdfchemy.app.jail.engines.PdfOfficeText.Paragraph
import java.io.Writer
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** Writes native WordprocessingML in reading order. All layout distances enter in PDF points. */
internal class WordBodyWriter(
    private val writer: Writer,
    private val relationshipIds: Map<String, String>,
    private val escape: (String) -> String,
    private val numbering: WordNumbering?
) {
    private var drawingId = 0
    private var count = 0
    private var headings = emptyList<Int>()

    private var fontScale = 1f

    fun write(content: List<OfficePageContent>, running: WordRunningText, checkActive: () -> Unit): Int {
        val pages = content.map { running.body(it.text) }
        val bodySize = PdfOfficeText.bodySize(pages)
        headings = pages.asSequence().flatMap { it.lines.asSequence() }
            .filter { it.size >= bodySize + 5 && it.characterCount <= 120 }
            .map { it.size }.distinct().sortedDescending().take(3).toList()
        for ((i, page) in pages.withIndex()) {
            checkActive()
            val item = content[i]
            check(item.index == i)
            val paper = Paper(page, item.geometry.unit, running)
            fontScale = paper.scale
            val (images, frames) = item.graphics
            val anchored = item.source == OfficePageContent.Source.DISPLAY ||
                images.isNotEmpty() && (item.graphics.vectorRegions.isNotEmpty() || needsAnchors(page, images))
            if (anchored) {
                // A one-point anchor paragraph keeps floating pictures on this page even above a table.
                writer.write("""<w:p><w:pPr><w:spacing w:after="0" w:line="20" w:lineRule="exact"/></w:pPr>""")
                for (image in images) picture(image, paper, anchored = true)
                writer.write("</w:p>")
            }
            val original = WordLayout.blocks(page, if (anchored) emptyList() else images, bodySize, frames)
            val blocks = numbering?.separate(original, bodySize) ?: original
            val listItems = numbering?.identify(blocks).orEmpty()
            // Preserve whitespace between blocks while allowing Word to reflow edited content.
            var cursor = (paper.topMargin + if (anchored) 20 else 0) / (20f * paper.scale)
            fun gap(top: Float, bottom: Float): Int {
                val space = ((top - cursor) * 20 * paper.scale).roundToInt()
                cursor = maxOf(cursor, bottom)
                return space.coerceIn(0, paper.contentHeight)
            }
            for ((j, block) in blocks.withIndex()) {
                val last = j == blocks.lastIndex
                val section = if (last && i < pages.lastIndex) paper.section() else ""
                fun separateTable(top: Float, bottom: Float) {
                    // Word merges adjacent w:tbl elements, even when their logical grids differ.
                    val before = gap(top, bottom)
                    val previous = blocks.getOrNull(j - 1)
                    if (before > 0 || previous is WordLayout.Grid || previous is WordLayout.Columns) {
                        emptyParagraph("", before.coerceAtLeast(20))
                    }
                }
                when (block) {
                    is WordLayout.Text -> with(block.paragraph) {
                        paragraph(this, paper, section, gap(top, bottom), item = listItems[j])
                    }
                    is WordLayout.Drawing -> with(block.image.bounds) {
                        drawing(block.image, paper, section, gap(top, bottom))
                    }
                    is WordLayout.Grid -> {
                        val rows = block.rows.map { row ->
                            row.map { cell -> PdfOfficeText.paragraphs(cell, bodySize).map { it.copy(heading = false) } }
                        }
                        val tops = block.frame?.y ?: rows.map { row -> row.flatten().minOf { it.top } }
                        val bottom = block.frame?.y?.last() ?: rows.last().flatten().maxOf { it.bottom }
                        separateTable(tops.first(), bottom)
                        table(rows, block.starts, paper, tops, block)
                        if (last) emptyParagraph(section)
                    }
                    is WordLayout.Columns -> {
                        val top = block.columns.minOf { it.first().top }
                        val bottom = block.columns.maxOf { it.last().bottom }
                        separateTable(top, bottom)
                        // A wider Word line can fit several PDF lines. Keep the original
                        // block height as a minimum so the following section stays in place.
                        table(listOf(block.columns), block.starts, paper, listOf(top, bottom))
                        if (last) emptyParagraph(section)
                    }
                }
            }
            if (blocks.isEmpty()) emptyParagraph(if (i < pages.lastIndex) paper.section() else "")
            if (i == pages.lastIndex) writer.write(paper.section())
        }
        return count
    }

    fun writeRunningText(part: WordRunningText.Part, source: OfficePageContent, running: WordRunningText) {
        val paper = Paper(source.text, source.geometry.unit, running)
        fontScale = paper.scale
        val line = part.line
        val p = Paragraph(line.runs, false, line.left, sourceLines = listOf(line))
        writer.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""")
        writer.write("""<w:${part.tag} xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">""")
        paragraph(p, paper, pageNumbers = part.pageNumbers)
        writer.write("</w:${part.tag}>")
    }

    private fun emptyParagraph(section: String, height: Int = 20) {
        writer.write("""<w:p><w:pPr><w:spacing w:after="0" w:line="$height" w:lineRule="exact"/>$section</w:pPr></w:p>""")
    }

    // PDFBox supplies text in logical order. Direction controls Word layout only.
    private fun firstStrongRtl(text: String): Boolean? {
        var offset = 0
        while (offset < text.length) {
            val cp = text.codePointAt(offset)
            when (Character.getDirectionality(cp)) {
                Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
                Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            }
            offset += Character.charCount(cp)
        }
        return null
    }

    private fun paragraph(
        p: Paragraph,
        paper: Paper?,
        section: String = "",
        before: Int = 0,
        rightIndent: Int? = null,
        centered: Boolean = false,
        leftIndent: Int = 0,
        item: WordNumbering.Item? = null,
        pageNumbers: Boolean = false
    ) {
        count++
        val runs = if (pageNumbers) {
            val label = p.runs.single()
            listOf("Page ", "1", " of ", label.text.substringAfterLast(' ')).map { label.copy(text = it) }
        } else item?.body ?: p.runs
        val rtl = runs.firstNotNullOfOrNull { firstStrongRtl(it.text) } == true
        writer.write("<w:p><w:pPr>")
        if (p.heading) {
            val size = p.runs.maxOf { it.style.size }
            val level = (headings.indexOf(size).takeIf { it >= 0 }?.plus(1) ?: 3)
            writer.write("""<w:pStyle w:val="Heading$level"/>""")
        }
        if (item != null) writer.write("""<w:numPr><w:ilvl w:val="0"/><w:numId w:val="${item.id}"/></w:numPr>""")
        if (rtl) writer.write("<w:bidi/>")
        writer.write("""<w:spacing w:before="$before" w:after="0"/>""")
        val indent = paper?.indent(p.left) ?: leftIndent
        if (rtl && paper != null) {
            val right = p.sourceLines.maxOfOrNull { it.right } ?: p.left
            val offset = (paper.contentWidth - paper.indent(right)).coerceAtLeast(0)
            // In a bidi paragraph the logical start is the physical right edge.
            writer.write("""<w:ind w:start="$offset"/>""")
        } else if (indent > 0) writer.write("""<w:ind w:left="$indent"/>""")
        if (centered) {
            writer.write("""<w:jc w:val="center"/>""")
        } else if (rightIndent != null) {
            writer.write("""<w:ind w:right="$rightIndent"/><w:jc w:val="right"/>""")
        } else if (rtl) {
            writer.write("""<w:jc w:val="start"/>""")
        }
        writer.write("$section</w:pPr>")
        for ((index, run) in runs.withIndex()) {
            // Fixed Word pagination fields only. Never interpret PDF text as a field instruction.
            val field = when {
                pageNumbers && index == 1 -> "PAGE"
                pageNumbers && index == 3 -> "NUMPAGES"
                else -> null
            }
            if (field != null) writer.write("""<w:fldSimple w:instr="$field">""")
            val style = run.style
            writer.write("<w:r><w:rPr>")
            style.family?.let {
                val family = escape(it)
                writer.write("""<w:rFonts w:ascii="$family" w:hAnsi="$family" w:eastAsia="$family" w:cs="$family"/>""")
            }
            val rtlRun = firstStrongRtl(run.text) == true
            if (style.bold) writer.write(if (rtlRun) "<w:b/><w:bCs/>" else "<w:b/>")
            if (style.italic) writer.write(if (rtlRun) "<w:i/><w:iCs/>" else "<w:i/>")
            style.color?.let { color ->
                val hex = (color and 0xffffff).toString(16).padStart(6, '0')
                writer.write("""<w:color w:val="$hex"/>""")
            }
            if (style.widthPercent != 100) writer.write("""<w:w w:val="${style.widthPercent}"/>""")
            val halfPoints = (style.size * fontScale).roundToInt().coerceIn(2, 3276)
            writer.write("""<w:sz w:val="$halfPoints"/><w:szCs w:val="$halfPoints"/>""")
            if (rtlRun) writer.write("<w:rtl/>")
            writer.write("</w:rPr>")
            writer.write("""<w:t xml:space="preserve">${escape(run.text)}</w:t></w:r>""")
            if (field != null) writer.write("</w:fldSimple>")
        }
        writer.write("</w:p>")
    }

    private fun table(
        rows: List<List<List<Paragraph>>>,
        starts: List<Float>,
        paper: Paper,
        rowTops: List<Float>,
        grid: WordLayout.Grid? = null
    ) {
        val frame = grid?.frame
        val offset = paper.indent(starts.first())
        val end = frame?.x?.last()?.let { (it * paper.scale * 20).roundToInt() - paper.margin } ?: paper.contentWidth
        val width = end.coerceIn(offset + 1, paper.contentWidth) - offset
        val edges = starts.map { (paper.indent(it) - offset).coerceIn(0, width) } + width
        val widths = edges.zipWithNext { a, b -> (b - a).coerceAtLeast(1) }
        writer.write("""<w:tbl><w:tblPr><w:tblW w:w="$width" w:type="dxa"/><w:tblInd w:w="$offset" w:type="dxa"/>""")
        if (grid != null) {
            // Distinguish an explicit ruled grid from the light guides added to an inferred table.
            val thickness = if (frame == null) 4 else 8
            val color = if (frame == null) "B8B8B8" else "auto"
            writer.write("<w:tblBorders>")
            for (edge in listOf("top", "left", "bottom", "right", "insideH", "insideV")) {
                writer.write("""<w:$edge w:val="single" w:sz="$thickness" w:color="$color"/>""")
            }
            writer.write("</w:tblBorders>")
        }
        writer.write("""<w:tblLayout w:type="fixed"/></w:tblPr><w:tblGrid>""")
        widths.forEach { writer.write("""<w:gridCol w:w="$it"/>""") }
        writer.write("</w:tblGrid>")
        for ((r, row) in rows.withIndex()) {
            writer.write("<w:tr>")
            if (r < rowTops.lastIndex) {
                val height = ((rowTops[r + 1] - rowTops[r]) * paper.scale * 20).roundToInt()
                    .coerceIn(1, paper.contentHeight)
                writer.write("""<w:trPr><w:trHeight w:val="$height" w:hRule="atLeast"/></w:trPr>""")
            }
            row.forEachIndexed { index, content ->
                val cell = frame?.cells?.get(r)?.get(index)
                if (cell != null && cell.column != index) return@forEachIndexed
                val span = cell?.width ?: 1
                val cellWidth = (edges[index + span] - edges[index]).coerceAtLeast(1)
                writer.write("""<w:tc><w:tcPr><w:tcW w:w="$cellWidth" w:type="dxa"/>""")
                if (span > 1) writer.write("""<w:gridSpan w:val="$span"/>""")
                if (cell != null && cell.height > 1) {
                    val merge = if (cell.row == r) "restart" else "continue"
                    writer.write("""<w:vMerge w:val="$merge"/>""")
                }
                if (cell != null) writer.write("""<w:vAlign w:val="center"/>""")
                writer.write("</w:tcPr>")
                if (content.isEmpty()) writer.write("<w:p/>")
                val rightIndent = grid?.rightEdges?.getOrNull(index)?.let { right ->
                    (offset + edges[index + 1] - paper.indent(right)).coerceIn(0, widths[index] - 1)
                }
                if (frame != null && content.isNotEmpty()) {
                    val lines = grid.rows[r][index]
                    val left = lines.minOf { it.left } - frame.x[index]
                    val right = frame.x[index + span] - lines.maxOf { it.right }
                    // Wide merged headings are often optically centered within half an em
                    // or a few percent of the cell width, even when the two insets differ.
                    val tolerance = maxOf(3f, (frame.x[index + span] - frame.x[index]) * .075f)
                    val centered = kotlin.math.abs(left - right) <= tolerance && minOf(left, right) > tolerance
                    val alignRight = !centered && right < left && right < lines.first().points * 1.5f
                    val inset = ((if (alignRight) right else left) * paper.scale * 20).roundToInt()
                        .coerceIn(0, cellWidth - 1)
                    for (p in content) {
                        paragraph(p, null, centered = centered, rightIndent = if (alignRight) inset else null,
                            leftIndent = if (alignRight || centered) 0 else inset)
                    }
                } else {
                    content.forEachIndexed { i, p ->
                        // Word honors paragraph spacing for staggered starts even when it
                        // ignores a cell's top margin. Only offset the first paragraph.
                        val before = if (grid == null && i == 0) {
                            ((p.top - rowTops.first()) * paper.scale * 20).roundToInt()
                                .coerceIn(0, paper.contentHeight)
                        } else 0
                        paragraph(p, null, before = before, rightIndent = rightIndent)
                    }
                }
                writer.write("</w:tc>")
            }
            writer.write("</w:tr>")
        }
        writer.write("</w:tbl>")
    }

    private fun drawing(placement: WordDrawing, paper: Paper, section: String, before: Int) {
        val box = placement.bounds
        val width = (box.width() * inlineScale(box, paper) * 20).roundToInt()
        val left = minOf(paper.indent(box.left), (paper.contentWidth - width).coerceAtLeast(0))
        writer.write("""<w:p><w:pPr><w:spacing w:before="$before" w:after="0"/><w:ind w:left="$left"/>$section</w:pPr>""")
        picture(placement, paper, anchored = false)
        writer.write("</w:p>")
    }

    // Stacked inline drawings would move side-by-side pictures or their adjacent text onto new lines.
    private fun needsAnchors(page: Page, drawings: List<WordDrawing>): Boolean {
        if (drawings.isEmpty()) return false
        val images = drawings.sortedBy { it.bounds.top }
        if (images.zipWithNext().any { (a, b) -> a.bounds.bottom > b.bounds.top }) return true
        var index = 0
        for (line in page.lines.sortedBy { it.baseline - it.points }) {
            while (index < images.size && images[index].bounds.bottom <= line.baseline - line.points) index++
            if (index == images.size) break
            if (images[index].bounds.top < line.baseline + line.points * .25f) return true
        }
        return false
    }

    private fun inlineScale(box: android.graphics.RectF, paper: Paper) =
        minOf(paper.scale, paper.contentWidth / 20f / box.width(), paper.contentHeight / 20f / box.height())

    private fun picture(placement: WordDrawing, paper: Paper, anchored: Boolean) {
        count++
        val image = placement.media
        val box = placement.bounds
        val scale = if (anchored) paper.scale else inlineScale(box, paper)
        val width = (box.width() * scale * 12700).roundToLong().coerceAtLeast(1)
        val height = (box.height() * scale * 12700).roundToLong().coerceAtLeast(1)
        val id = ++drawingId
        val relationship = relationshipIds.getValue(image.name)
        writer.write("<w:r><w:drawing>")
        if (anchored) {
            val x = (box.left * scale * 12700).roundToLong()
            val y = (box.top * scale * 12700).roundToLong()
            writer.write("""<wp:anchor distT="0" distB="0" distL="0" distR="0" simplePos="0" relativeHeight="$id" behindDoc="1" locked="0" layoutInCell="1" allowOverlap="1">""")
            writer.write("""<wp:simplePos x="0" y="0"/><wp:positionH relativeFrom="page"><wp:posOffset>$x</wp:posOffset></wp:positionH>""")
            writer.write("""<wp:positionV relativeFrom="page"><wp:posOffset>$y</wp:posOffset></wp:positionV>""")
        } else {
            writer.write("""<wp:inline distT="0" distB="0" distL="0" distR="0">""")
        }
        writer.write("""<wp:extent cx="$width" cy="$height"/><wp:effectExtent l="0" t="0" r="0" b="0"/>""")
        if (anchored) writer.write("<wp:wrapNone/>")
        writer.write("""<wp:docPr id="$id" name="PDF image $id"/><wp:cNvGraphicFramePr><a:graphicFrameLocks noChangeAspect="1"/></wp:cNvGraphicFramePr><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="0" name="${escape(image.name)}"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="$relationship"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$width" cy="$height"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic>""")
        writer.write(if (anchored) "</wp:anchor>" else "</wp:inline>")
        writer.write("</w:drawing></w:r>")
    }

    private class Paper(page: Page, unit: Float, private val running: WordRunningText) {
        val scale = minOf(unit, 1584f / maxOf(page.width, page.height))
        private val width = (page.width * scale * 20).roundToInt().coerceIn(144, 31680)
        private val height = (page.height * scale * 20).roundToInt().coerceIn(144, 31680)
        val margin = minOf(720, minOf(width, height) / 6)
        val contentWidth = width - 2 * margin
        // Body text inside the nominal margin must still fit on this page.
        // Leave room for Word's line descent below a literal page label.
        val topMargin = page.lines.minOfOrNull { ((it.baseline - it.points) * 20 * scale).roundToInt() }
            ?.coerceIn(0, margin) ?: margin
        private val bottomMargin = page.lines.minOfOrNull {
            ((page.height - it.baseline - it.points) * 20 * scale).roundToInt()
        }?.coerceIn(0, margin) ?: margin
        val contentHeight = height - topMargin - bottomMargin
        fun indent(left: Float): Int = (left * 20 * scale - margin).roundToInt().coerceIn(0, contentWidth - 1)

        fun section(): String {
            val orientation = if (width > height) "landscape" else "portrait"
            val refs = running.parts.joinToString("") {
                """<w:${it.kind}Reference w:type="default" r:id="${it.id}"/>"""
            }
            return """<w:sectPr>$refs<w:type w:val="nextPage"/><w:pgSz w:w="$width" w:h="$height" w:orient="$orientation"/><w:pgMar w:top="$topMargin" w:right="$margin" w:bottom="$bottomMargin" w:left="$margin" w:header="${running.header?.distance ?: 0}" w:footer="${running.footer?.distance ?: 0}" w:gutter="0"/></w:sectPr>"""
        }
    }
}
