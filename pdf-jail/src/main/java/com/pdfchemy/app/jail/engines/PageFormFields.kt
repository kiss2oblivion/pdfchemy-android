package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import java.util.IdentityHashMap

/** Prune only widgets on deleted pages and field branches left without a widget. */
internal fun retainFormFields(
    pdf: PDDocument,
    pages: List<PDPage>,
    retained: Set<Int>,
    check: () -> Unit
) {
    val catalog = pdf.documentCatalog
    val form = catalog.getAcroForm(null) ?: return
    val owners = IdentityHashMap<COSDictionary, Int>()
    var remaining = SecurityLimits.MAX_GRAPH_NODES
    pages.forEachIndexed { index, page ->
        check()
        val raw = page.cosObject.getDictionaryObject(COSName.ANNOTS) ?: return@forEachIndexed
        require(raw is COSArray && raw.size() <= remaining)
        remaining -= raw.size()
        for (i in 0 until raw.size()) {
            val item = raw.getObject(i) as COSDictionary
            if (item.getCOSName(COSName.SUBTYPE) == COSName.WIDGET) {
                val pointer = item.getDictionaryObject(COSName.P)
                require(pointer == null || pointer === page.cosObject)
                require(owners.put(item, index) == null) { "A widget belongs to more than one page" }
            }
        }
    }
    val seen = IdentityHashMap<COSDictionary, Boolean>()
    fun filter(nodes: COSArray, depth: Int): COSArray {
        require(depth <= SecurityLimits.MAX_GRAPH_DEPTH && nodes.size() <= SecurityLimits.MAX_GRAPH_NODES)
        val result = COSArray()
        for (i in 0 until nodes.size()) {
            check()
            val node = nodes.getObject(i) as COSDictionary
            require(seen.put(node, true) == null && seen.size <= SecurityLimits.MAX_GRAPH_NODES)
            val children = node.getDictionaryObject(COSName.KIDS)
            if (children != null) {
                require(children is COSArray && children.size() > 0)
                val kept = filter(children, depth + 1)
                if (kept.size() == 0) continue
                node.setItem(COSName.KIDS, kept)
            } else {
                val page = requireNotNull(owners.remove(node)) { "Unplaced field cannot be assigned to an output page" }
                if (page !in retained) continue
            }
            result.add(nodes.get(i))
        }
        return result
    }
    val roots = form.cosObject.getDictionaryObject(COSName.FIELDS) as COSArray
    val retainedRoots = filter(roots, 0)
    require(owners.isEmpty()) { "Unmapped form widget" }
    if (retainedRoots.size() == 0) catalog.cosObject.removeItem(COSName.ACRO_FORM)
    else form.cosObject.setItem(COSName.FIELDS, retainedRoots)
}
