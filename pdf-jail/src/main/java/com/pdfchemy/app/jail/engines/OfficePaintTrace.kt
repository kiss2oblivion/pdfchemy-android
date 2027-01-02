package com.pdfchemy.app.jail.engines

import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.font.PDCIDFontType2
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDSimpleFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType3Font
import com.tom_roush.pdfbox.pdmodel.font.encoding.GlyphList
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.color.PDColor
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDGraphicsState
import java.text.Normalizer

/** Conservative export decisions for text-bearing pages. A later paint can cover
 * real text without removing its PDF operators. Never copy such text behind a picture. */
internal class OfficePaintTrace(private val display: Matrix, private val width: Float, private val height: Float) {
    var composite = false
        private set
    private var uncertainText = false
    private var comparisons = 0
    private val ink = mutableListOf<RectF>()
    private val backdrop = mutableListOf<RectF>()
    private val edges = mutableListOf<RectF>()
    private val rectangles = mutableListOf<RectF>()
    private var complex = false
    val vectors = mutableListOf<RectF>()

    // PDFBox keeps the PDColor reference across graphics-state saves. Tag
    // just that fill so a restore or a new explicit color can recover.
    private val uncertainFills = java.util.IdentityHashMap<PDColor, Boolean>()

    fun uncertainFill(color: PDColor) {
        if (uncertainFills.size >= MAX_MARKS) throw UnsupportedPageCheck("PDF fill state limit exceeded")
        uncertainFills[color] = true
    }

    private var checkedFont: PDFont? = null
    private val checkedCodes = HashSet<Int>()

    // ToUnicode describes extraction. It can supply a string unrelated to
    // the glyph selected by the font. Compare independently where possible.
    private fun uncertainGlyph(font: PDFont, code: Int): Boolean {
        if (font is PDType3Font) return true
        if (font !== checkedFont) {
            checkedFont = font
            checkedCodes.clear()
        }
        if (code in checkedCodes) return false
        val acceptable = try {
            val text = font.toUnicode(code)
            !text.isNullOrEmpty() && text.length <= 32 && matchesGlyph(font, code, text)
        } catch (_: java.io.IOException) {
            false
        }
        if (acceptable && checkedCodes.size < 4096) checkedCodes.add(code)
        return !acceptable
    }

    private fun matchesGlyph(font: PDFont, code: Int, text: String): Boolean {
        val single = text.codePointCount(0, text.length) == 1
        if (font is PDSimpleFont) {
            val name = font.encoding?.getName(code) ?: return false
            if (name == ".notdef") return false
            val glyph = GlyphList.getAdobeGlyphList().toUnicode(name) ?: return single
            return equivalent(glyph, text)
        }
        if (font !is PDType0Font) return false
        val descendant = font.descendantFont as? PDCIDFontType2 ?: return single
        if (!descendant.isEmbedded) return single
        val id = font.codeToGID(code)
        val ttf = descendant.trueTypeFont
        val offsets = ttf.indexToLocation?.offsets ?: return false
        if (id <= 0 || id >= offsets.lastIndex || offsets[id] > offsets[id + 1]) return false
        if (offsets[id] == offsets[id + 1]) return text.isBlank()

        // PDF subsets often omit their Unicode cmap. Do not expand one such
        // glyph into an unverified string. A known ligature can still map to
        // its equivalent sequence without rewriting the actual output text.
        val cmap = ttf.getUnicodeCmapLookup(false) ?: return single
        if (single && cmap.getGlyphId(text.codePointAt(0)) == id) return true
        val aliases = cmap.getCharCodes(id) ?: return single
        return aliases.size <= 32 && aliases.any { cp ->
            Character.isValidCodePoint(cp) && equivalent(String(Character.toChars(cp)), text)
        }
    }

    private fun equivalent(glyph: String, text: String): Boolean =
        glyph == text || Normalizer.normalize(glyph, Normalizer.Form.NFKC) ==
            Normalizer.normalize(text, Normalizer.Form.NFKC)

