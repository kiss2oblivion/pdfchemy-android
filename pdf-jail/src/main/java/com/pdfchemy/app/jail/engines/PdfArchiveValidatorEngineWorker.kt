package com.pdfchemy.app.jail.engines

import android.os.ParcelFileDescriptor
import android.util.Xml
import com.pdfchemy.app.jail.CapabilityIo
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDMetadata
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.util.Collections
import java.util.IdentityHashMap

object PdfArchiveValidatorEngineWorker {
    fun inspectPdfACompliance(sourceFd: ParcelFileDescriptor): String =
        CapabilityIo.input(sourceFd.fileDescriptor).use { input ->
            PDDocument.load(input, JailMemory.settings()).use(::inspectPreliminaryChecks)
        }

    /** Presence checks only. None establishes ISO 19005 conformance. */
    internal fun inspectPreliminaryChecks(document: PDDocument): String {
        require(document.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT) { "Invalid PDF page count" }
        val checks = JSONArray()
        fun check(rule: String, passed: Boolean, details: String) {
            checks.put(JSONObject().put("rule", rule).put("isPassed", passed)
                .put("details", details).put("severity", if (passed) "INFO" else "WARNING"))
        }
        check("Encryption", !document.isEncrypted,
            if (document.isEncrypted) "Encryption is present" else "No encryption found in this check")
        val profiles = document.documentCatalog.outputIntents.mapNotNull {
            (it.cosObject as? COSDictionary)?.getDictionaryObject(COSName.getPDFName("DestOutputProfile")) as? COSStream
        }
        val profilePresent = profiles.isNotEmpty()
        check("Output profile stream", profilePresent,
            if (profilePresent) "Profile stream present; profile contents and color use are not validated"
            else "No embedded output profile stream found")
        val metadata = document.documentCatalog.metadata
        val metadataPresent = metadata != null
        check("Metadata stream", metadataPresent,
            if (metadataPresent) "Metadata stream present; XMP schema and PDF/A declarations are not validated"
            else "No metadata stream found")
        var totalFonts = 0
        var embeddedFonts = 0
        val seen = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
        for (page in document.pages) {
            val resources = page.resources ?: continue
            for (name in resources.fontNames) {
                val font = resources.getFont(name) ?: continue
                if (seen.add(font.cosObject)) {
                    totalFonts++
                    if (font.isEmbedded) embeddedFonts++
                }
            }
        }
        check("Referenced page-font embedding", totalFonts == embeddedFonts,
            "$embeddedFonts of $totalFonts checked page fonts report embedding; font programs and nested resources are not validated")
        // Read dictionary entries directly: convenience getters may create empty action dictionaries.
        val catalog = document.documentCatalog.cosObject
        val names = catalog.getDictionaryObject(COSName.getPDFName("Names")) as? COSDictionary
        val hasCatalogActions = catalog.getDictionaryObject(COSName.getPDFName("OpenAction")) != null ||
            catalog.getDictionaryObject(COSName.getPDFName("AA")) != null ||
            names?.getDictionaryObject(COSName.getPDFName("JavaScript")) != null
        check("Catalog action entries", !hasCatalogActions,
            if (hasCatalogActions) "Catalog action entries found; full validation is required"
            else "No catalog action entries found in this preliminary check")
        // Keep the original presence-check score compatible with existing callers.
        val score = (0 until checks.length()).count { checks.getJSONObject(it).getBoolean("isPassed") } * 100 / checks.length()
        if (profilePresent) {
            val plausibleProfile = profiles.take(16).any(::hasIccSignature)
            check("ICC profile header", plausibleProfile,
                if (plausibleProfile) "An output profile has an ICC header. Profile tags and color spaces require full validation."
                else "No recognizable ICC header in the first 16 embedded output profiles.")
        }
        if (metadata != null) {
            val claim = readXmpDeclaration(metadata)
            check("PDF/A identification in XMP", claim != null,
                if (claim == null) "No recognizable PDF/A identification in the inspected XMP."
                else "XMP declares $claim. This is the document's declaration and remains unverified.")
        }
        val nested = checkFormFonts(document, seen)
        if (nested.foundForms || nested.incomplete) {
            check("Form XObject fonts", nested.total == nested.embedded && !nested.incomplete,
                "${nested.embedded} of ${nested.total} additional fonts in form resources report embedding." +
                    if (nested.incomplete) " Form traversal exceeded its inspection limit." else "")
        }
        return JSONObject()
            .put("pdfaVersionDetected", "Unknown (not certified)")
            .put("complianceScore", score) // Legacy limited-check pass rate only.
            .put("checks", checks)
            .put("isCompliant", false)
            .put("certificationStatus", "NOT_CERTIFIED")
            .put("assessmentScope", "PRELIMINARY_PDF_A_CHECKS")
            .toString()
    }

