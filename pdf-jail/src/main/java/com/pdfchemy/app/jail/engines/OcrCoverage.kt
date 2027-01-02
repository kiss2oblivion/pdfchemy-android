package com.pdfchemy.app.jail.engines

import android.graphics.RectF
import com.tom_roush.pdfbox.text.TextPosition

/** Existing visible text and invisible search layers both own their regions.
 * Keep even low quality OCR there. Ambiguous intersections must not add another layer. */
internal class OcrCoverage {
    private val glyphs = mutableListOf<RectF>()
    private var comparisons = 0

    fun record(text: TextPosition, rotation: Int) {
        if (text.unicode.isNullOrBlank()) return
        val x = text.x
        val y = text.y
        val h = maxOf(text.heightDir, text.fontSizeInPt * .75f)
        val w = text.widthDirAdj
        require(x.isFinite() && y.isFinite() && h.isFinite() && w.isFinite() && w >= 0f && h > 0f) {
            "Cannot align existing text with the scan"
        }
        // x/y are relative to the displayed crop. Rotate the advance and ascent
        // around the glyph origin, including text already rotated within the page.
        val rect = when (Math.floorMod(rotation - text.dir.toInt(), 360)) {
            0 -> RectF(x, y - h, x + w, y + h * .25f)
            90 -> RectF(x - h * .25f, y, x + h, y + w)
            180 -> RectF(x - w, y - h * .25f, x, y + h)
            270 -> RectF(x - h, y - w, x + h * .25f, y)
            else -> error("Unsupported text direction")
        }
        rect.inset(-.5f, -.5f)
        glyphs.add(rect)
    }

    fun overlaps(box: RectF, scaleX: Float, scaleY: Float): Boolean {
        require(glyphs.isNotEmpty()) { "Existing text has no reliable position" }
        val area = RectF(box.left * scaleX, box.top * scaleY, box.right * scaleX, box.bottom * scaleY)
        for (glyph in glyphs) {
            require(++comparisons <= 2_000_000) { "OCR region check exceeds its budget" }
            if (RectF.intersects(area, glyph)) return true
        }
        return false
    }
}
