package com.pdfchemy.app.jail.engines

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlin.math.abs

internal data class PdfPositionedLine(
    val text: String,
    val fontSize: Float,
    val bold: Boolean
)

/** Position-aware line extraction shared by editable conversion outputs. */
internal object PdfPositionedTextExtractor {
    private data class Glyph(
        val text: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val fontSize: Float,
        val bold: Boolean
    )

    fun extractPage(document: PDDocument, pageIndex: Int): List<PdfPositionedLine> {
        require(pageIndex in 0 until document.numberOfPages) { "Invalid PDF page index" }
        val glyphs = mutableListOf<Glyph>()
        val stripper = object : PDFTextStripper() {
            override fun processTextPosition(text: TextPosition) {
                val value = text.unicode
                if (!value.isNullOrEmpty()) {
                    val fontSize = text.fontSizeInPt.takeIf { it.isFinite() && it > 0f }
                        ?: text.heightDir.takeIf { it.isFinite() && it > 0f } ?: 11f
                    glyphs.add(Glyph(
                        value,
                        text.xDirAdj,
                        text.yDirAdj,
                        text.widthDirAdj,
                        text.heightDir,
                        fontSize,
                        text.font?.name?.contains("bold", ignoreCase = true) == true
                    ))
                }
                super.processTextPosition(text)
            }
        }
        stripper.startPage = pageIndex + 1
        stripper.endPage = pageIndex + 1
        stripper.writeText(document, java.io.StringWriter())

        val lines = mutableListOf<MutableList<Glyph>>()
        for (glyph in glyphs.sortedWith(compareBy({ it.y }, { it.x }))) {
            val line = lines.lastOrNull()
            val referenceY = line?.firstOrNull()?.y
            if (line == null || referenceY == null || abs(glyph.y - referenceY) > maxOf(2f, glyph.height * 0.45f)) {
                lines.add(mutableListOf(glyph))
            } else {
                line.add(glyph)
            }
        }
        return lines.mapNotNull { line ->
            val sorted = line.sortedBy { it.x }
            val text = StringBuilder()
            var previous: Glyph? = null
            for (glyph in sorted) {
                val prior = previous
                if (prior != null && !text.endsWith(' ') && !glyph.text.startsWith(' ') &&
                    glyph.x - (prior.x + prior.width) > maxOf(1f, prior.fontSize * 0.16f)
                ) text.append(' ')
                text.append(glyph.text)
                previous = glyph
            }
            val value = text.toString().replace(Regex("\\s+"), " ").trim()
            if (value.isEmpty()) return@mapNotNull null
            val nonBlank = sorted.filter { it.text.isNotBlank() }
            PdfPositionedLine(
                value,
                nonBlank.maxOfOrNull { it.fontSize } ?: 11f,
                nonBlank.count { it.bold } * 2 >= nonBlank.size.coerceAtLeast(1)
            )
        }
    }
}
