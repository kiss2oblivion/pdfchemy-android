package com.pdfchemy.app.ui

import android.content.SharedPreferences
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.OcrLanguage
import com.pdfchemy.app.logic.OcrLanguagePreference
import java.util.Locale

@Composable
internal fun OcrLanguageMenu() {
    val context = LocalContext.current
    var selected by remember(context) { mutableStateOf(OcrLanguagePreference.get(context)) }
    var expanded by remember { mutableStateOf(false) }
    DisposableEffect(context) {
        val prefs = OcrLanguagePreference.preferences(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == OcrLanguagePreference.KEY) selected = OcrLanguagePreference.get(context)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun label(language: OcrLanguage): String =
        Locale.forLanguageTag(language.languageTag).getDisplayLanguage(Locale.getDefault())

    Box {
        TextButton(onClick = { expanded = true }) {
            Text(stringResource(R.string.ocr_language_choice, label(selected)))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            OcrLanguage.entries.forEach { language ->
                DropdownMenuItem(
                    text = { Text(label(language)) },
                    onClick = {
                        OcrLanguagePreference.save(context, language)
                        expanded = false
                    }
                )
            }
        }
    }
}
