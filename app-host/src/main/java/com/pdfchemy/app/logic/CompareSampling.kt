package com.pdfchemy.app.logic

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.ceil

/** Equality is scoped to the effective boxes, extracted text and sampled pixels. */
internal object CompareSampling {
    private const val POINT_TOLERANCE = 0.01
    const val FINGERPRINT_WIDTH = 96

    fun changed(a: CompareGeometry, b: CompareGeometry): Boolean {
        if (a.rotation != b.rotation || a.userUnit != b.userUnit) return true
        fun differs(x: Double, y: Double) = abs(x - y) * a.userUnit > POINT_TOLERANCE
        fun differsBox(x: CompareBox, y: CompareBox) =
            differs(x.left, y.left) || differs(x.bottom, y.bottom) ||
                differs(x.right, y.right) || differs(x.top, y.top)
        return differsBox(a.media, b.media) || differsBox(a.crop, b.crop)
    }

    private fun size(g: CompareGeometry): Pair<Double, Double> {
        val width = (g.crop.right - g.crop.left) * g.userUnit
        val height = (g.crop.top - g.crop.bottom) * g.userUnit
        return if (g.rotation % 180 == 0) width to height else height to width
    }

    // Target two samples per point, within the native renderer's own caps.
    fun targetWidth(g: CompareGeometry): Int = ceil(size(g).first * 2).toInt().coerceIn(1, 1440)

    fun sufficient(g: CompareGeometry, width: Int, height: Int): Boolean {
        val (w, h) = size(g)
        return width >= w && height >= h
    }

    // A repeated header can be the only searchable text on a stack of different scans.
    // Sample both sides of that ambiguity, including one-to-many matches. Unique text
    // and labels found on just one side need no extra isolated render.
    fun repeatedText(first: List<String>, second: List<String>): Set<String> {
        val left = first.groupingBy { it.trim() }.eachCount()
        val right = second.groupingBy { it.trim() }.eachCount()
        return left.keys.filterTo(mutableSetOf()) { label ->
            label.isNotEmpty() && label in right &&
                (left.getValue(label) > 1 || right.getValue(label) > 1)
        }
    }

    // Alignment only. The full comparison never relies on a thumbnail match.
    fun fingerprint(bitmap: Bitmap, check: () -> Unit): IntArray {
        require(bitmap.width <= FINGERPRINT_WIDTH)
        val grid = 32
        val row = IntArray(bitmap.width)
        val sums = IntArray(grid * grid * 4)
        for (y in 0 until bitmap.height) {
            check()
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            for (x in row.indices) {
                val index = ((y * grid / bitmap.height) * grid + x * grid / row.size) * 4
                val pixel = row[x]
                sums[index] += (pixel ushr 16) and 255
                sums[index + 1] += (pixel ushr 8) and 255
                sums[index + 2] += pixel and 255
                sums[index + 3]++
            }
        }
        return IntArray(grid * grid) { cell ->
            val start = cell * 4
            val n = sums[start + 3].coerceAtLeast(1)
            ((sums[start] / n) shl 16) or ((sums[start + 1] / n) shl 8) or (sums[start + 2] / n)
        }
    }
}
