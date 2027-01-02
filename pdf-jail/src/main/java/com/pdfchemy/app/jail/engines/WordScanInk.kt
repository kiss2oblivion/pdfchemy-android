package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import com.pdfchemy.app.jail.engines.PdfOfficeText.Style
import com.pdfchemy.app.jail.ocr.OcrElement
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlin.math.abs
import kotlin.math.roundToInt

/** Estimate ink separately for each OCR word. Keep the rendered paper and non-text marks in place. */
internal class WordScanInk(private val bitmap: Bitmap) {
    private data class Sample(val rect: Rect, val paper: Int, val ink: Int, val coverage: Float)
    private val metrics = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 100f }
    private var pixels = IntArray(0)
    private val levels = IntArray(256)
    private val edge = IntArray(48)
    private var budget = 4L * bitmap.width * bitmap.height

    fun extract(words: List<OcrElement>, text: String, width: Float, height: Float): Style? {
        // Analyze the entire line before changing any pixels. If a word cannot be separated
        // reliably, the original line remains visible and the editable copy is omitted.
        val samples = words.map { sample(it) ?: return null }
        val representative = samples.maxBy { it.rect.width() }
        val bold = representative.coverage > .385f
        metrics.typeface = if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        val advance = metrics.measureText(text)
        if (!advance.isFinite() || advance <= 0f) return null
        // Match the observed width, constraining the result using the glyph height.
        val points = (100f * width / advance).coerceIn(height * .85f, height * 1.65f)
        val halfPoints = (points * 2).roundToInt().coerceIn(12, 144)
        // For basic Latin, Helvetica's advances approximate Word's Arial more closely
        // than the Android default face. Preserve the observed line width when substituting.
        val widthPercent = if (text.length <= 512 && text.all { it in ' '..'~' }) {
            val face = if (bold) PDType1Font.HELVETICA_BOLD else PDType1Font.HELVETICA
            val nominal = face.getStringWidth(text) * halfPoints / 2000f
            if (nominal > 0) (100f * width / nominal).roundToInt().coerceIn(75, 125) else 100
        } else 100
        for (sample in samples) removeInk(sample)
        return Style(halfPoints, bold, false, "Arial", representative.ink, widthPercent)
    }

    private fun sample(word: OcrElement): Sample? {
        val box = word.boundingBox ?: return null
        val rect = Rect()
        box.roundOut(rect)
        rect.inset(-2, -2)
        if (!rect.intersect(0, 0, bitmap.width, bitmap.height)) return null
        val w = rect.width()
        val h = rect.height()
        val count = w * h
        if (count > budget || count > 1_048_576 || w < 5 || h < 5) return null
        budget -= count
        if (pixels.size < count) pixels = IntArray(count)
        bitmap.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        // The median perimeter sample is insensitive to thin rules crossing the word.
        for (i in 0 until 12) {
            val x = i * (w - 1) / 11
            val y = i * (h - 1) / 11
            edge[i] = pixels[x]
            edge[12 + i] = pixels[count - w + x]
            edge[24 + i] = pixels[y * w]
            edge[36 + i] = pixels[y * w + w - 1]
        }
        edge.sort()
        val paper = edge[edge.size / 2]
        val background = luminance(paper)
        levels.fill(0)
        for (i in 0 until count) levels[abs(luminance(pixels[i]) - background)]++
        var strong = 0
        var cutoff = 255
        while (cutoff > 0) {
            strong += levels[cutoff]
            if (strong >= maxOf(3, count / 20)) break
            cutoff--
        }
        if (cutoff < 35) return null
        var red = 0
        var green = 0
        var blue = 0
        var covered = 0
        for (i in 0 until count) {
            val color = pixels[i]
            val difference = abs(luminance(color) - background)
            if (difference * 2 >= cutoff) covered++
            if (difference < cutoff) continue
            red += Color.red(color)
            green += Color.green(color)
            blue += Color.blue(color)
        }
        val ink = Color.rgb(red / strong, green / strong, blue / strong)
        if (distance(paper, ink) < 30) return null
        val coverage = covered / (box.width() * box.height())
        if (!coverage.isFinite()) return null
        return Sample(rect, paper, ink, coverage)
    }

    private fun removeInk(sample: Sample) {
        val (rect, paper, ink) = sample
        val w = rect.width()
        val h = rect.height()
        bitmap.getPixels(pixels, 0, w, rect.left, rect.top, w, h)
        for (row in 0 until h) {
            val start = row * w
            val end = start + w
            // A colored rule under a word changes its antialiasing color. Sample past the OCR
            // bounds on both sides to avoid using a half-covered edge pixel as the background.
            val before = bitmap.getPixel((rect.left - 3).coerceAtLeast(0), rect.top + row)
            val after = bitmap.getPixel((rect.right + 2).coerceAtMost(bitmap.width - 1), rect.top + row)
            val crossing = distance(before, after) < 24 && distance(before, paper) > 40 &&
                distance(before, ink) > 40 && !isInk(before, paper, ink) &&
                (start until end).count { distance(pixels[it], before) < 24 } >= w / 4
            val background = if (crossing) before else paper
            var i = start
            while (i < end) {
                if (!isInk(pixels[i], background, ink)) {
                    i++
                    continue
                }
                val from = i++
                while (i < end && isInk(pixels[i], background, ink)) i++
                // Continue a colored line underneath a glyph when both sides agree.
                val left = if (from > start) pixels[from - 1] else paper
                val right = if (i < end) pixels[i] else paper
                val fill = when {
                    crossing -> background
                    distance(left, paper) <= 16 && distance(right, paper) <= 16 -> paper
                    distance(left, right) < 40 -> left
                    else -> paper
                }
                pixels.fill(fill, from, i)
            }
        }
        bitmap.setPixels(pixels, 0, w, rect.left, rect.top, w, h)
    }

    // Antialiased glyph edges lie along the paper-to-ink color vector. A stamp or a
    // highlighter with a different hue should not be painted over.
    private fun isInk(color: Int, paper: Int, ink: Int): Boolean {
        val dr = Color.red(ink) - Color.red(paper)
        val dg = Color.green(ink) - Color.green(paper)
        val db = Color.blue(ink) - Color.blue(paper)
        val r = Color.red(color) - Color.red(paper)
        val g = Color.green(color) - Color.green(paper)
        val b = Color.blue(color) - Color.blue(paper)
        val norm = dr * dr + dg * dg + db * db
        if (norm == 0) return false
        val t = (dr * r + dg * g + db * b).toFloat() / norm
        return t > .015f && maxOf(abs(r - t * dr), abs(g - t * dg), abs(b - t * db)) < 32f
    }

    companion object {
        /** Thin colored rules can cause Tesseract to discard an entire line as a graphic.
         * Suppress them only on a temporary recognition raster. Keep dark glyphs untouched. */
        fun recognitionCopy(source: Bitmap): Bitmap? {
            val width = source.width
            val height = source.height
            val row = IntArray(width)
            fun brightColor(c: Int): Boolean {
                val high = maxOf(Color.red(c), Color.green(c), Color.blue(c))
                val low = minOf(Color.red(c), Color.green(c), Color.blue(c))
                return high >= 175 && high - low >= 96
            }
            val marked = BooleanArray(height)
            for (y in 0 until height) {
                source.getPixels(row, 0, width, 0, y, width, 1)
                var colored = 0
                for (x in row.indices step 4) if (brightColor(row[x])) colored++
                marked[y] = colored * 4 > width * .35f
            }
            var copy: Bitmap? = null
            try {
                var y = 0
                while (y < height) {
                    if (!marked[y]) {
                        y++
                        continue
                    }
                    val start = y
                    while (y < height && marked[y]) y++
                    if (y - start > maxOf(2, height / 50)) continue
                    val target = copy ?: source.copy(Bitmap.Config.ARGB_8888, true)?.also { copy = it } ?: return null
                    for (i in start until y) {
                        source.getPixels(row, 0, width, 0, i, width, 1)
                        for (x in row.indices) {
                            if (brightColor(row[x])) {
                                val c = maxOf(Color.red(row[x]), Color.green(row[x]), Color.blue(row[x]))
                                row[x] = Color.rgb(c, c, c)
                            }
                        }
                        target.setPixels(row, 0, width, 0, i, width, 1)
                    }
                }
                return copy
            } catch (failure: Throwable) {
                copy?.recycle()
                throw failure
            }
        }
    }

    private fun luminance(c: Int) = (77 * Color.red(c) + 150 * Color.green(c) + 29 * Color.blue(c)) shr 8

    private fun distance(a: Int, b: Int) = maxOf(
        abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b))
    )
}
