package com.pdfchemy.app.ui

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.R
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ReleaseLocalizationTest {
    private fun context(tag: String): Context {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val configuration = Configuration(app.resources.configuration)
        configuration.setLocales(LocaleList(Locale.forLanguageTag(tag)))
        return app.createConfigurationContext(configuration)
    }

    @Test fun defaultViewerHelpUsesRealLineBreaks() {
        val help = context("en").getString(R.string.settings_default_pdf_dialog_body)
        assertTrue("Instructions must have paragraph and step breaks", help.count { it == '\n' } >= 6)
        assertFalse("Escaped newlines must not appear to users", help.contains("\\n"))
        assertFalse("Escaped quotes must not appear to users", help.contains("\\\""))
    }

    @Test fun ocrDialogShowsOnlyValidatedCountsInEveryLocale() {
        val options = com.pdfchemy.app.jail.OcrOptions(pageRange = "2-4,6-7")
        val report = com.pdfchemy.app.logic.OcrPageFailure.validated("SAENSFUS", options)
        val state = MainViewModel.UiState.Error("private input", ocrReport = report)
        val fallback = MainViewModel.UiState.Error("private input")
        val english = ErrorPresentation.message(context("en"), state)
        for (tag in listOf("en", "de", "fr", "es", "it", "pt", "pt-BR", "nl", "ro", "pl", "tr", "ru", "hi", "id", "ar", "vi", "th", "ja", "ko", "zh-CN", "zh-TW")) {
            val localized = context(tag)
            val actual = ErrorPresentation.message(localized, state)
            val progress = localized.getString(R.string.ocr_pages_completed, 1, 3)
            assertFalse("Unexpected raw message for $tag", actual.contains("private input") ||
                ErrorPresentation.message(localized, fallback).contains("private input"))
            assertTrue("Missing OCR message for $tag", tag == "en" || actual != english)
            assertFalse(actual.contains("%") || progress.contains("%") || progress.contains("Recognized"))
            assertTrue(actual.lines().size == 7)
            val counts = actual.filter { it.isDigit() }.map { it.digitToInt() }
            assertTrue("Wrong page or counts for $tag", counts == listOf(6, 1, 1, 1, 1, 1, 3))
        }
    }

    @Test fun localizedReleaseMessagesResolveAndFormat() {
        val englishTitle = context("en").getString(R.string.settings_default_pdf_app)
        for (tag in listOf("de", "fr", "es", "it", "pt", "pt-BR", "nl", "ro", "pl", "tr", "ru", "hi", "id", "ar", "vi", "th", "ja", "ko", "zh-CN", "zh-TW")) {
            val localized = context(tag)
            assertFalse("Missing viewer translation for $tag", localized.getString(R.string.settings_default_pdf_app) == englishTitle)
            val help = localized.getString(R.string.settings_default_pdf_dialog_body)
            assertTrue("Instructions have no line breaks for $tag", help.count { it == '\n' } >= 6)
            assertFalse("Literal newline escape for $tag", help.contains("\\n"))
            val capacity = localized.getString(R.string.device_guard_desc, 123, "SIZE", "NEEDED", "AVAILABLE")
            for (value in listOf("SIZE", "NEEDED", "AVAILABLE")) {
                assertTrue("Lost capacity argument $value for $tag", capacity.contains(value))
            }
            assertFalse("Unformatted capacity message for $tag", capacity.contains("%"))
            val page = localized.getString(R.string.editor_rendering_page, 123)
            assertFalse("Unformatted page number for $tag", page.contains("%"))
        }
    }
}
