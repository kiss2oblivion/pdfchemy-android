package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri

import com.pdfchemy.app.utils.AppLogger
import com.pdfchemy.app.utils.FileUtils

data class RepairDiagnostic(
    val hasValidHeader: Boolean = false,
    val hasValidEof: Boolean = false,
    val recoveredPages: Int = 0,
    val isEncrypted: Boolean = false,
    val pageTreeReadable: Boolean = false,
    val issueSummary: String = "",
    val stageSummary: String = ""
)

data class RepairResult(
    val sourcePages: Int,
    val recoveredPages: Int,
    val headerRestored: Boolean,
    val eofRestored: Boolean,
    val rebuildVerified: Boolean,
    val pageChecks: String
) {
    val readable get() = pageChecks.count { it == 'R' }
    val damaged get() = pageChecks.count { it == 'D' }
    val unverified get() = pageChecks.count { it == 'U' }
    val failed get() = pageChecks.count { it == 'F' }
    val missing get() = (sourcePages - recoveredPages).coerceAtLeast(0)
    val partial get() = readable != recoveredPages || sourcePages != recoveredPages
}

object PdfRepairEngine {

    suspend fun diagnosePdf(
        context: Context,
        pdfUri: Uri
    ): Result<RepairDiagnostic> {
        try {
            val fileSize = FileUtils.getFileSize(context, pdfUri)
            if (fileSize > 100 * 1024 * 1024) {
                return Result.failure(IllegalStateException("File is too large to repair (exceeds 100MB limit)"))
            }

            val contract = PdfGateway.executeEngineTyped<RepairDiagnoseContract>(
                context,
                "REPAIR_DIAGNOSE",
                pdfUri,
                null,
                "{}"
            )

            return Result.success(
                RepairDiagnostic(
                    hasValidHeader = contract.hasValidHeader,
                    hasValidEof = contract.hasValidEof,
                    recoveredPages = contract.recoveredPages,
                    isEncrypted = contract.isEncrypted,
                    pageTreeReadable = contract.pageTreeReadable,
                    issueSummary = contract.issueSummary,
                    stageSummary = contract.stageSummary
                )
            )
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            AppLogger.e("PdfRepairEngine: Error diagnosing PDF", e)
            return Result.failure(e)
        }
    }

    suspend fun repairPdf(
        context: Context,
        sourcePdfUri: Uri,
        destPdfUri: Uri
    ): Result<RepairResult> {
        try {
            val fileSize = FileUtils.getFileSize(context, sourcePdfUri)
            if (fileSize > 100 * 1024 * 1024) {
                return Result.failure(IllegalStateException("File is too large to repair (exceeds 100MB limit)"))
            }

            val contract = PdfGateway.executeEngineTyped<RepairApplyContract>(
                context,
                "REPAIR_APPLY",
                sourcePdfUri,
                destPdfUri,
                "{}"
            )

            return Result.success(RepairResult(
                sourcePages = contract.sourcePages,
                recoveredPages = contract.recoveredPages,
                headerRestored = contract.headerRestored,
                eofRestored = contract.eofRestored,
                rebuildVerified = contract.rebuildVerified,
                pageChecks = contract.pageChecks
            ))
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            AppLogger.e("PdfRepairEngine: Error repairing PDF", e)
            return Result.failure(e)
        }
    }
}
