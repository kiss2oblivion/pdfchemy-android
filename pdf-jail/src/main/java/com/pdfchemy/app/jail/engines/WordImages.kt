package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import com.pdfchemy.app.security.BoundedOutputStream
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.contentstream.PDFGraphicsStreamEngine
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDTransparencyGroup
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImage
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import java.io.ByteArrayOutputStream
import java.util.IdentityHashMap

/** One media part may be painted many times, each with a different size and position. */
internal data class WordMedia(val name: String, val bytes: ByteArray)
internal class WordDrawing(val bounds: RectF, val fullRectangle: Boolean = false, getMedia: () -> WordMedia) {
    val media by lazy(LazyThreadSafetyMode.NONE, getMedia)
    constructor(media: WordMedia, bounds: RectF) : this(bounds, false, { media })
}

internal class UnsupportedPageCheck(reason: String) : IllegalArgumentException(reason)

internal fun interface PaintedImageVisitor {
    fun image(
        resources: com.tom_roush.pdfbox.pdmodel.PDResources,
        name: COSName,
        image: PDImageXObject,
        corners: FloatArray
    )
}

internal class VisiblePageCollector(
    private val regions: VisibleRegions,
    private val checkActive: () -> Unit,
    private val retainVectors: Boolean = false
) {
    private val annotations = OfficeAnnotationCheck(checkActive)
    private val encoded = mutableMapOf<String, WordMedia>()
    private var operators = 0
    private var totalBytes = 0L
    private var mediaCount = 0
    private var placements = 0
    private var remainingCells = SecurityLimits.MAX_GRAPH_NODES
    private var remainingRegions = SecurityLimits.MAX_GRAPH_NODES

    fun visit(index: Int, page: PDPage, visitor: PaintedImageVisitor, verifyResources: Boolean = false) {
        checkActive()
        val engine = Draws(page, index, visitor, verifyResources)
        engine.processPage(page)
        engine.requireBalanced()
    }

    fun collect(index: Int, page: PDPage): WordGraphics {
        checkActive()
        annotations.inspect(page)
        val engine = Draws(page, index)
        engine.processPage(page)
        // Excessive vector grids fall back to the existing text-based layout.
        val frames = engine.rules.frames().filter { frame ->
            val cells = frame.x.lastIndex * frame.y.lastIndex
            if (cells <= remainingCells) {
                remainingCells -= cells
                true
            } else false
        }
        val vectors = if (retainVectors) engine.trace.vectors else emptyList()
        remainingRegions -= vectors.size
        require(remainingRegions >= 0) { "Too many vector regions. Use page images for this document." }
        return WordGraphics(engine.images, frames, engine.trace.composite, engine.trace.hasUncertainText(checkActive), vectors)
    }

    // Combine isolated painted marks in a single transparent, page-positioned picture.
    // The mask excludes the whitespace between marks. Its pixels come only from the
    // final displayed page, never from a stream with text or covers removed.
    fun withArtwork(
        index: Int, geometry: OfficePageGeometry, page: PdfOfficeText.Page, graphics: WordGraphics, bodySize: Int
    ): WordGraphics {
        if (graphics.vectorRegions.isEmpty()) return graphics
        checkActive()
        graphics.requireReadableText()
        val tables = if (graphics.frames.isEmpty()) emptyList() else {
            WordLayout.blocks(page, emptyList(), bodySize, graphics.frames).mapNotNull { (it as? WordLayout.Grid)?.frame }
        }
        val candidates = graphics.vectorRegions
        require(candidates.size.toLong() * (tables.size + graphics.images.size) <= 250_000L) {
            "Too many overlapping graphics. Use page images for this document."
        }
        val box = RectF()
        val mask = Path()
        for ((n, region) in candidates.withIndex()) {
            if (n % 64 == 0) checkActive()
            // Full rectangular image samples already contain any paint within them.
            if (graphics.images.any { it.fullRectangle && it.bounds.contains(region) }) continue
            if (tables.any { it.isBorder(region) }) continue
            mask.addRect(region, Path.Direction.CW)
            box.union(region)
        }
        if (box.isEmpty) return graphics
        SecurityLimits.enforceItemCount(++placements, SecurityLimits.MAX_ARCHIVE_FILE_COUNT, "Export drawings")
        val occurrence = ImageOccurrence(index, placements, floatArrayOf(
            box.left, box.top, box.right, box.top, box.right, box.bottom, box.left, box.bottom
        ), mask, box, geometry, box.width().toInt().coerceAtLeast(1), box.height().toInt().coerceAtLeast(1), false)
        val layer = WordDrawing(box) { regions.read(occurrence, ::encode) }
        return graphics.copy(images = graphics.images + layer)
    }

    private fun WordFrame.isBorder(region: RectF): Boolean {
        fun aligned(at: Float, positions: List<Float>) = positions.any { kotlin.math.abs(at - it) <= 1.5f }
        return region.width() <= 3f && aligned(region.centerX(), x) &&
            aligned(region.top, y) && aligned(region.bottom, y) ||
            region.height() <= 3f && aligned(region.centerY(), y) &&
            aligned(region.left, x) && aligned(region.right, x)
    }

    fun displayPage(index: Int, geometry: OfficePageGeometry): WordGraphics {
        checkActive()
        val w = geometry.width
        val h = geometry.height
        val box = RectF(0f, 0f, w, h)
        val (sampleW, sampleH) = SecurityLimits.safeRenderSize(w.toDouble(), h.toDouble(), 2.0 * geometry.unit)
        val occurrence = ImageOccurrence(index, 0, floatArrayOf(0f, 0f, w, 0f, w, h, 0f, h),
            Path().apply { addRect(box, Path.Direction.CW) }, box, geometry, sampleW, sampleH, true)
        val drawing = WordDrawing(box) { regions.read(occurrence, ::encode) }
        return WordGraphics(listOf(drawing), emptyList())
    }

    fun scanArtwork(bitmap: Bitmap, page: PdfOfficeText.Page): WordDrawing =
        WordDrawing(encode(bitmap), RectF(0f, 0f, page.width, page.height))

    private fun encode(bitmap: Bitmap): WordMedia {
        checkActive()
        val png = bitmap.hasAlpha()
        val output = ByteArrayOutputStream()
        val format = if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
        check(bitmap.compress(format, 92, BoundedOutputStream(output, 16L * 1024 * 1024))) {
            "Could not encode Word image"
        }
        val bytes = output.toByteArray()
        val digest = android.util.Base64.encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(bytes), android.util.Base64.NO_WRAP
        )
        encoded[digest]?.let { return it }
        SecurityLimits.enforceItemCount(++mediaCount, SecurityLimits.MAX_OUTPUT_FILES, "Export images")
        totalBytes += bytes.size
        require(totalBytes <= 64L * 1024 * 1024) { "Export image quota exceeded" }
        return WordMedia("image_$mediaCount." + if (png) "png" else "jpg", bytes).also { encoded[digest] = it }
    }

    // Renderers can tolerate truncated streams. Verification must distinguish
    // incomplete drawing operations from a cleanly terminated page or form.
    private class DrawingScope {
        private var saves = 0
        private var inText = false
        private var marked = 0

        fun requireBalanced() {
            require(saves == 0 && !inText && marked == 0) { "Unclosed PDF content sequence" }
        }

        fun accept(name: String) {
            when (name) {
                "q" -> {
                    if (saves >= SecurityLimits.MAX_GRAPH_DEPTH) throw UnsupportedPageCheck("Graphics depth limit")
                    saves++
                }
                "Q" -> {
                    require(saves > 0) { "Unmatched graphics restore" }
                    saves--
                }
                "BT" -> {
                    require(!inText) { "Nested text object" }
                    inText = true
                }
                "ET" -> {
                    require(inText) { "Unmatched text end" }
                    inText = false
                }
                "BMC", "BDC" -> marked++
                "EMC" -> {
                    require(marked > 0) { "Unmatched marked content end" }
                    marked--
                }
            }
        }
    }

    private inner class Draws(
        page: PDPage, val index: Int, val visitor: PaintedImageVisitor? = null,
        val verifyResources: Boolean = false
    ) : PDFGraphicsStreamEngine(page) {
        private var scope = if (verifyResources) DrawingScope() else null
        fun requireBalanced() { scope?.requireBalanced() }

        private var imageName: COSName? = null
        private val forms = IdentityHashMap<COSBase, Boolean>()
        private val geometry by lazy { OfficePageGeometry.read(page) }
        val images = mutableListOf<WordDrawing>()
        private val path = Path()
        private val point = PointF()
        private val start = PointF()
        private var pendingClip: Path.FillType? = null
        private val crop = page.cropBox
        // Map PDF coordinates into the displayed crop box with its origin at the upper left.
        private val display = Matrix().apply {
            val l = crop.lowerLeftX
            val b = crop.lowerLeftY
            val r = crop.upperRightX
            val t = crop.upperRightY
            setValues(when (Math.floorMod(page.rotation, 360)) {
                90 -> floatArrayOf(0f, 1f, -b, 1f, 0f, -l, 0f, 0f, 1f)
                180 -> floatArrayOf(-1f, 0f, r, 0f, 1f, -b, 0f, 0f, 1f)
                270 -> floatArrayOf(0f, -1f, t, -1f, 0f, r, 0f, 0f, 1f)
                else -> floatArrayOf(1f, 0f, -l, 0f, -1f, t, 0f, 0f, 1f)
            })
        }

        val rules = WordTableRules(display)
        val trace by lazy { OfficePaintTrace(display, geometry.width, geometry.height) }

        // PDFBox resets alpha, mask and blend mode while it walks a group.
        // Capture the state used to composite the group before entering it.
        private var uncertainGroup = false

        override fun showTransparencyGroup(form: PDTransparencyGroup) {
            if (visitor != null) return super.showTransparencyGroup(form)
            val parent = uncertainGroup
            val state = graphicsState
            uncertainGroup = parent || state.nonStrokeAlphaConstant != 1.0 ||
                state.softMask != null || state.blendMode !== BlendMode.NORMAL ||
                form.group?.isKnockout == true
            try {
                super.showTransparencyGroup(form)
            } finally {
                uncertainGroup = parent
            }
        }

        override fun showGlyph(
            matrix: com.tom_roush.pdfbox.util.Matrix,
            font: com.tom_roush.pdfbox.pdmodel.font.PDFont,
            code: Int,
            displacement: com.tom_roush.pdfbox.util.Vector
        ) {
            if (visitor == null) trace.glyph(graphicsState, matrix, displacement.x, uncertainGroup, font, code)
            super.showGlyph(matrix, font, code, displacement)
        }

        override fun processOperator(operator: Operator, operands: MutableList<COSBase>) {
            if (level > 32 || ++operators > 2_000_000) throw UnsupportedPageCheck("PDF drawing limit exceeded")
            if (operators % 128 == 0) checkActive()
            if (operator.name == "BDC" || operator.name == "BMC") {
                if ((operands.firstOrNull() as? COSName)?.name == "OC") {
                    throw UnsupportedPageCheck("Cannot safely export optional content")
                }
            }
            scope?.accept(operator.name)
            if (verifyResources && operator.name == "sh") {
                val key = operands.firstOrNull() as? COSName ?: error("Invalid shading reference")
                requireNotNull(resources?.getShading(key)) { "Missing referenced shading" }
            }
            if (verifyResources && operator.name == "Tf") {
                val key = operands.firstOrNull() as? COSName ?: error("Invalid font reference")
                requireNotNull(resources?.getFont(key)) { "Missing referenced font" }
            }
            if (verifyResources && operator.name == "gs") {
                val key = operands.firstOrNull() as? COSName ?: error("Invalid graphics state reference")
                requireNotNull(resources?.getExtGState(key)) { "Missing referenced graphics state" }
            }
            if (operator.name != "Do") {
                super.processOperator(operator, operands)
                if (visitor == null) when (operator.name) {
                    "g", "rg", "k", "sc", "scn" -> {
                        if (operands.size > 4) throw UnsupportedPageCheck("Unsupported fill color components")
                        val color = graphicsState.nonStrokingColor
                        if (operands.size != color.colorSpace.numberOfComponents) {
                            // PDFBox-Android substitutes RGB for DeviceCMYK. Only a
                            // direct, unprofiled solid K is known to agree with the
                            // three black RGB channels returned by getComponents().
                            val black = operator.name == "k" && operands.size == 4 &&
                                color.colorSpace.name == "DeviceRGB" &&
                                resources?.hasColorSpace(COSName.DEFAULT_CMYK) != true &&
                                operands.indices.all { i ->
                                    (operands[i] as? COSNumber)?.floatValue() == (if (i == 3) 1f else 0f)
                                }
                            if (!black) trace.uncertainFill(color)
                        }
                    }
                }
                return
            }
            val name = operands.singleOrNull() as? COSName ?: error("Invalid XObject invocation")
            val obj = requireNotNull(resources?.getXObject(name)) { "Missing invoked XObject" }
            val key = obj.cosObject
            if (key.containsKey(COSName.getPDFName("OC"))) {
                throw UnsupportedPageCheck("Cannot safely export optional content")
            }
            if (obj is PDFormXObject) {
                require(forms.size < 32 && forms.put(key, true) == null) { "Cyclic or excessive form nesting" }
                // Contents array elements share one scope. Invoked forms are
                // independent, so an unmatched restore cannot close a caller's save.
                val parent = scope
                if (verifyResources) scope = DrawingScope()
                try {
                    super.processOperator(operator, operands)
                    requireBalanced()
                } finally {
                    scope = parent
                    forms.remove(key)
                }
            } else {
                require(obj is PDImageXObject) { "Unsupported XObject" }
                imageName = name
                try { super.processOperator(operator, operands) } finally { imageName = null }
            }
        }

        override fun operatorException(operator: Operator, operands: MutableList<COSBase>, cause: java.io.IOException) {
            throw IllegalArgumentException("Invalid PDF drawing operator", cause)
        }

        override fun drawImage(image: PDImage) {
            val state = graphicsState
            val opacity = state.nonStrokeAlphaConstant
            if (opacity <= 0.0) return
            require(!image.isEmpty) { "Painted image has no data" }
            val ctm = state.currentTransformationMatrix
            val corners = floatArrayOf(0f, 1f, 1f, 1f, 1f, 0f, 0f, 0f)
            for (i in corners.indices step 2) {
                val p = ctm.transformPoint(corners[i], corners[i + 1])
                corners[i] = p.x
                corners[i + 1] = p.y
            }
            display.mapPoints(corners)
            require(corners.all { it.isFinite() }) { "Invalid image transform" }
            val visible = Path().apply {
                moveTo(corners[0], corners[1])
                for (i in 2..6 step 2) lineTo(corners[i], corners[i + 1])
                close()
            }
            val full = RectF()
            visible.computeBounds(full, true)
            if (full.isEmpty) return
            var direct = corners[0] == full.left && corners[1] == full.top &&
                corners[2] == full.right && corners[3] == full.top && corners[4] == full.right &&
                corners[5] == full.bottom && opacity == 1.0
            for (clip in state.currentClippingPaths) {
                val mask = Path()
                clip.transform(display, mask)
                val clipBox = RectF()
                if (mask.isRect(clipBox) && clipBox.contains(full)) continue
                direct = false
                check(visible.op(mask, Path.Op.INTERSECT)) { "Invalid image clip" }
                if (visible.isEmpty) return
            }
            val bounds = RectF()
            visible.computeBounds(bounds, true)
            if (bounds.isEmpty) return
            if (++placements > SecurityLimits.MAX_ARCHIVE_FILE_COUNT) throw UnsupportedPageCheck("PDF drawing count exceeded")
            if (verifyResources && image !is PDImageXObject) throw UnsupportedPageCheck("Inline image check unavailable")
            if (image is PDImageXObject) SafePdfImage.checkDimensions(image)
            else SecurityLimits.requireImageDecodePixels(image.width, image.height)
            if (visitor != null) {
                if (image is PDImageXObject) {
                    visitor.image(requireNotNull(resources), requireNotNull(imageName), image, corners)
                }
                return
            }
            trace.painted(bounds)
            val occurrence = ImageOccurrence(
                index, placements, corners, visible, bounds,
                geometry, image.width, image.height, direct
            )
            images.add(WordDrawing(bounds, direct) { regions.read(occurrence, ::encode) })
        }

        override fun appendRectangle(a: PointF, b: PointF, c: PointF, d: PointF) {
            if (a.x == b.x || a.y == b.y) {
                rules.rectangle(a.x, a.y, c.x, c.y)
                if (visitor == null) trace.rectangle(a.x, a.y, c.x, c.y)
            }
            moveTo(a.x, a.y)
            lineTo(b.x, b.y)
            lineTo(c.x, c.y)
            lineTo(d.x, d.y)
            closePath()
        }
        override fun moveTo(x: Float, y: Float) { path.moveTo(x, y); start.set(x, y); point.set(x, y) }
        override fun lineTo(x: Float, y: Float) {
            if (visitor == null) trace.line(point.x, point.y, x, y)
            rules.line(point.x, point.y, x, y)
            path.lineTo(x, y)
            point.set(x, y)
        }
        override fun curveTo(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
            if (visitor == null) trace.curve()
            path.cubicTo(x1, y1, x2, y2, x3, y3)
            point.set(x3, y3)
        }
        override fun getCurrentPoint() = point
        override fun closePath() {
            if (visitor == null) trace.line(point.x, point.y, start.x, start.y)
            rules.line(point.x, point.y, start.x, start.y)
            path.close()
            point.set(start)
        }
        override fun clip(rule: Path.FillType) { pendingClip = rule }
        override fun endPath() {
            pendingClip?.let {
                path.fillType = it
                graphicsState.intersectClippingPath(path)
            }
            pendingClip = null
            path.reset()
            rules.clearPath()
            if (visitor == null) trace.endPath()
        }
        override fun strokePath() = paint(stroke = true, fill = false)
        override fun fillPath(rule: Path.FillType) = paint(stroke = false, fill = true)
        override fun fillAndStrokePath(rule: Path.FillType) = paint(stroke = true, fill = true)

        private fun paint(stroke: Boolean, fill: Boolean) {
            val outline = stroke && graphicsState.alphaConstant > 0
            val interior = fill && graphicsState.nonStrokeAlphaConstant > 0
            if (outline || interior) {
                if (visitor == null) trace.path(path, graphicsState, outline, interior)
                rules.paint(outline, graphicsState.currentClippingPaths)
            }
            endPath()
        }

        override fun shadingFill(name: COSName) {
            if (visitor == null) trace.shading()
        }
    }
}
