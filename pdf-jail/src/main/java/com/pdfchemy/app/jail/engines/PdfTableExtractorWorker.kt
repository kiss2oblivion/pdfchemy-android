package com.pdfchemy.app.jail.engines

import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import org.json.JSONObject
import com.pdfchemy.app.security.SecurityLimits
import com.pdfchemy.app.jail.capabilityInput as FileInputStream
import com.pdfchemy.app.jail.boundedFileOutput as FileOutputStream
import java.io.OutputStreamWriter

object PdfTableExtractorWorker {

    private data class SpatialWord(
        val text: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float
    )

    fun extractText(sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor?, paramsJson: String): String {
        val params = JSONObject(paramsJson)
        val safeMode = params.optBoolean("safeMode", true)
        val pageIndex = if (params.has("pageIndex") && !params.isNull("pageIndex")) params.getInt("pageIndex") else null

        var document: PDDocument? = null
        try {
            val inStream = runCatching {
                FileInputStream(sourceFd.fileDescriptor)
            }.getOrElse {
                ParcelFileDescriptor.AutoCloseInputStream(sourceFd.dup())
            }

            document = inStream.use {
                PDDocument.load(it, com.pdfchemy.app.jail.JailMemory.settings())
            }
            val (csv, rowCount) = extractFromDocument(document, pageIndex, safeMode)

            if (targetFd != null) {
                val outStream = runCatching {
                    FileOutputStream(targetFd.fileDescriptor)
                }.getOrElse {
                    ParcelFileDescriptor.AutoCloseOutputStream(targetFd.dup())
                }
                outStream.use { out ->
                    OutputStreamWriter(out, Charsets.UTF_8).use { writer ->
                        writer.write(csv)
                    }
                }
            }

            val result = JSONObject()
            result.put("success", true)
            result.put("empty", csv.isBlank())
            result.put("count", if (csv.isBlank()) 0 else rowCount)
            result.put("rowCount", rowCount)
            return result.toString()
        } finally {
            try { document?.close() } catch (e: Exception) {}
        }
    }

    fun sanitizeCell(cell: String, safeMode: Boolean): String {
        var finalCell = cell
        if (safeMode && finalCell.isNotEmpty()) {
            val trimmed = finalCell.trimStart(' ', '\t', '\r', '\n')
            val firstChar = finalCell[0]
            val isFormulaTrigger = firstChar == '=' || firstChar == '+' || firstChar == '-' || firstChar == '@' ||
                    firstChar == '\t' || firstChar == '\r' || firstChar == '\u0000' ||
                    (trimmed.isNotEmpty() && (trimmed[0] == '=' || trimmed[0] == '+' || trimmed[0] == '-' || trimmed[0] == '@'))
            if (isFormulaTrigger) {
                finalCell = "'$finalCell"
            }
        }
        return finalCell
    }

    /** Same positioned-word and column-gap analysis used by CSV extraction. */
    private fun extractFromDocument(doc: PDDocument, pageIndex: Int? = null, safeMode: Boolean = true): Pair<String, Int> {
        val totalPages = doc.numberOfPages
        if (pageIndex != null) {
            require(pageIndex in 0 until totalPages) {
                "Invalid pageIndex $pageIndex: document has $totalPages page(s) (valid range: 0..${totalPages - 1})"
            }
        }
        if (totalPages == 0) return Pair("", 0)

        val startPage = if (pageIndex != null) pageIndex + 1 else 1
        val endPage = if (pageIndex != null) pageIndex + 1 else totalPages

        val allRows = mutableListOf<List<String>>()

        for (p in startPage..endPage) {
            val pageRows = extractPageRows(doc, p)
            if (pageRows.isNotEmpty()) {
                allRows.addAll(pageRows)
            }
        }

        if (allRows.isEmpty()) return Pair("", 0)

        val sb = StringBuilder()
        for (row in allRows) {
            val rowStr = row.joinToString(",") { cell ->
                val finalCell = sanitizeCell(cell, safeMode)
                val escaped = finalCell.replace("\"", "\"\"")
                if (escaped.contains(",") || escaped.contains("\"") || escaped.contains("\n") || escaped.contains("\r")) {
                    "\"$escaped\""
                } else {
                    escaped
                }
            }
            sb.append(rowStr).append("\r\n")
        }

        return Pair(sb.toString(), allRows.size)
    }