    private fun hasIccSignature(profile: COSStream): Boolean = try {
        profile.createInputStream().use { stream ->
            val header = ByteArray(128)
            var offset = 0
            while (offset < header.size) {
                val count = stream.read(header, offset, header.size - offset)
                if (count <= 0) break
                offset += count
            }
            offset == header.size && header.copyOfRange(36, 40).decodeToString() == "acsp" &&
                java.nio.ByteBuffer.wrap(header).int >= header.size
        }
    } catch (_: Exception) {
        false
    }

    private fun readXmpDeclaration(metadata: PDMetadata): String? {
        return try {
            val packetLimit = 128 * 1024
            val packet = metadata.createInputStream().use { stream ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    if (read > packetLimit - output.size()) return null
                    output.write(buffer, 0, read)
                }
                output.toByteArray()
            }
            val parser = Xml.newPullParser()
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
            parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
            parser.setInput(ByteArrayInputStream(packet), null)
            var rdfDepth = -1
            val parts = mutableSetOf<String>()
            val levels = mutableSetOf<String>()
            fun putProperty(name: String, value: String) {
                val normalized = value.trim().uppercase(java.util.Locale.ROOT)
                if (name == "part") parts.add(normalized)
                if (name == "conformance") levels.add(normalized)
            }
            while (true) {
                when (parser.nextToken()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> return null
                    XmlPullParser.START_TAG -> {
                        if (parser.depth > 64) return null
                        if (parser.namespace == RDF_NAMESPACE && parser.name == "RDF") rdfDepth = parser.depth
                        if (rdfDepth < 0 || parser.depth <= rdfDepth) continue
                        if (parser.namespace == RDF_NAMESPACE && parser.name == "Description") {
                            for (i in 0 until parser.attributeCount) {
                                if (parser.getAttributeNamespace(i) == PDF_A_NAMESPACE) {
                                    putProperty(parser.getAttributeName(i), parser.getAttributeValue(i))
                                }
                            }
                        }
                        if (parser.namespace == PDF_A_NAMESPACE && parser.name in setOf("part", "conformance")) {
                            val property = parser.name
                            val token = parser.nextToken()
                            if (token != XmlPullParser.TEXT && token != XmlPullParser.CDSECT) return null
                            val value = parser.text
                            if (parser.nextToken() != XmlPullParser.END_TAG) return null
                            putProperty(property, value)
                        }
                    }
                    XmlPullParser.END_TAG -> if (parser.depth == rdfDepth) rdfDepth = -1
                }
            }
            val part = parts.singleOrNull() ?: return null
            val level = levels.singleOrNull().orEmpty()
            if (levels.size > 1) return null
            val supported = when (part) {
                "1" -> level in setOf("A", "B")
                "2", "3" -> level in setOf("A", "B", "U")
                "4" -> level in setOf("", "E", "F")
                else -> false
            }
            if (supported) "PDF/A-$part$level" else null
        } catch (_: Exception) {
            null
        }
    }

    private const val RDF_NAMESPACE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
    private const val PDF_A_NAMESPACE = "http://www.aiim.org/pdfa/ns/id/"

    private data class FormFonts(val foundForms: Boolean, val total: Int, val embedded: Int, val incomplete: Boolean)

    private fun checkFormFonts(document: PDDocument, seenFonts: MutableSet<COSDictionary>): FormFonts {
        val visited = Collections.newSetFromMap(IdentityHashMap<COSDictionary, Boolean>())
        val pending = ArrayDeque<Pair<PDResources, Boolean>>()
        for (page in document.pages) page.resources?.let { pending.addLast(it to false) }
        var found = false
        var total = 0
        var embedded = 0
        var remainingReferences = 50_000
        while (pending.isNotEmpty()) {
            val (resources, insideForm) = pending.removeLast()
            if (!visited.add(resources.cosObject)) continue
            if (insideForm) {
                for (name in resources.fontNames) {
                    if (--remainingReferences < 0) return FormFonts(found, total, embedded, true)
                    val font = resources.getFont(name) ?: continue
                    if (seenFonts.add(font.cosObject)) {
                        total++
                        if (font.isEmbedded) embedded++
                    }
                }
            }
            val xObjects = resources.cosObject.getDictionaryObject(COSName.XOBJECT) as? COSDictionary ?: continue
            for (name in xObjects.keySet()) {
                if (--remainingReferences < 0) return FormFonts(found, total, embedded, true)
                val form = xObjects.getDictionaryObject(name) as? COSDictionary ?: continue
                if (form.getCOSName(COSName.SUBTYPE) != COSName.FORM) continue
                found = true
                val inner = form.getDictionaryObject(COSName.RESOURCES) as? COSDictionary ?: continue
                if (inner !in visited) pending.addLast(PDResources(inner) to true)
            }
        }
        return FormFonts(found, total, embedded, false)
    }

    fun convertToPdfA(sourceFd: ParcelFileDescriptor, destFd: ParcelFileDescriptor): String {
        // Metadata tagging is not conversion. Do not access either capability or create output.
        throw UnsupportedOperationException("PDF/A conversion is not supported by the local engine")
    }
}