    // TR/TR2 can map apparently dark text to paper white, or a white
    // backdrop to the same ink as later text. Use the effective graphics
    // state so a restore or explicit reset can make text editable again.
    private fun PDGraphicsState.hasCustomTransfer(): Boolean = when (val value = transfer) {
        null -> false
        is COSName -> value.name != "Identity" && value.name != "Default"
        else -> true
    }

    fun glyph(
        state: PDGraphicsState, m: com.tom_roush.pdfbox.util.Matrix, advance: Float,
        uncertainGroup: Boolean, font: PDFont, code: Int
    ) {
        if (uncertainText) return
        val mode = state.textState.renderingMode
        val color = state.nonStrokingColor
        // A nonzero PDF tint can disappear entirely when rendered. Do not
        // publish its text in an editable layer or behind a page image.
        val uncertainInk = uncertainFills.containsKey(color) || when (color.colorSpace.name) {
            "DeviceGray", "DeviceRGB" -> color.components.all { PdfOfficeText.channel8(it) == 255 }
            "DeviceCMYK" -> color.components.all { PdfOfficeText.channel8(it) == 0 }
            else -> true
        }
        // A diagonal line has a nonempty axis-aligned bounding box even
        // when the transform collapses every glyph into that line.
        val area = m.scaleX.toDouble() * m.scaleY - m.shearX.toDouble() * m.shearY
        // Fill-and-stroke paints the outline last. It can cover the entire fill or
        // earlier glyphs, and the editable formats only carry the fill color.
        if (!area.isFinite() || area == 0.0 || uncertainGroup || uncertainGlyph(font, code) ||
            uncertainInk || !mode.isFill || mode.isStroke || mode.isClip || state.nonStrokeAlphaConstant != 1.0 ||
            state.softMask != null || state.hasCustomTransfer() || state.blendMode !== BlendMode.NORMAL ||
            ink.size >= SecurityLimits.MAX_GRAPH_NODES) {
            uncertainText = true
            return
        }
        // The text rendering matrix maps normalized glyph coordinates into user space.
        val w = maxOf(advance, .15f)
        val corners = floatArrayOf(0f, -.15f, w, -.15f, w, .75f, 0f, .75f)
        for (i in corners.indices step 2) {
            val p = m.transformPoint(corners[i], corners[i + 1])
            corners[i] = p.x
            corners[i + 1] = p.y
        }
        display.mapPoints(corners)
        require(corners.all { it.isFinite() }) { "Invalid text transform" }
        val bounds = RectF(minOf(corners[0], corners[2], corners[4], corners[6]),
            minOf(corners[1], corners[3], corners[5], corners[7]),
            maxOf(corners[0], corners[2], corners[4], corners[6]),
            maxOf(corners[1], corners[3], corners[5], corners[7]))
        if (bounds.isEmpty) uncertainText = true
        for (mask in state.currentClippingPaths) {
            val box = RectF()
            if (!mask.isRect(box)) {
                uncertainText = true
                return
            }
            display.mapRect(box)
            if (!box.contains(bounds)) {
                uncertainText = true
                return
            }
        }
        // A matching background can conceal text just as effectively as a later cover.
        if (overlaps(bounds, backdrop)) uncertainText = true
        ink.add(bounds)
    }

    private fun overlaps(box: RectF, other: List<RectF>): Boolean = other.any {
        ++comparisons > MAX_COMPARISONS || RectF.intersects(box, it)
    }

