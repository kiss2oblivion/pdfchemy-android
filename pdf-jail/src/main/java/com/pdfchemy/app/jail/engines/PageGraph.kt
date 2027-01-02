package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageTree
import com.tom_roush.pdfbox.pdmodel.common.PDPageLabelRange
import com.tom_roush.pdfbox.pdmodel.common.PDPageLabels
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.util.ArrayDeque
import java.util.Collections
import java.util.IdentityHashMap

/** Operates on a freshly loaded, private PDF graph. Never imports a page from another owner. */
internal class PageGraph(private val pdf: PDDocument, private val check: () -> Unit) {
    private val catalog = pdf.documentCatalog
    private val root = pdf.pages.cosObject
    private val originals = mutableListOf<PDPage>()
    private val seen = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())

    private fun inspect(node: COSDictionary, depth: Int) {
        check()
        require(depth <= SecurityLimits.MAX_GRAPH_DEPTH && seen.add(node) &&
            seen.size <= SecurityLimits.MAX_GRAPH_NODES) { "Invalid or excessive page tree" }
        if (node.getCOSName(COSName.TYPE) == COSName.PAGE) {
            require(originals.size < SecurityLimits.MAX_PAGE_COUNT)
            originals.add(PDPage(node))
            return
        }
        require(node.getCOSName(COSName.TYPE) == COSName.PAGES)
        val kids = node.getDictionaryObject(COSName.KIDS) as COSArray
        require(kids.size() <= SecurityLimits.MAX_PAGE_COUNT)
        val start = originals.size
        for (i in 0 until kids.size()) {
            val child = kids.getObject(i) as COSDictionary
            require(child.getDictionaryObject(COSName.PARENT) === node) { "Incorrect page parent" }
            inspect(child, depth + 1)
        }
        require(originals.size - start == node.getInt(COSName.COUNT)) { "Inconsistent page count" }
    }

    private fun materialize(page: PDPage) {
        // Resolve inheritance while the original ancestors are still attached.
        val dict = page.cosObject
        for (key in listOf(COSName.RESOURCES, COSName.MEDIA_BOX, COSName.CROP_BOX, COSName.ROTATE, COSName.USER_UNIT)) {
            PDPageTree.getInheritableAttribute(dict, key)?.let { dict.setItem(key, it) }
        }
        require(dict.getDictionaryObject(COSName.MEDIA_BOX) is COSArray)
        require(page.mediaBox.width > 0 && page.mediaBox.height > 0 && page.cropBox.width > 0 && page.cropBox.height > 0)
        val rotation = dict.getDictionaryObject(COSName.ROTATE)
        require(rotation == null || (rotation is COSInteger && rotation.longValue() % 90L == 0L))
    }

    private fun labels(): Array<String>? {
        val tree = catalog.cosObject.getDictionaryObject(COSName.PAGE_LABELS) ?: return null
        // Check the number tree before PDFBox recursively resolves it.
        var left = SecurityLimits.MAX_GRAPH_NODES
        fun visit(node: COSDictionary, depth: Int) {
            require(depth <= SecurityLimits.MAX_GRAPH_DEPTH && seen.add(node) && --left >= 0)
            val nums = node.getDictionaryObject(COSName.NUMS)
            val kids = node.getDictionaryObject(COSName.KIDS)
            if (kids != null) {
                require(nums == null && kids is COSArray && kids.size() <= left)
                for (i in 0 until kids.size()) visit(kids.getObject(i) as COSDictionary, depth + 1)
            } else {
                require(nums is COSArray && nums.size() % 2 == 0 && nums.size() <= left)
                left -= nums.size()
                for (i in 0 until nums.size() step 2) {
                    require((nums.getObject(i) as COSInteger).longValue() in 0L until originals.size.toLong())
                    val label = nums.getObject(i + 1) as COSDictionary
                    require(label.getInt(COSName.getPDFName("St"), 1) in 1..100_000)
                    require(label.getString(COSName.P, "").length <= 128)
                }
            }
        }
        visit(tree as COSDictionary, 0)
        return catalog.pageLabels.labelsByPageIndices.also { labels ->
            require(labels.size == originals.size && labels.all { it.length <= 256 })
        }
    }

    fun preflight() {
        require(!root.containsKey(COSName.PARENT))
        inspect(root, 0)
        val fields = PdfFlattenEngineWorker.fields(pdf)
        require(!fields.signed) { "Page changes would invalidate a signature or certification" }
        val risks = ActiveContentScrubber.inspect(pdf)
        require(risks.javascript == 0 && risks.launches == 0 && risks.actions == 0 && risks.untrustedUris == 0) {
            "Remove active content before changing pages"
        }

    }

    fun apply(edits: List<PageEdit>) {
        val retained = edits.mapNotNull { it.source }.toSet()
        require(retained.all { it in originals.indices })
        val sameOrder = edits.size == originals.size && edits.indices.all { edits[it].source == it }
        if (sameOrder) {
            for ((i, page) in originals.withIndex()) {
                check()
                page.rotation = (page.rotation + edits[i].degrees) % 360
            }
            return
        }
        require(!catalog.cosObject.containsKey(COSName.STRUCT_TREE_ROOT)) {
            "Cannot remap this document's accessibility structure"
        }
        val oldLabels = labels()
        if (retained.size < originals.size) retainFormFields(pdf, originals, retained, check)
        PageReferences(pdf, originals, retained, check).rewrite()
        retained.forEach { materialize(originals[it]) }
        val rotations = originals.map { it.rotation }
        val used = mutableSetOf<Int>()
        val output = COSArray()
        val newLabels = if (oldLabels == null) null else PDPageLabels(pdf)
        for ((position, edit) in edits.withIndex()) {
            check()
            val index = edit.source
            val page = when {
                index == null -> PDPage(PDRectangle.LETTER)
                used.add(index) -> originals[index]
                else -> {
                    val original = originals[index]
                    require(original.annotations.isEmpty() && !original.cosObject.containsKey(COSName.STRUCT_PARENTS)) {
                        "Cannot duplicate interactive or tagged pages"
                    }
                    // Distinct page dictionary. Static content and resources stay shared in this owner.
                    PDPage(COSDictionary(original.cosObject))
                }
            }
            page.rotation = ((index?.let(rotations::get) ?: 0) + edit.degrees) % 360
            page.cosObject.setItem(COSName.PARENT, root)
            output.add(page.cosObject)
            if (newLabels != null && oldLabels != null) {
                newLabels.setLabelItem(position, PDPageLabelRange().apply {
                    prefix = if (index == null) (position + 1).toString() else oldLabels[index]
                })
            }
        }
        // Do not leak old inherited resources, crop or rotation into explicit blanks.
        for (key in listOf(COSName.RESOURCES, COSName.MEDIA_BOX, COSName.CROP_BOX, COSName.ROTATE, COSName.USER_UNIT)) {
            root.removeItem(key)
        }
        root.setItem(COSName.KIDS, output)
        root.setInt(COSName.COUNT, edits.size)
        if (newLabels != null) catalog.pageLabels = newLabels
        require(pdf.numberOfPages == edits.size)
        // A shared dictionary can retain a removed page's scans without retaining
        // the page itself. Filter only after the final tree and widgets are in place.
        val selection = if (retained.size < originals.size) PageSelectionResources(check) else null
        if (selection != null) RedactionResources.pruneUnused(pdf, selection)
        assertNoDetachedPages(selection)
    }

    fun assertNoDetachedPages(selection: PageSelectionResources? = null) {
        val live = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
        for (page in pdf.pages) require(live.add(page.cosObject) && live.size <= SecurityLimits.MAX_PAGE_COUNT)
        val queue = ArrayDeque<Pair<COSBase, Int>>()
        val visited = Collections.newSetFromMap(IdentityHashMap<COSBase, Boolean>())
        fun enqueue(node: COSBase?, depth: Int) {
            if (node == null || !visited.add(node)) return
            require(visited.size <= SecurityLimits.MAX_GRAPH_NODES && depth <= SecurityLimits.MAX_GRAPH_DEPTH)
            queue.add(node to depth)
        }
        enqueue(pdf.document.trailer, 0)
        while (queue.isNotEmpty()) {
            check()
            val (node, depth) = queue.removeFirst()
            when (node) {
                is COSObject -> enqueue(node.`object`, depth + 1)
                is COSArray -> {
                    require(node.size() <= SecurityLimits.MAX_GRAPH_NODES)
                    for (i in 0 until node.size()) enqueue(node.get(i), depth + 1)
                }
                is COSDictionary -> {
                    require(node.size() <= SecurityLimits.MAX_GRAPH_NODES)
                    require(node !is COSStream || selection?.discarded(node) != true) {
                        "An unsupported reference would retain an unused page resource"
                    }
                    require(node.getCOSName(COSName.TYPE) != COSName.PAGE || node in live) {
                        "An unsupported reference would retain a removed page"
                    }
                    for (key in node.keySet()) enqueue(node.getItem(key), depth + 1)
                }
            }
        }
    }
}
