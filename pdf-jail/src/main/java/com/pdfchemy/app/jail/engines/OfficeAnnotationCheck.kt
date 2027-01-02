package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSInteger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDPage

/**
 * Page content streams exclude annotations. Android's page renderer can also omit
 * those appearances, so switching to page pictures cannot safely resolve an overlay.
 * Inspect raw entries before PDFBox can skip an unrecognized annotation subtype.
 */
internal class OfficeAnnotationCheck(private val checkActive: () -> Unit) {
    private var remaining = SecurityLimits.MAX_GRAPH_NODES

    fun inspect(page: PDPage) {
        val array = page.cosObject.getDictionaryObject(COSName.ANNOTS) ?: return
        require(array is COSArray && array.size() <= remaining) { "Invalid or excessive PDF annotations" }
        remaining -= array.size()
        for (index in 0 until array.size()) {
            checkActive()
            val entry = array.getObject(index) as? COSDictionary ?: error("Invalid annotation")
            val subtype = entry.getDictionaryObject(COSName.SUBTYPE) as? COSName ?: error("Missing annotation type")
            require(subtype.name != "Redact") {
                "This PDF has unapplied redactions. Apply redaction to a separate copy before exporting."
            }
            val flags = entry.getDictionaryObject(COSName.F)
            require(flags == null || flags is COSInteger) { "Invalid annotation flags" }
            // An ordinary link is navigational. A custom appearance can conceal text
            // or images, including on a print-only layer or a widget.
            require(subtype.name == "Link" && !entry.containsKey(COSName.AP) && !entry.containsKey(COSName.OC)) {
                "Cannot preserve this annotation or form appearance. Check a flattened copy before exporting. Flattening is not redaction."
            }
        }
    }
}
