package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.contentstream.PDContentStream
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDResources
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Collections
import java.util.IdentityHashMap

/** One output owner. A retained page may inherit the scans of every page in the source. */
internal class PageSelectionResources(private val check: () -> Unit) {
    private val fontsChecked = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
    private val inspected = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
    private val candidates = Collections.newSetFromMap(IdentityHashMap<COSStream, Boolean>())
    private val invoked = Collections.newSetFromMap(IdentityHashMap<COSStream, Boolean>())
    private var entries = SecurityLimits.MAX_GRAPH_NODES
    private var bytes = SecurityLimits.MAX_OUTPUT_BYTES
    private var tokens = 2_000_000

    // Stream operators instead of collecting the entire token list. Contents arrays share
    // an operand stack, and a resource-less form uses the invoking resource scope.
    fun read(content: PDContentStream, accept: (Any) -> Unit) {
        check()
        val limited = object : FilterInputStream(content.contents) {
            private var remaining = SecurityLimits.MAX_PARSER_MEMORY_BYTES
            private fun charge(n: Int) {
                if (n <= 0) return
                bytes -= n
                remaining -= n
                require(bytes >= 0 && remaining >= 0) { "Page resource stream limit exceeded" }
                if (remaining / 16384 != (remaining + n) / 16384) check()
            }
            override fun read(): Int = super.read().also { if (it >= 0) charge(1) }
            override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also(::charge)
        }
        limited.use {
            val parser = PDFStreamParser(object : PDContentStream by content {
                override fun getContents(): InputStream = limited
            })
            while (true) {
                val token = parser.parseNextToken() ?: break
                require(--tokens >= 0) { "Page resource token limit exceeded" }
                if (tokens % 256 == 0) check()
                accept(token)
            }
        }
    }

    /** Preserve unrelated resources, including implicit font and color dependencies.
     * Never edit a shared dictionary in place. */
    fun select(resources: PDResources, used: COSDictionary): PDResources {
        check()
        val source = resources.cosObject
        val raw = source.getDictionaryObject(COSName.XOBJECT) ?: return resources
        require(raw is COSDictionary && raw !is COSStream) { "Invalid XObject dictionary" }
        if (inspected.add(raw)) {
            entries -= raw.size()
            require(entries >= 0) { "Page resource graph limit exceeded" }
            for (name in raw.keySet()) {
                if (candidates.size % 256 == 0) check()
                val stream = raw.getDictionaryObject(name) as? COSStream ?: error("Invalid XObject")
                candidates.add(stream)
            }
        }
        val kept = used.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
        for (name in kept?.keySet().orEmpty()) invoked.add(raw.getDictionaryObject(name) as COSStream)
        if (raw.size() == (kept?.size() ?: 0)) return resources

        // A Type 3 glyph without private resources may paint an image by page-local
        // name. Its char procedures are not page operators, so do not guess here.
        val fonts = source.getDictionaryObject(COSName.FONT) as? COSDictionary
        if (fonts != null && fontsChecked.add(fonts)) {
            entries -= fonts.size()
            require(entries >= 0) { "Page resource graph limit exceeded" }
            for (name in fonts.keySet()) {
                val font = fonts.getDictionaryObject(name) as? COSDictionary ?: continue
                require(font.getCOSName(COSName.SUBTYPE) != COSName.TYPE3 ||
                    font.getDictionaryObject(COSName.RESOURCES) is COSDictionary) {
                    "Cannot safely separate inherited Type 3 resources"
                }
            }
        }
        return PDResources(COSDictionary(source).apply {
            if (kept == null) removeItem(COSName.XOBJECT) else setItem(COSName.XOBJECT, kept)
        })
    }

    // An alternate reference such as a catalog default resource can still retain
    // a discarded scan. Only categorise it after all retained scopes have been read.
    fun discarded(stream: COSStream) = stream in candidates && stream !in invoked
}
