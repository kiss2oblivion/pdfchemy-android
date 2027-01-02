package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri

import com.pdfchemy.app.utils.AppLogger
import com.pdfchemy.app.jail.OcrOptions

object PdfOcrEngine {

    suspend fun createSearchablePdf(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        options: OcrOptions = OcrOptions(language = OcrLanguagePreference.get(context).model),
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
        onSaving: () -> Unit = {}
    ): OcrOutputContract? {
        return try {
            PdfGateway.executeOcr(context, sourceUri, destUri, options) { event ->
                if (event.saving) onSaving() else onProgress(event.completed, event.total)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (page: OcrPageFailure) {
            throw page
        } catch (e: Exception) {
            AppLogger.e("OCR export failed (${e.javaClass.simpleName})")
            null
        }
    }
}