    internal data class SpatialCell(val text: String, val left: Float, val right: Float)

    private fun extractPageRows(doc: PDDocument, pageNumber1Based: Int): List<List<String>> =
        extractPageCells(doc, pageNumber1Based).map { row -> row.map(SpatialCell::text) }

    internal fun extractPageCells(doc: PDDocument, pageNumber1Based: Int): List<List<SpatialCell>> {
        val allWords = mutableListOf<SpatialWord>()
        val currentWordChars = StringBuilder()
        var wordStartX = 0f
        var wordStartY = 0f
        var wordEndX = 0f
        var wordMaxHeight = 0f
        var inWord = false
        var extractedChars = 0

        fun flushWord() {
            if (inWord && currentWordChars.isNotEmpty()) {
                val str = currentWordChars.toString().trim()
                if (str.isNotEmpty()) {
                    allWords.add(
                        SpatialWord(
                            text = str,
                            x = wordStartX,
                            y = wordStartY,
                            width = (wordEndX - wordStartX).coerceAtLeast(1f),
                            height = wordMaxHeight
                        )
                    )
                }
                currentWordChars.setLength(0)
                inWord = false
            }
        }

        val stripper = object : PDFTextStripper() {
            override fun processTextPosition(text: TextPosition) {
                val str = text.unicode
                require(str.length <= SecurityLimits.MAX_TEXT_BYTES - extractedChars) { "Extracted table text exceeds the page limit" }
                extractedChars += str.length
                val isSpace = str.isBlank()

                if (isSpace) {
                    flushWord()
                } else {
                    val x = text.xDirAdj
                    val y = text.yDirAdj
                    val w = text.widthDirAdj
                    val h = text.heightDir

                    if (inWord) {
                        val gap = x - wordEndX
                        if (Math.abs(y - wordStartY) < 3.0f && gap >= -1.0f && gap <= (text.widthOfSpace * 1.5f).coerceAtLeast(3f)) {
                            currentWordChars.append(str)
                            wordEndX = x + w
                            wordMaxHeight = maxOf(wordMaxHeight, h)
                        } else {
                            flushWord()
                            currentWordChars.append(str)
                            wordStartX = x
                            wordStartY = y
                            wordEndX = x + w
                            wordMaxHeight = h
                            inWord = true
                        }
                    } else {
                        currentWordChars.append(str)
                        wordStartX = x
                        wordStartY = y
                        wordEndX = x + w
                        wordMaxHeight = h
                        inWord = true
                    }
                }
            }
        }
        stripper.startPage = pageNumber1Based
        stripper.endPage = pageNumber1Based
        stripper.writeText(doc, java.io.StringWriter())
        flushWord()

        if (allWords.isEmpty()) return emptyList()

        val lineThreshold = 3.5f
        val sortedByY = allWords.sortedWith(compareBy({ it.y }, { it.x }))

        val lines = mutableListOf<MutableList<SpatialWord>>()
        var currentLine = mutableListOf<SpatialWord>()
        var currentY = -1f

        for (item in sortedByY) {
            if (currentY < 0f || Math.abs(item.y - currentY) <= lineThreshold) {
                currentLine.add(item)
                if (currentY < 0f) currentY = item.y
            } else {
                if (currentLine.isNotEmpty()) {
                    currentLine.sortBy { it.x }
                    lines.add(currentLine)
                }
                currentLine = mutableListOf(item)
                currentY = item.y
            }
        }
        if (currentLine.isNotEmpty()) {
            currentLine.sortBy { it.x }
            lines.add(currentLine)
        }

        val columnGapThreshold = 14.0f
        val rows = mutableListOf<List<SpatialCell>>()

        for (line in lines) {
            val cells = mutableListOf<SpatialCell>()
            val text = StringBuilder()
            var left = line.first().x
            var right = left
            for (word in line) {
                if (text.isNotEmpty() && word.x - right > columnGapThreshold) {
                    cells.add(SpatialCell(text.toString().trim(), left, right))
                    text.clear()
                    left = word.x
                } else if (text.isNotEmpty() && word.x - right > 2.0f) {
                    text.append(" ")
                }
                text.append(word.text)
                right = word.x + word.width
            }
            if (text.isNotEmpty()) cells.add(SpatialCell(text.toString().trim(), left, right))
            if (cells.isNotEmpty()) rows.add(cells)
        }
        return rows
    }
}
