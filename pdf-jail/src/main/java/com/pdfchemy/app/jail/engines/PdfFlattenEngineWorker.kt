package com.pdfchemy.app.jail.engines

import android.content.Context
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.jail.CapabilityIo
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.jail.JailScratch
import com.pdfchemy.app.jail.boundedFileOutput
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotation
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.abs

object PdfFlattenEngineWorker {
    private fun dictionarySet() = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())

    internal class Fields {
        var count = 0
        var signed = false
        val widgets = dictionarySet()
        var detachedValue = false
    }

    // Traverse raw Kids before using any recursive PDFBox field iterator. Children of
    // a field may be widget annotations instead of terminal fields in their own right.
    internal fun fields(pdf: PDDocument): Fields {
        val result = Fields()
        val catalog = pdf.documentCatalog
        result.signed = catalog.cosObject.containsKey(COSName.getPDFName("Perms"))
        val form = catalog.getAcroForm(null) ?: return result
        val visited = dictionarySet()
        fun visit(node: COSDictionary, inherited: COSName?, depth: Int) {
            require(depth <= SecurityLimits.MAX_GRAPH_DEPTH && visited.add(node) &&
                visited.size <= SecurityLimits.MAX_GRAPH_NODES) { "Invalid field hierarchy" }
            val type = node.getCOSName(COSName.FT) ?: inherited
            if (type == COSName.SIG && node.getDictionaryObject(COSName.V) != null) result.signed = true
            val kids = node.getDictionaryObject(COSName.KIDS)
            require(kids == null || kids is COSArray)
            var children = 0
            var widgets = 0
            if (kids is COSArray) {
                require(kids.size() <= SecurityLimits.MAX_GRAPH_NODES)
                for (i in 0 until kids.size()) {
                    val child = kids.getObject(i) as? COSDictionary ?: error("Invalid field child")
                    if (child.getCOSName(COSName.SUBTYPE) == COSName.WIDGET &&
                        !child.containsKey(COSName.T) && !child.containsKey(COSName.FT)) {
                        require(result.widgets.add(child) && result.widgets.size <= SecurityLimits.MAX_GRAPH_NODES)
                        widgets++
                    } else {
                        visit(child, type, depth + 1)
                        children++
                    }
                }
            }
            if (children > 0) {
                require(widgets == 0) { "Mixed child fields and widgets" }
                return
            }
            require(++result.count <= SecurityLimits.MAX_FORM_FIELDS)
            if (node.getCOSName(COSName.SUBTYPE) == COSName.WIDGET) {
                require(widgets == 0 && result.widgets.add(node))
            } else if (widgets == 0 && node.getDictionaryObject(COSName.V) != null) {
                result.detachedValue = true
            }
        }
        val roots = form.cosObject.getDictionaryObject(COSName.FIELDS)
        require(roots == null || roots is COSArray)
        if (roots is COSArray) {
            require(roots.size() <= SecurityLimits.MAX_FORM_FIELDS)
            for (i in 0 until roots.size()) visit(roots.getObject(i) as COSDictionary, null, 0)
        }
        return result
    }

    suspend fun inspect(context: Context, sourceFd: ParcelFileDescriptor): String {
        PDFBoxResourceLoader.init(context)
        return CapabilityIo.input(sourceFd.fileDescriptor).use { input ->
            PDDocument.load(input, JailMemory.settings()).use { pdf ->
                require(pdf.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT)
                val fields = fields(pdf)
                var annotations = 0
                var total = 0
                for (page in pdf.pages) {
                    currentCoroutineContext().ensureActive()
                    val items = page.annotations
                    require(items.size <= SecurityLimits.MAX_GRAPH_NODES - total)
                    total += items.size
                    annotations += items.count { it !is PDAnnotationWidget }
                }
                JSONObject().put("fieldCount", fields.count).put("annotationCount", annotations)
                    .put("hasSignatures", fields.signed).toString()
            }
        }
    }

    private data class Paint(val appearance: PDAppearanceStream, val placement: Matrix, val rect: PDRectangle)

    private fun placement(annotation: PDAnnotation): Paint {
        require(!annotation.isHidden && !annotation.isInvisible && !annotation.isNoView &&
            !annotation.isToggleNoView && !annotation.isNoZoom && !annotation.isNoRotate &&
            !annotation.cosObject.containsKey(COSName.OC) && !annotation.cosObject.containsKey(COSName.STRUCT_PARENT)) {
            "Conditional, hidden or tagged appearances cannot be flattened safely"
        }
        require(annotation.subtype in setOf("Widget", "Stamp", "Ink", "Highlight", "Underline",
            "StrikeOut", "Squiggly", "Square", "Circle", "Line", "FreeText", "Polygon", "PolyLine")) {
            "Unsupported annotation type. Deselect annotation flattening to keep it interactive."
        }
        val rect = requireNotNull(annotation.rectangle) { "Missing annotation rectangle" }
        val ap = requireNotNull(annotation.normalAppearanceStream) { "Missing normal appearance" }
        require(!ap.cosObject.containsKey(COSName.OC) && ap.cosObject.length > 0) { "Unsupported appearance" }
        val box = requireNotNull(ap.bBox) { "Missing appearance bounds" }
        require(box.width > 0f && box.height > 0f && rect.width > 0f && rect.height > 0f)
        // ISO 32000 appearance placement. Fit the transformed BBox to Rect. Do
        // applies the form Matrix itself. Page crop and Rotate remain on the page.
        val m = ap.matrix
        val points = listOf(
            m.transformPoint(box.lowerLeftX, box.lowerLeftY), m.transformPoint(box.upperRightX, box.lowerLeftY),
            m.transformPoint(box.lowerLeftX, box.upperRightY), m.transformPoint(box.upperRightX, box.upperRightY)
        )
        val minX = points.minOf { it.x }
        val minY = points.minOf { it.y }
        val sx = rect.width / (points.maxOf { it.x } - minX)
        val sy = rect.height / (points.maxOf { it.y } - minY)
        val tx = rect.lowerLeftX - minX * sx
        val ty = rect.lowerLeftY - minY * sy
        require(sx > 0f && sy > 0f && listOf(sx, sy, tx, ty).all { it.isFinite() && abs(it) <= 10_000_000f } &&
            abs(m.scaleX * m.scaleY - m.shearX * m.shearY) > 0f) { "Invalid appearance transformation" }
        return Paint(ap, Matrix(sx, 0f, 0f, sy, tx, ty), rect)
    }

    private fun stamp(pdf: PDDocument, page: PDPage, paints: List<Paint>, check: () -> Unit) {
        // Appending adds XObject names. Never mutate the inherited dictionary
        // or a dictionary shared with another page or the appearance itself.
        val resources = page.resources?.let { COSDictionary(it.cosObject) } ?: COSDictionary()
        val xObjects = resources.getDictionaryObject(COSName.XOBJECT)
        if (xObjects != null) resources.setItem(COSName.XOBJECT, COSDictionary(xObjects as COSDictionary))
        page.resources = PDResources(resources)
        PDPageContentStream(pdf, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
            for (paint in paints) {
                check()
                cs.saveGraphicsState()
                cs.transform(paint.placement)
                cs.drawForm(paint.appearance)
                cs.restoreGraphicsState()
            }
        }
    }

    private fun overlap(a: PDRectangle, b: PDRectangle) =
        a.lowerLeftX < b.upperRightX && b.lowerLeftX < a.upperRightX &&
            a.lowerLeftY < b.upperRightY && b.lowerLeftY < a.upperRightY

    private data class PageState(
        val media: String, val crop: String, val rotation: Int, val annotations: Int, val widgets: Int
    )

    private fun state(page: PDPage, remaining: List<PDAnnotation>) = PageState(
        page.mediaBox.toString(), page.cropBox.toString(), page.rotation, remaining.size,
        remaining.count { it is PDAnnotationWidget }
    )

    private fun apply(
        pdf: PDDocument, forms: Boolean, annotations: Boolean,
        collector: VisiblePageCollector, check: () -> Unit
    ): List<PageState> {
        require(pdf.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT)
        val fields = fields(pdf)
        require(!fields.signed) { "A full rewrite would invalidate this document's signature or certification" }
        val catalog = pdf.documentCatalog
        val form = catalog.getAcroForm(null)
        if (forms) {
            require(form?.hasXFA() != true && form?.needAppearances != true && !fields.detachedValue) {
                "Form values lack stable page appearances. Keep the form editable."
            }
        }
        val pages = ArrayList<PageState>()
        val verified = dictionarySet()
        val checkImage = PaintedImageVisitor { _, _, image, _ -> SafePdfImage.checkDimensions(image) }
        var remainingBudget = SecurityLimits.MAX_GRAPH_NODES
        var overlapBudget = SecurityLimits.MAX_GRAPH_NODES
        for (page in pdf.pages) {
            check()
            require(pages.size < pdf.numberOfPages)
            val items = page.annotations
            val raw = page.cosObject.getDictionaryObject(COSName.ANNOTS)
            require(raw == null || (raw is COSArray && raw.size() == items.size)) { "Invalid annotation array" }
            require(items.size <= remainingBudget) { "Annotation limit exceeded" }
            remainingBudget -= items.size
            val keep = mutableListOf<PDAnnotation>()
            val paints = mutableListOf<Paint>()
            for (item in items) {
                check()
                val isWidget = item is PDAnnotationWidget
                val selected = if (isWidget) forms else annotations
                if (selected) {
                    if (isWidget) require(fields.widgets.remove(item.cosObject)) { "Unmapped or duplicate form widget" }
                    val paint = placement(item)
                    val ap = paint.appearance
                    if (verified.add(ap.cosObject)) {
                        // Only resolve names in the appearance's own resources. Borrowing
                        // a same-named page object could paint unrelated content instead.
                        // This detached page never enters the document's page tree.
                        val appearance = PDPage(requireNotNull(ap.bBox)).apply {
                            resources = ap.resources ?: PDResources()
                            cosObject.setItem(COSName.CONTENTS, ap.cosObject)
                        }
                        collector.visit(pages.size, appearance, checkImage, verifyResources = true)
                    }
                    // Retained interactive annotations always render above the page.
                    // Refuse to reverse a visible overlap when flattening only one kind.
                    for (retained in keep) {
                        require(--overlapBudget >= 0 && !overlap(requireNotNull(retained.rectangle), paint.rect)) {
                            "Overlapping annotations cannot be flattened separately"
                        }
                    }
                    paints.add(paint)
                } else keep.add(item)
            }
            if (paints.isNotEmpty()) {
                stamp(pdf, page, paints, check)
                page.annotations = keep
            }
            pages.add(state(page, keep))
        }
        require(pages.size == pdf.numberOfPages)
        if (forms) {
            require(fields.widgets.isEmpty()) { "A form widget is missing from the page tree" }
            catalog.cosObject.removeItem(COSName.ACRO_FORM)
        }
        return pages
    }

    suspend fun flatten(
        context: Context, sourceFd: ParcelFileDescriptor, destFd: ParcelFileDescriptor, paramsJson: String
    ): String {
        PDFBoxResourceLoader.init(context)
        val params = JSONObject(paramsJson)
        val forms = params.get("flattenForms") as Boolean
        val annotations = params.get("flattenAnnotations") as Boolean
        val job = currentCoroutineContext()
        val scratch = JailScratch.createTempFile("flatten_", ".pdf")
        try {
            val expected = CapabilityIo.input(sourceFd.fileDescriptor).use { input ->
                PDDocument.load(input, JailMemory.settings()).use { pdf ->
                    val checkActive = { job.ensureActive() }
                    val states = VisibleRegions(sourceFd, checkActive).use { regions ->
                        apply(pdf, forms, annotations, VisiblePageCollector(regions, checkActive), checkActive)
                    }
                    job.ensureActive()
                    boundedFileOutput(scratch).use { pdf.save(it) }
                    states
                }
            }
            job.ensureActive()
            CapabilityIo.input(scratch).use { input ->
                PDDocument.load(input, JailMemory.settings()).use { reopened ->
                    require(reopened.numberOfPages == expected.size)
                    var count = 0
                    for (page in reopened.pages) {
                        job.ensureActive()
                        check(state(page, page.annotations) == expected[count++]) { "Flattened page structure changed" }
                    }
                    check(count == expected.size)
                    if (forms) check(reopened.documentCatalog.getAcroForm(null) == null)
                }
            }
            CapabilityIo.input(scratch).use { input ->
                boundedFileOutput(destFd.fileDescriptor).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        job.ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                    }
                }
            }
            return "{}"
        } finally {
            scratch.delete()
        }
    }
}