    /** Called after the last paint. A glyph can be a cover or a matching background
     * for other text. Ordinary kerning can overlap edges, so check the centers of
     * the projected glyph boxes in both directions. These boxes approximate ink. */
    fun hasUncertainText(checkActive: () -> Unit): Boolean {
        if (uncertainText || ink.size < 2) return uncertainText
        checkActive()
        // Sweep the bounded list in place. Once the next box starts beyond this
        // one's right edge, no later glyph can overlap it.
        ink.sortWith { a, b -> a.left.compareTo(b.left) }
        for (i in ink.indices) {
            if (i % 256 == 0) checkActive()
            val a = ink[i]
            for (j in i + 1 until ink.size) {
                val b = ink[j]
                if (b.left >= a.right) break
                if (++comparisons > MAX_COMPARISONS) return true
                if (comparisons % 1024 == 0) checkActive()
                if (a.bottom <= b.top || a.top >= b.bottom) continue
                if (a.contains(b.centerX(), b.centerY()) || b.contains(a.centerX(), a.centerY())) return true
            }
        }
        return false
    }

    fun painted(box: RectF) {
        if (uncertainText || box.isEmpty) return
        if (backdrop.size >= MAX_MARKS || overlaps(box, ink)) uncertainText = true
        else backdrop.add(box)
    }

    // Keep individual edges. A border's bounding rectangle would falsely hide every cell.
    fun line(x: Float, y: Float, endX: Float, endY: Float) {
        if (complex || uncertainText) return
        if (x != endX && y != endY || edges.size >= MAX_MARKS) complex = true
        else edges.add(RectF(x, y, endX, endY).apply { sort() })
    }

    fun rectangle(x: Float, y: Float, endX: Float, endY: Float) {
        if (!complex && !uncertainText) rectangles.add(RectF(x, y, endX, endY).apply { sort() })
    }

    fun curve() { complex = true }

    fun endPath() {
        edges.clear()
        rectangles.clear()
        complex = false
    }

    fun path(path: Path, state: PDGraphicsState, stroke: Boolean, fill: Boolean) {
        if (uncertainText || path.isEmpty) return
        // Plain white paint on untouched white paper contributes no artwork.
        if (fill && !stroke && ink.isEmpty() && backdrop.isEmpty() && !state.hasCustomTransfer() &&
            !uncertainFills.containsKey(state.nonStrokingColor) &&
            state.nonStrokingColor.colorSpace.name in listOf("DeviceGray", "DeviceRGB") &&
            state.nonStrokingColor.components.all { it == 1f } && state.blendMode === BlendMode.NORMAL) return
        val clip = RectF(0f, 0f, width, height)
        for (mask in state.currentClippingPaths) {
            val b = RectF()
            mask.computeBounds(b, true)
            display.mapRect(b)
            if (!clip.intersect(b)) return
        }
        val ctm = state.currentTransformationMatrix
        val pen = if (stroke) {
            // Frobenius norm bounds the transformed stroke even with shear.
            val scale = kotlin.math.hypot(ctm.scalingFactorX, ctm.scalingFactorY)
            maxOf(.5f, state.lineWidth * scale / 2f)
        } else 0f
        fun record(raw: RectF, pad: Float) {
            val box = RectF(raw)
            box.inset(-pad, -pad)
            display.mapRect(box)
            require(box.left.isFinite() && box.top.isFinite() && box.right.isFinite() && box.bottom.isFinite()) {
                "Invalid painted path bounds"
            }
            if (!box.intersect(clip) || box.isEmpty || uncertainText) return
            composite = true
            painted(box)
            if (!uncertainText) vectors.add(box)
        }
        when {
            !complex && fill && edges.size == rectangles.size * 4 && rectangles.isNotEmpty() ->
                rectangles.forEach { record(it, pen) }
            !complex && !fill && edges.isNotEmpty() -> edges.forEach { record(it, pen) }
            else -> {
                val box = RectF()
                path.computeBounds(box, true)
                record(box, if (stroke) pen * maxOf(1f, state.miterLimit) else 0f)
            }
        }
    }

    fun shading() {
        composite = true
        val box = RectF(0f, 0f, width, height)
        painted(box)
        if (!uncertainText) vectors.add(box)
    }

    private companion object {
        const val MAX_MARKS = 4096
        const val MAX_COMPARISONS = 2_000_000
    }
}
