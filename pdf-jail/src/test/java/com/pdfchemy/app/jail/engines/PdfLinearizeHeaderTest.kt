package com.pdfchemy.app.jail.engines

import org.junit.Assert.assertEquals
import org.junit.Test

class PdfLinearizeHeaderTest {
    private val bytes = "%PDF-1.7\n% binary marker\n5 0 obj\n" +
        "<< /Linearized 1 /L 2400 /H [512 75] /O 9 /E 1250 /N 2 /T 2190 >>\nendobj"

    @Test fun recognizesPlausibleFirstObjectWithoutCertifyingIt() {
        assertEquals("HEADER_PRESENT", PdfLinearizeEngineWorker.inspectHeader(bytes, 2400, 2))
    }

    @Test fun flagsHeaderWhenFileLengthPageCountOrHintOffsetsDisagree() {
        assertEquals("INCONSISTENT_HEADER", PdfLinearizeEngineWorker.inspectHeader(bytes, 2410, 2))
        assertEquals("INCONSISTENT_HEADER", PdfLinearizeEngineWorker.inspectHeader(bytes, 2400, 3))
        val bogusHints = bytes.replace("[512 75]", "[2340 75]")
        assertEquals("INCONSISTENT_HEADER", PdfLinearizeEngineWorker.inspectHeader(bogusHints, 2400, 2))
    }

    @Test fun ignoresANameInMetadataOrLaterObjects() {
        val earlierObject = "%PDF-1.7\n1 0 obj\n<< /Title (Text mentioning /Linearized) >>\nendobj\n"
        assertEquals("NO_HEADER", PdfLinearizeEngineWorker.inspectHeader(earlierObject + bytes, 2400, 2))
    }
}
