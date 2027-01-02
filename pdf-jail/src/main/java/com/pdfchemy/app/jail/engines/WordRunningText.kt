package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.jail.engines.PdfOfficeText.Line
import com.pdfchemy.app.jail.engines.PdfOfficeText.Page
import kotlin.math.abs
import kotlin.math.roundToInt

/** A single repeated line in a clear page margin. Keep uncertain lines in the body. */
internal class WordRunningText private constructor(
    val header: Part?,
    val footer: Part?
) {
    class Part(val line: Line, val top: Boolean, val distance: Int, val pageNumbers: Boolean) {
        val kind = if (top) "header" else "footer"
        val tag = if (top) "hdr" else "ftr"
        val id = if (top) "rIdHeader" else "rIdFooter"
        val path = "${kind}1.xml"
    }

    val parts = listOfNotNull(header, footer)

    fun body(page: Page): Page {
        if (parts.isEmpty()) return page
        val top = if (header != null) page.lines.minBy(Line::baseline) else null
        val bottom = if (footer != null) page.lines.maxBy(Line::baseline) else null
        return page.copy(lines = page.lines.filterNot { it === top || it === bottom })
    }

    companion object {
        fun detect(content: List<OfficePageContent>, checkActive: () -> Unit): WordRunningText {
            val geometry = content.first().geometry
            if (content.size < 3 || geometry.rotation != 0 || content.any {
                    it.source != OfficePageContent.Source.NATIVE || it.geometry != geometry || it.text.lines.size < 3
                }) return WordRunningText(null, null)
            val scale = minOf(geometry.unit, 1584f / maxOf(geometry.width, geometry.height))
            if (minOf(geometry.width, geometry.height) * scale < 216f) return WordRunningText(null, null)

            fun match(top: Boolean): Part? {
                var first: Line? = null
                var numbering = !top
                var identical = true
                for ((index, item) in content.withIndex()) {
                    checkActive()
                    val lines = item.text.lines
                    val line = if (top) lines.minBy(Line::baseline) else lines.maxBy(Line::baseline)
                    val distance = if (top) line.baseline else geometry.height - line.baseline
                    if (line.characterCount !in 1..120 || line.points * scale !in 6f..14f ||
                        distance * scale !in 14f..30f || line.left * scale < 36f ||
                        (geometry.width - line.right) * scale < 36f) return null
                    // Do not move a table row, a column fragment or a label paired with artwork.
                    fun clear(y: Float) = (if (top) y else geometry.height - y) * scale >= 48f
                    if (lines.any { it !== line && !clear(if (top) it.baseline - it.points else it.baseline) } ||
                        item.graphics.frames.any { !clear(if (top) it.y.first() else it.y.last()) } ||
                        item.graphics.images.any { !clear(if (top) it.bounds.top else it.bounds.bottom) } ||
                        item.graphics.vectorRegions.any { !clear(if (top) it.top else it.bottom) }) return null
                    val ref = first ?: line.also { first = it }
                    if (abs(line.left - ref.left) * scale > .5f ||
                        abs(line.baseline - ref.baseline) * scale > .5f) return null
                    identical = identical && line.runs == ref.runs
                    val run = line.runs.singleOrNull()
                    numbering = numbering && run != null && run.style == ref.runs.singleOrNull()?.style &&
                        run.text == "Page ${index + 1} of ${content.size}"
                    if (!identical && !numbering) return null
                }
                val line = first ?: return null
                val offset = if (top) line.baseline - line.points else geometry.height - line.baseline - line.points * .25f
                return Part(line, top, (offset * scale * 20).roundToInt().coerceAtLeast(0), numbering)
            }
            return WordRunningText(match(true), match(false))
        }
    }
}
