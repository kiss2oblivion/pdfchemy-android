package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import java.util.Collections
import java.util.IdentityHashMap

/** Retained pages keep their original COS identity. A duplicate never takes over a destination. */
internal class PageReferences(
    private val pdf: PDDocument,
    private val pages: List<PDPage>,
    private val retained: Set<Int>,
    private val check: () -> Unit
) {
    private val catalog = pdf.documentCatalog
    private val original = IdentityHashMap<COSDictionary, Int>().apply {
        pages.forEachIndexed { index, page -> require(put(page.cosObject, index) == null) }
    }
    private val names = mutableMapOf<String, Int>()
    private val seen = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
    private var budget = SecurityLimits.MAX_GRAPH_NODES

    private fun visit(node: COSDictionary, depth: Int) {
        check()
        require(depth <= SecurityLimits.MAX_GRAPH_DEPTH && --budget >= 0 && seen.add(node)) {
            "Cyclic or excessive document navigation tree"
        }
    }

    private fun targetPage(raw: COSBase, named: Boolean = true): Int {
        require(--budget >= 0)
        val value = if (raw is COSDictionary) raw.getDictionaryObject(COSName.D) else raw
        return when (value) {
            is COSArray -> {
                require(value.size() in 2..8)
                val page = value.getObject(0)
                val index = when (page) {
                    is COSDictionary -> requireNotNull(original[page]) { "Detached page destination" }
                    is COSInteger -> {
                        val number = page.longValue()
                        require(number in 0L until pages.size.toLong())
                        number.toInt().also { value.set(0, pages[it].cosObject) }
                    }
                    else -> error("Malformed internal page destination")
                }
                index
            }
            is COSName -> if (named) names[value.name] ?: -1 else error("Indirect named destination")
            is COSString -> if (named) names[value.string] ?: -1 else error("Indirect named destination")
            else -> error("Unsupported internal page destination")
        }
    }

    private fun destination(raw: COSBase) = targetPage(raw) in retained

    /** Only top-level chapter entries define split boundaries. Named targets use the same
     * bounded lookup as retained links. Missing destinations cannot silently merge chapters. */
    fun chapterStarts(): List<Int> {
        rewriteNames()
        val starts = sortedSetOf<Int>()
        var item = catalog.documentOutline?.firstChild
        while (item != null) {
            val node = item.cosObject
            visit(node, 0)
            val action = node.getDictionaryObject(COSName.A)
            val dest = node.getDictionaryObject(COSName.DEST)
            if (dest != null || action != null) {
                require(action == null || (dest == null && action is COSDictionary &&
                    action.getNameAsString(COSName.S) == "GoTo")) { "Unsupported chapter action" }
                val index = targetPage(dest ?: requireNotNull(action))
                require(index in retained) { "Unresolved chapter target" }
                starts.add(index)
            }
            item = item.nextSibling
        }
        require(starts.isNotEmpty()) { "No top-level chapter destinations" }
        starts.add(0)
        require(starts.size <= SecurityLimits.MAX_BATCH_FDS) { "Too many chapter outputs" }
        return starts.toList()
    }

    private fun nameTree(node: COSDictionary, depth: Int) {
        visit(node, depth)
        val pairs = node.getDictionaryObject(COSName.NAMES)
        val children = node.getDictionaryObject(COSName.KIDS)
        if (pairs != null) {
            require(pairs is COSArray && children == null && pairs.size() % 2 == 0 && pairs.size() <= budget)
            for (i in 0 until pairs.size() step 2) {
                val key = pairs.getObject(i) as COSString
                val index = targetPage(pairs.getObject(i + 1), false)
                require(names.put(key.string, index) == null)
                if (index in retained) {
                    keptNames.add(key)
                    keptNames.add(pairs.get(i + 1))
                }
            }
        } else {
            require(children is COSArray && children.size() <= budget)
            for (i in 0 until children.size()) nameTree(children.getObject(i) as COSDictionary, depth + 1)
        }
    }

    private val keptNames = COSArray()

    private fun rewriteNames() {
        val legacy = catalog.cosObject.getDictionaryObject(COSName.DESTS)
        if (legacy != null) {
            require(legacy is COSDictionary && legacy.size() <= budget)
            for (key in legacy.keySet().toList()) {
                val index = targetPage(legacy.getDictionaryObject(key), false)
                names[key.name] = index
                if (index !in retained) legacy.removeItem(key)
            }
        }
        val dictionary = catalog.cosObject.getDictionaryObject(COSName.NAMES) ?: return
        require(dictionary is COSDictionary)
        val tree = dictionary.getDictionaryObject(COSName.DESTS) ?: return
        nameTree(tree as COSDictionary, 0)
        require(keptNames.size() <= SecurityLimits.MAX_GRAPH_NODES)
        if (keptNames.size() == 0) dictionary.removeItem(COSName.DESTS)
        else dictionary.setItem(COSName.DESTS, COSDictionary().apply { setItem(COSName.NAMES, keptNames) })
    }

    private fun keepTarget(item: COSDictionary): Boolean {
        val dest = item.getDictionaryObject(COSName.DEST)
        val action = item.getDictionaryObject(COSName.A)
        if (dest != null) {
            require(action == null) { "Ambiguous link" }
            return destination(dest)
        }
        if (action == null) return true
        require(action is COSDictionary)
        return action.getNameAsString(COSName.S) != "GoTo" || destination(action)
    }

    private fun bookmarks(source: PDOutlineNode, target: PDOutlineNode, depth: Int) {
        var current = source.firstChild
        while (current != null) {
            val item = current
            visit(item.cosObject, depth)
            if (keepTarget(item.cosObject)) {
                val copy = COSDictionary(item.cosObject)
                for (key in listOf(COSName.PARENT, COSName.NEXT, COSName.PREV, COSName.FIRST, COSName.LAST, COSName.COUNT)) {
                    copy.removeItem(key)
                }
                val child = PDOutlineItem(copy)
                target.addLast(child)
                bookmarks(item, child, depth + 1)
                if (item.isNodeOpen) child.openNode()
            } else {
                // A surviving child is promoted when its parent points at a removed page.
                bookmarks(item, target, depth + 1)
            }
            current = item.nextSibling
        }
    }

    fun rewrite() {
        rewriteNames()
        val open = catalog.cosObject.getDictionaryObject(COSName.OPEN_ACTION)
        if (open != null && (open !is COSDictionary || open.getNameAsString(COSName.S) == "GoTo") &&
            !destination(open)) catalog.cosObject.removeItem(COSName.OPEN_ACTION)
        catalog.documentOutline?.let { existing ->
            val root = PDDocumentOutline()
            bookmarks(existing, root, 0)
            if (root.firstChild == null) catalog.cosObject.removeItem(COSName.OUTLINES)
            else catalog.documentOutline = root
        }
        for (index in retained) {
            check()
            val page = pages[index]
            val raw = page.cosObject.getDictionaryObject(COSName.ANNOTS) ?: continue
            require(raw is COSArray && raw.size() <= budget)
            budget -= raw.size()
            val kept = COSArray()
            for (i in 0 until raw.size()) {
                val item = raw.getObject(i) as COSDictionary
                if (item.getNameAsString(COSName.SUBTYPE) != "Link" || keepTarget(item)) kept.add(raw.get(i))
            }
            if (kept.size() != raw.size()) page.cosObject.setItem(COSName.ANNOTS, kept)
        }
    }
}
