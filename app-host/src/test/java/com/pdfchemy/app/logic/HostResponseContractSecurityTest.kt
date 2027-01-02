package com.pdfchemy.app.logic

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pdfchemy.app.jail.WorkerResponseValidator
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

@RunWith(AndroidJUnit4::class)
@Config(sdk = [33])
class HostResponseContractSecurityTest {

    @Test fun splitPlansKeepNumericPageIndicesAndRejectMalformedGroups() {
        for (op in listOf("PLAN_SPLIT_BOOKMARKS", "PLAN_SPLIT_BLANK")) {
            fun parse(groups: String) = WorkerResponseValidator.validate(op, """{"success":true,"groups":$groups}""")
            val result = parse("[[0,1],[2]]")
            val groups = when (result) {
                is PlanSplitBlankContract -> result.groups
                is PlanSplitBookmarksContract -> result.groups
                else -> error("Unexpected contract")
            }
            assertEquals(listOf(listOf(0, 1), listOf(2)), groups)
            for (bad in listOf("[]", "[[]]", "[0]", "[[-1]]", "[[0.5]]", """[["1"]]""",
                "[[1],[1]]", "[[2,0]]", "[[2147483647]]", (0..100).joinToString(",", "[[", "]]"))) {
                assertThrows(IllegalArgumentException::class.java) { parse(bad) }
            }
        }
    }

    @Test fun readerCropRequiresFiniteGeometryAndQuarterTurns() {
        val json = """{"index":3,"left":-20,"bottom":8,"width":200,"height":450,"rotation":90,"correctRaw":true}"""
        fun parse(input: String) = WorkerResponseValidator.validate("READER_CROP", input) as ReaderCropContract
        val valid = parse(json)
        assertTrue(valid.correctRaw)
        assertEquals(3, valid.index)
        val wire = valid.crop.wire()
        assertEquals(valid.crop, com.pdfchemy.app.security.DisplayCrop.parse(wire))
        listOf(json.replace("90", "91"), json.replace("200", "0"), json.replace("450", "1e90"),
            json.replace("true", "1"), json.replace("3,", "-1,")).forEach { invalid ->
            assertSecurityViolation { parse(invalid) }
        }
        for (invalid in listOf(wire.copyOf(4), wire.copyOf(6), wire.clone().apply { this[0] = Float.NaN },
            wire.clone().apply { this[4] = 90.5f })) {
            assertThrows(IllegalArgumentException::class.java) { com.pdfchemy.app.security.DisplayCrop.parse(invalid) }
        }
    }

    @Test fun comparisonGeometryRequiresFiniteOrderedBoxesAndMatchingPageCounts() {
        val box = """{"left":0,"bottom":0,"right":400,"top":600}"""
        val g = """{"media":$box,"crop":$box,"rotation":90,"userUnit":1.25}"""
        val valid = """{"firstPage":1,"pages":[""],"geometry":[$g]}"""
        val result = WorkerResponseValidator.validate("COMPARE_PAGES", valid) as ComparePagesContract
        assertEquals(90, result.geometry.single().rotation)
        assertEquals(1.25, result.geometry.single().userUnit, 0.0)
        listOf(
            valid.replace("1.25", "0"),
            valid.replace("1.25", "1e99"),
            valid.replace("90", "91"),
            valid.replace("400", "-1"),
            valid.replace("[$g]", "[]"),
            valid.replace("[$g]", "[$g,$g]"),
            valid.replace("[\"\"]", "[1]")
        ).forEach { malformed ->
            assertSecurityViolation { WorkerResponseValidator.validate("COMPARE_PAGES", malformed) }
        }
    }

    private fun assertSecurityViolation(block: () -> Unit) {
        try {
            block()
            fail("Expected security rejection but succeeded")
        } catch (_: SecurityException) {
            // Expected fail-closed response
        } catch (_: IllegalArgumentException) {
            // Expected validation failure
        }
    }

