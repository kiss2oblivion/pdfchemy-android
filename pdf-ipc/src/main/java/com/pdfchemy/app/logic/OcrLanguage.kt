package com.pdfchemy.app.logic

/** Only packaged, verified models are accepted by the isolated OCR worker. */
enum class OcrLanguage(val model: String, val languageTag: String) {
    ENGLISH("eng", "en"),
    FRENCH("fra", "fr"),
    GERMAN("deu", "de"),
    ROMANIAN("ron", "ro"),
    RUSSIAN("rus", "ru"),
    SPANISH("spa", "es");

    companion object {
        fun find(model: String?): OcrLanguage? = entries.firstOrNull { it.model == model }
        fun requireModel(model: String): OcrLanguage =
            requireNotNull(find(model)) { "Unsupported OCR language" }
    }
}
