package com.pdfchemy.app.jail.ocr

import com.pdfchemy.app.jail.OcrOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OcrOptionsTest {
    @Test
    fun blankRangeSelectsEveryPageInOrder() {
        assertEquals(listOf(0, 1, 2, 3), OcrOptions().selectedPages(4))
    }

    @Test
    fun mixedRangeIsDeduplicatedAndSorted() {
        val options = OcrOptions(language = "ron", pageRange = "3, 1-2, 2", renderScale = 1.5f)
        assertEquals(listOf(0, 1, 2), options.selectedPages(5))
        assertEquals(options, OcrOptions.fromJson(options.toJson()))
    }

    @Test
    fun malformedOrOutOfBoundsRangesFailClosed() {
        for (range in listOf("0", "2-1", "1-", "1,,2", "1;2", "6", "1-2-3")) {
            assertThrows("Rejected range: $range", IllegalArgumentException::class.java) {
                OcrOptions(pageRange = range).selectedPages(5)
            }
        }
    }

    @Test
    fun unsupportedLanguageAndQualityAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { OcrOptions(language = "../eng") }
        assertThrows(IllegalArgumentException::class.java) { OcrOptions(language = "eng+fra") }
        assertThrows(IllegalArgumentException::class.java) { OcrOptions(renderScale = 10f) }
    }
}
