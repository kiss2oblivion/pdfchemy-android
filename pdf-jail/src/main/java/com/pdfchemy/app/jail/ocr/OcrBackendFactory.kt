package com.pdfchemy.app.jail.ocr

import android.content.Context
import com.pdfchemy.app.jail.OcrOptions

/**
 * Factory providing the active OcrBackend implementation for the isolated jail service.
 */
object OcrBackendFactory {
    fun create(context: Context, language: String = OcrOptions.DEFAULT_LANGUAGE): OcrBackend {
        return TesseractOcrBackend(context, language)
    }
}
