package com.pdfchemy.app.jail.ocr

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.jail.OcrOptions
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TesseractModelPolicyTest {
    @Test
    fun everySelectableLanguageHasAnIntegrityVerifiedModel() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (language in OcrOptions.SUPPORTED_LANGUAGES) {
            val bytes = TesseractOcrBackend.getOrLoadModelData(context, language)
            assertTrue("$language model is nonempty", bytes.isNotEmpty())
            assertTrue("$language model is bounded", bytes.size <= TesseractOcrBackend.MAX_MODEL_BYTES)
        }
    }

    @Test
    fun unsupportedLanguageCannotCauseAnAssetRead() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertThrows(IllegalStateException::class.java) {
            TesseractOcrBackend.getOrLoadModelData(context, "eng+fra")
        }
        assertThrows(IllegalStateException::class.java) {
            TesseractOcrBackend.getOrLoadModelData(context, "../eng")
        }
    }
}