    @Test
    fun typedContractsReturnedForHostEngines() {
        val metaJson = """{
            "title": "Doc Title", "author": "Author Name", "subject": "Quarterly", "keywords": "audit",
            "creator": "Host", "producer": "PDFchemy", "creationDate": "2026-10-01",
            "modificationDate": "2026-10-02", "pageCount": 10, "hasXmpMetadata": true, "isEncrypted": false
        }"""
        val metaContract = WorkerResponseValidator.validate("METADATA_READ", metaJson)
        assertTrue(metaContract is MetadataReadContract)
        assertEquals("Doc Title", (metaContract as MetadataReadContract).title)
        assertEquals(10, metaContract.pageCount)

        val pageCountJson = """{"pageCount":42}"""
        val pageContract = WorkerResponseValidator.validate("GET_PAGE_COUNT", pageCountJson)
        assertTrue(pageContract is PageCountContract)
        assertEquals(42, (pageContract as PageCountContract).pageCount)

        val compressJson = """{"size":500,"imagesProcessed":4,"hasSignatures":false}"""
        val compressContract = WorkerResponseValidator.validate("COMPRESS", compressJson)
        assertTrue(compressContract is CompressContract)
        assertEquals(500L, (compressContract as CompressContract).size)
        assertEquals(4, compressContract.imagesProcessed)

        val deskewJson = """{"success":true,"straightenedCount":3}"""
        val deskewContract = WorkerResponseValidator.validate("DESKEW", deskewJson)
        assertTrue(deskewContract is DeskewContract)
        assertEquals(3, (deskewContract as DeskewContract).straightenedCount)
        assertTrue(deskewContract.success)

        val officeJson = """{"success":true,"pageCount":5,"outputSizeBytes":2048,"itemsExtracted":10}"""
        val officeContract = WorkerResponseValidator.validate("OFFICE_WORD", officeJson)
        assertTrue(officeContract is OfficeExportContract)
        assertEquals(5, (officeContract as OfficeExportContract).pageCount)
        assertEquals(2048L, officeContract.outputSizeBytes)

        val cleanJson = """{"isSuccess":true,"threatsRemoved":2,"jsRemoved":1,"actionsRemoved":1,"metadataRemoved":true,"attachmentsRemoved":0}"""
        val cleanContract = WorkerResponseValidator.validate("SANITIZE_CLEAN", cleanJson)
        assertTrue(cleanContract is SanitizerCleanContract)
        assertEquals(2, (cleanContract as SanitizerCleanContract).threatsRemoved)
        assertTrue(cleanContract.metadataRemoved)

        val repairJson = """{"success":true,"sourcePages":10,"recoveredPages":12,"headerRestored":false,"eofRestored":true,"rebuildVerified":true}"""
        val repairContract = WorkerResponseValidator.validate("REPAIR_APPLY", repairJson)
        assertTrue(repairContract is RepairApplyContract)
        assertTrue((repairContract as RepairApplyContract).success)
        assertEquals(12, repairContract.recoveredPages)
        assertEquals("U".repeat(12), repairContract.pageChecks)
        for (invalid in listOf("R", "RRRRRRRRRRRRR", "RRRRRRRRRRR?")) {
            assertSecurityViolation {
                WorkerResponseValidator.validate("REPAIR_APPLY", repairJson.dropLast(1) + ""","pageChecks":"$invalid"}""")
            }
        }

        val tableJson = """{"success":true,"empty":false,"rowCount":8}"""
        val tableContract = WorkerResponseValidator.validate("TABLE_EXTRACT", tableJson)
        assertTrue(tableContract is TableExtractContract)
        assertTrue((tableContract as TableExtractContract).success)
        assertFalse(tableContract.empty)
        assertEquals(8, tableContract.rowCount)
    }

    @Test
    fun unknownOperationFailsClosedImmediately() {
        assertSecurityViolation {
            WorkerResponseValidator.validate("ARBITRARY_WORKER_OP", "{\"success\":true}")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("INJECT_COMMAND", "{}")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("", "{}")
        }
    }

    @Test
    fun trailingNonWhitespaceRejected() {
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"pageCount\":5} ; DROP TABLE users;")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"pageCount\":5} trailing")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"pageCount\":5} {\"pageCount\":6}")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"pageCount\":5},")
        }
    }

    @Test
    fun excessiveNestingRejected() {
        val nested = "[[[[[[[[[\"overflow\"]]]]]]]]]"
        assertSecurityViolation {
            WorkerResponseValidator.validate("TEXT_PAGES", nested)
        }
    }

    @Test
    fun hostileWorkerErrorsFailClosed() {
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"error\":\"Access Denied\"}")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"pageCount\":5,\"error\":\"partial failure\"}")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"success\":false}")
        }
        assertSecurityViolation {
            WorkerResponseValidator.validate("GET_PAGE_COUNT", "{\"isSuccess\":false}")
        }
    }

    @Test
    fun oversizedPayloadThrows() {
        val hugePayload = "{\"data\":\"" + "A".repeat(1024 * 1024 + 50) + "\"}"
        assertSecurityViolation {
            WorkerResponseValidator.validate("READ_METADATA", hugePayload)
        }
    }

    @Test
    fun outlineIndentationRequiresAnExistingParentAndStaysBounded() {
        val file = File.createTempFile("outline", ".json")
        fun parse(rows: String): List<OutlineBookmarkContract> {
            file.writeText("""{"sections":[],"isScannedOnly":false,"totalPages":2,"bookmarks":[
                {"title":"a","pageNumber":1,"children":[{"title":"b","pageNumber":1,"children":[$rows]}]}
            ]}""")
            return WorkerResponseValidator.parseOutlineFile(file).bookmarks.single().children.single().children
        }
        try {
            val root = """{"title":"parent","pageNumber":1}"""
            val child = """{"title":"nested","pageNumber":2,"extraDepth":1}"""
            assertSecurityViolation { parse(child) }
            assertSecurityViolation { parse("$root," + child.replace("Depth\":1", "Depth\":2")) }
            assertSecurityViolation { parse("$root," + child.replace("Depth\":1", "Depth\":999")) }
            val rows = parse("$root,$child,$child,$root")
            assertEquals(2, rows.size)
            assertEquals(listOf(2, 2), rows.first().children.map { it.pageNumber })
            assertTrue(rows.last().children.isEmpty())
        } finally {
            file.delete()
        }
    }

    @Test
    fun boundedOutlineReaderEnforcesQuotas() {
        val tempFile = File.createTempFile("host_outline_test", ".json")
        try {
            // Write overly deeply nested outline
            tempFile.writeText("[[[[[[[[{\"title\":\"Too Deep\"}]]]]]]]]")
            assertSecurityViolation {
                WorkerResponseValidator.parseOutlineFile(tempFile)
            }
        } finally {
            tempFile.delete()
        }
    }

    @Test
    fun boundedCsvTableEnforcesQuotas() {
        val tempFile = File.createTempFile("host_csv_test", ".csv")
        try {
            // Write CSV with more than 128 columns
            val wideRow = (1..150).joinToString(",") { "col$it" }
            tempFile.writeText("$wideRow\n")
            assertSecurityViolation {
                WorkerResponseValidator.parseCsvTableFile(tempFile)
            }
        } finally {
            tempFile.delete()
        }
    }
}
