package com.pdfchemy.app.logic

import android.content.Context
import android.content.SharedPreferences

internal object OcrLanguagePreference {
    const val KEY = "ocr_language"

    fun preferences(context: Context): SharedPreferences =
        context.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)

    fun get(context: Context): OcrLanguage =
        OcrLanguage.find(preferences(context).getString(KEY, null)) ?: OcrLanguage.ENGLISH

    fun save(context: Context, language: OcrLanguage) {
        preferences(context).edit().putString(KEY, language.model).apply()
    }
}
