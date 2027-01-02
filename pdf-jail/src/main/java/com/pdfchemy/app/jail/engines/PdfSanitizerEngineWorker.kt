package com.pdfchemy.app.jail.engines

import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.json.JSONObject
import com.pdfchemy.app.jail.capabilityInput as FileInputStream
import java.io.File
import com.pdfchemy.app.jail.boundedFileOutput

object PdfSanitizerEngineWorker {
    fun audit(sourceFd: ParcelFileDescriptor): String = inspect(sourceFd, reader = false)

    fun inspectReader(sourceFd: ParcelFileDescriptor): String = inspect(sourceFd, reader = true)

    private fun inspect(sourceFd: ParcelFileDescriptor, reader: Boolean): String {
        fun respond(audit: JSONObject, clean: PDDocument? = null): String {
            if (!reader) return audit.toString()
            val envelope = JSONObject().put("audit", audit)
            if (clean == null) return envelope.put("mode", "blocked").toString()
            // Never send a large outline through Binder. The ordinary FD operation
            // remains available after the host has checked the audit and native count.
            val navigation = try {
                PdfOutlineReaderWorker.navigation(clean)
            } catch (cancelled: java.util.concurrent.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Optional navigation may be malformed. Preserve the existing separate
                // lookup. readReaderDocument still rejects any scratch failure.
                return envelope.put("mode", "deferred").toString()
            }
            val result = envelope.put("mode", "inline").put("navigation", navigation).toString()
            if (result.length <= com.pdfchemy.app.logic.ReaderInspectionContract.MAX_INLINE_CHARS) return result
            envelope.remove("navigation")
            return envelope.put("mode", "deferred").toString()
        }
        return try {
            readReaderDocument(sourceFd) { document ->
                val f = ActiveContentScrubber.inspect(document)
                val metadata = PdfPrivacyCleanup.hasMetadata(document)
                val executableThreats = f.javascript + f.launches + f.actions + f.untrustedUris
                val encrypted = document.isEncrypted
                val clean = executableThreats == 0 && !encrypted
                val report = JSONObject().put("threatsFound", if (encrypted) maxOf(1, executableThreats) else executableThreats)
                    .put("isClean", clean).put("jsCount", f.javascript).put("launchActionsCount", f.launches)
                    .put("otherActionsCount", f.actions).put("untrustedUriCount", f.untrustedUris)
                    .put("attachmentCount", f.attachments).put("uriCount", f.uris)
                    .put("hasMetadata", metadata).put("isEncrypted", encrypted).put("parseFailed", false)
                respond(report, if (clean) document else null)
            }
        } catch (cancelled: java.util.concurrent.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            val encrypted = e is InvalidPasswordException
            respond(JSONObject().put("threatsFound", 1).put("isClean", false)
                .put("jsCount", 0).put("launchActionsCount", 0).put("otherActionsCount", 0)
                .put("untrustedUriCount", 0).put("attachmentCount", 0).put("uriCount", 0)
                .put("hasMetadata", false).put("isEncrypted", encrypted).put("parseFailed", !encrypted))
        }
    }

    fun sanitize(sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor, paramsJson: String): String {
        val p = JSONObject(paramsJson)
        val purgeJs = p.optBoolean("purgeJs", true)
        val purgeActions = p.optBoolean("purgeActions", true)
        val purgeAttachments = p.optBoolean("purgeAttachments", true)
        val purgeMetadata = p.optBoolean("purgeMetadata", true)
        val scratch = com.pdfchemy.app.jail.JailScratch.createTempFile("sanitized_", ".pdf")
        try {
            val removed = FileInputStream(sourceFd.fileDescriptor).use { PDDocument.load(it, com.pdfchemy.app.jail.JailMemory.settings()) }.use { document ->
                val findings = cleanDocument(document, purgeJs, purgeActions, purgeMetadata, purgeAttachments)
                boundedFileOutput(scratch).use { document.save(it) }
                findings.selected(purgeJs, purgeActions, purgeAttachments)
            }
            com.pdfchemy.app.jail.CapabilityIo.input(scratch).use { PDDocument.load(it, com.pdfchemy.app.jail.JailMemory.settings()) }.use { document ->
                validateCleanDocument(document, purgeJs, purgeActions, purgeMetadata, purgeAttachments)
            }
            boundedFileOutput(targetFd.fileDescriptor).use { output -> com.pdfchemy.app.jail.CapabilityIo.input(scratch).use { it.copyTo(output) } }
            return JSONObject().put("isSuccess", true).put("threatsRemoved", removed.total).put("jsRemoved", removed.javascript)
                .put("actionsRemoved", removed.launches + removed.actions + removed.untrustedUris + removed.uris).put("attachmentsRemoved", removed.attachments).put("metadataRemoved", purgeMetadata).toString()
        } finally { scratch.delete() }
    }
    /** Shared by the FD worker and saved-document regressions; counts precede removal. */
    internal fun cleanDocument(document: PDDocument, purgeJs: Boolean, purgeActions: Boolean,
                               purgeMetadata: Boolean, purgeAttachments: Boolean): ActiveContentScrubber.Findings {
        val findings = ActiveContentScrubber.inspect(document)
        // Capture all selected private identities together before any carrier links are severed.
        PdfPrivacyCleanup.removeSelected(document, purgeMetadata, purgeAttachments)
        ActiveContentScrubber.inspect(document, true, purgeJs, purgeActions, purgeAttachments)
        return findings
    }

    internal fun validateCleanDocument(document: PDDocument, purgeJs: Boolean, purgeActions: Boolean,
                                       purgeMetadata: Boolean, purgeAttachments: Boolean) {
        require(ActiveContentScrubber.inspect(document).selected(purgeJs, purgeActions, purgeAttachments).total == 0) { "Prohibited carriers survived sanitization" }
        if (purgeMetadata) require(!PdfPrivacyCleanup.hasMetadata(document)) { "Metadata survived sanitization" }
        if (purgeAttachments) require(!PdfPrivacyCleanup.hasAttachmentPayloads(document)) { "Attachment payload survived sanitization" }
    }
}
