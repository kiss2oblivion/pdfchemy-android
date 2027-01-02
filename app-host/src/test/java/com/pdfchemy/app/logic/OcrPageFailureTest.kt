package com.pdfchemy.app.logic

import com.pdfchemy.app.jail.OcrOptions
import com.pdfchemy.app.jail.WorkerResponseValidator
import com.pdfchemy.app.security.SecurityLimits
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(androidx.test.ext.junit.runners.AndroidJUnit4::class)
@org.robolectric.annotation.Config(sdk = [33])
class OcrPageFailureTest {
    private val range = OcrOptions(pageRange = "2-4,6-7")

    @Test fun abortKeepsDistinctCompletedFailedAndUnattemptedPages() {
        val result = OcrPageFailure.validated("SAENSFUS", range)
        assertEquals(6, result.pageNumber)
        assertEquals(1, result.failed)
        assertEquals(1, result.unprocessed)
        assertEquals(1, result.recognized)
        assertEquals(1, result.existing)
        assertEquals(1, result.noText)
        assertEquals(3, result.skipped)
        val preflight = OcrPageFailure.validated("SUFUSUUS", range)
        assertEquals(3, preflight.pageNumber)
        assertEquals(4, preflight.unprocessed)
    }

    @Test fun badStatusOrderSizeOrSelectionNeverBecomesAReport() {
        for (invalid in listOf("", "F", "SAAASUUS", "SAANSFFS", "SAUNSFUS", "SFAUSAUS",
            "SAENSFUX", "SAENSFUS\nF", "AANSSFUS", "SAAUSFUS", "SAAASFNS", "SAAASFUS\u0000")) {
            assertThrows(IllegalArgumentException::class.java) { OcrPageFailure.validated(invalid, range) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            OcrPageFailure.validated("F" + "U".repeat(SecurityLimits.MAX_OUTPUT_FILES), OcrOptions())
        }
    }

    @Test fun failureStatusesCannotBeUsedAsOutputReceipts() {
        for (status in listOf("F", "U", "NFS", "AUE")) {
            assertThrows(IllegalArgumentException::class.java) {
                WorkerResponseValidator.validate("OCR_PROCESS",
                    """{"success":true,"pages":${status.length},"pageResults":"$status"}""")
            }
        }
    }
}
