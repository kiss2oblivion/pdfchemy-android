package com.pdfchemy.app.jail.ocr

import android.content.Context
import com.pdfchemy.app.logic.OcrLanguage

/**
 * Factory providing the active OcrBackend implementation for the isolated jail service.
 */
object OcrBackendFactory {
    fun create(context: Context, language: OcrLanguage): OcrBackend {
        return TesseractOcrBackend(context, language.model)
    }
}
