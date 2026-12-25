package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import java.util.Collections
import java.util.IdentityHashMap
import java.util.TreeMap

internal object PdfPageLabelReader {
    private val pageLabelsName = COSName.getPDFName("PageLabels")
    private val numbersName = COSName.getPDFName("Nums")
    private val styleName = COSName.getPDFName("S")
    private val prefixName = COSName.getPDFName("P")
    private val startName = COSName.getPDFName("St")
    private val romanNumerals = listOf(
        1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC",
        50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I"
    )

    fun read(document: PDDocument, pageCount: Int): Map<Int, String> {
        if (pageCount !in 1..SecurityLimits.MAX_PAGE_COUNT) return emptyMap()
        val root = document.documentCatalog.cosObject.getDictionaryObject(pageLabelsName) as? COSDictionary
            ?: return emptyMap()
        val ranges = TreeMap<Int, COSDictionary>()
        val seen = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
        val pending = ArrayDeque<COSDictionary>()
        pending.add(root)
        var entriesLeft = SecurityLimits.MAX_PAGE_COUNT * 4
        while (pending.isNotEmpty() && entriesLeft > 0) {
            val node = pending.removeLast()
            if (!seen.add(node)) continue
            val numbers = node.getDictionaryObject(numbersName) as? COSArray
            if (numbers != null) {
                val pairs = minOf(numbers.size() / 2, entriesLeft)
                entriesLeft -= pairs
                for (i in 0 until pairs) {
                    val key = (numbers.getObject(2 * i) as? COSInteger)?.longValue() ?: continue
                    if (key !in 0L until pageCount.toLong()) continue
                    val range = numbers.getObject(2 * i + 1) as? COSDictionary ?: continue
                    ranges.putIfAbsent(key.toInt(), range)
                }
            }

            val kids = node.getDictionaryObject(COSName.KIDS) as? COSArray ?: continue
            val count = minOf(kids.size(), entriesLeft)
            entriesLeft -= count
            for (i in count - 1 downTo 0) {
                (kids.getObject(i) as? COSDictionary)?.let(pending::addLast)
            }
        }

        return buildMap {
            val starts = ranges.entries.toList()
            for ((rangeIndex, entry) in starts.withIndex()) {
                val (first, range) = entry
                val end = starts.getOrNull(rangeIndex + 1)?.key ?: pageCount
                val prefix = range.getString(prefixName).orEmpty().take(48).filterNot { it.isISOControl() }
                val style = range.getCOSName(styleName)?.name
                val start = range.getInt(startName, 1).coerceAtLeast(1).toLong()
                for (page in first until end) {
                    val suffix = number(start + (page - first), style) ?: continue
                    val label = (prefix + suffix).trim()
                    if (label.isNotEmpty() && label.length <= 64 && label != (page + 1).toString()) put(page, label)
                }
            }
        }
    }

    private fun number(value: Long, style: String?): String? = when (style) {
        null -> ""
        "D" -> value.toString()
        "R", "r" -> {
            if (value > 10000) null else {
                val roman = buildString {
                    var remaining = value.toInt()
                    for ((amount, symbol) in romanNumerals) {
                        repeat(remaining / amount) { append(symbol) }
                        remaining %= amount
                    }
                }
                if (style == "r") roman.lowercase() else roman
            }
        }
        "A", "a" -> {
            val repetitions = (value - 1) / 26 + 1
            if (repetitions > 64) null else {
                val base = if (style == "a") 'a' else 'A'
                (base + ((value - 1) % 26).toInt()).toString().repeat(repetitions.toInt())
            }
        }
        else -> null
    }
}
