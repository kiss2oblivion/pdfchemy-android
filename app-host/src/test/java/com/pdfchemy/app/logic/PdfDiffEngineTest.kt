package com.pdfchemy.app.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PdfDiffEngineTest {

    @Test fun physicalGeometryIsIndependentOfPixelEquality() {
        val box = CompareBox(0.0, 0.0, 400.0, 600.0)
        val a = CompareGeometry(box, box, 0, 1.0)
        assertTrue(!CompareSampling.changed(a, a.copy(media = box.copy(right = 400.009))))
        assertTrue(CompareSampling.changed(a, a.copy(media = box.copy(right = 400.011))))
        assertTrue(CompareSampling.changed(a, a.copy(crop = box.copy(left = 1.0))))
        assertTrue(CompareSampling.changed(a, a.copy(rotation = 180)))
        assertTrue(CompareSampling.changed(a, a.copy(userUnit = 2.0)))
        assertTrue(!CompareSampling.sufficient(a, 399, 600))
        assertTrue(CompareSampling.sufficient(a.copy(rotation = 90), 600, 400))
        val page = PageDiffResult(0, 0f, null, emptyList(), emptyList(), geometryChanged = true)
        assertTrue(page.isModified() && !page.isIdentical())
    }

    @Test fun onlyRepeatedSharedLabelsNeedAdditionalImages() {
        val left = listOf("", "Unique", "Attachment", "Other", "Other", "Missing", "Missing")
        val right = listOf(" ", "Unique", " Attachment ", "Attachment", "Other", "New", "New")
        val shared = setOf("Attachment", "Other")
        assertEquals(shared, CompareSampling.repeatedText(left, right))
        assertEquals(shared, CompareSampling.repeatedText(right, left))
        assertTrue(CompareSampling.repeatedText(emptyList(), left).isEmpty())
    }

    @Test fun identicalThumbnailsCannotTurnDifferentHeadingsIntoMoves() {
        val alignment = PdfDiffEngine.alignPagesChecked(
            listOf("Green", "Blue", "Old"), listOf("New", "Green", "Blue"),
            listOf(intArrayOf(1), intArrayOf(2), intArrayOf(3)),
            listOf(intArrayOf(3), intArrayOf(1), intArrayOf(2))
        ) {}
        assertTrue(alignment.none { it.reordered })
        assertEquals(listOf(null, 0, 1, 2), alignment.map { it.doc1PageIndex })
        assertEquals(listOf(0, 1, 2, null), alignment.map { it.doc2PageIndex })
    }

    @Test fun scannedPagesAlignAcrossInsertionAndReorder() {
        fun match(vararg ids: Int) = PdfDiffEngine.alignPagesChecked(
            List(2) { "" }, List(ids.size) { "" }, listOf(intArrayOf(1), intArrayOf(2)),
            ids.map { intArrayOf(it) }
        ) {}
        val insertion = match(3, 1, 2)
        assertEquals(listOf(null, 0, 1), insertion.map { it.doc1PageIndex })
        assertEquals(listOf(0, 1, 2), insertion.map { it.doc2PageIndex })
        val reordered = match(2, 1)
        assertEquals(2, reordered.size)
        assertEquals(mapOf(0 to 1, 1 to 0), reordered.associate { it.doc1PageIndex to it.doc2PageIndex })
        assertTrue(reordered.any { it.reordered })
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            PdfDiffEngine.alignPagesChecked(listOf(""), listOf("")) { throw kotlinx.coroutines.CancellationException() }
        }
    }

    @Test fun rangesPreservePhysicalIndicesAndRejectInvalidInput() {
        assertEquals(2..4, PdfDiffEngine.parseRange("3-5", 10, 1))
        assertEquals(8..8, PdfDiffEngine.parseRange("9", 10, 1))
        assertEquals(0..9, PdfDiffEngine.parseRange("", 10, 1))
        val failure = assertThrows(PdfDiffEngine.InvalidPageRange::class.java) {
            PdfDiffEngine.parseRange("2-11", 10, 2)
        }
        assertEquals(2, failure.documentNumber)
        assertEquals(10, failure.pageCount)
    }

    @Test fun findsChangesAfterTheFormerLineCutoff() {
        val unchanged = (1..900).map { "Unchanged line $it" }
        val delta = PdfDiffEngine.computeLineDiff(unchanged + "Before", unchanged + "After")
        assertEquals(listOf("Before"), delta.removed)
        assertEquals(listOf("After"), delta.added)
    }

    @Test fun largeUnmatchedTextIsReportedInFullAsBlocks() {
        val original = (1..1100).map { "Original line $it" }
        val revised = (1..1200).map { "Revised line $it" }
        val delta = PdfDiffEngine.computeLineDiff(original, revised)
        assertTrue(delta.shownAsBlock)
        assertEquals(original, delta.removed)
        assertEquals(revised, delta.added)

        val page = PageDiffResult(0, 5f, null, delta.added, delta.removed, 2, 4, "Page 3 vs 5", delta.shownAsBlock)
        val report = java.io.StringWriter()
        PdfDiffEngine.writeReport(report, DocumentDiffSummary(11, 12, 0, 1, listOf(page), 2..2, 4..4), "before.pdf", "after.pdf")
        assertTrue(report.toString().contains("before.pdf (3-3 of 11)"))
        assertTrue(report.toString().contains("after.pdf (5-5 of 12)"))
        assertTrue(report.toString().contains("+ Revised line 1200"))
        assertTrue(report.toString().contains("- Original line 1100"))
    }

    @Test
    fun testAlignPages_identicalDocuments_matchesSequential() {
        val doc1 = listOf(
            "Chapter 1 Introduction to quantum physics and wave mechanics",
            "Chapter 2 The Schrodinger equation and wave function collapse",
            "Chapter 3 Quantum entanglement and Bell theorem"
        )
        val doc2 = listOf(
            "Chapter 1 Introduction to quantum physics and wave mechanics",
            "Chapter 2 The Schrodinger equation and wave function collapse",
            "Chapter 3 Quantum entanglement and Bell theorem"
        )

        val alignment = PdfDiffEngine.alignPages(doc1, doc2)

        assertEquals(3, alignment.size)
        assertEquals(0, alignment[0].doc1PageIndex)
        assertEquals(0, alignment[0].doc2PageIndex)
        assertEquals(1, alignment[1].doc1PageIndex)
        assertEquals(1, alignment[1].doc2PageIndex)
        assertEquals(2, alignment[2].doc1PageIndex)
        assertEquals(2, alignment[2].doc2PageIndex)
        assertTrue(alignment[0].similarity > 0.9f)
    }

    @Test
    fun testAlignPages_insertedCoverPage_detectsInsertionAndAlignsSubsequent() {
        val doc1 = listOf(
            "Introduction to cybernetic network resilience protocols",
            "Section 2 Architecture overview of distributed microkernels",
            "Section 3 Security considerations and threat analysis"
        )
        val doc2 = listOf(
            "CONFIDENTIAL COMPANY REPORT COVER PAGE 2026",
            "Introduction to cybernetic network resilience protocols",
            "Section 2 Architecture overview of distributed microkernels",
            "Section 3 Security considerations and threat analysis"
        )

        val alignment = PdfDiffEngine.alignPages(doc1, doc2)

        // Expected: (null, 0), (0, 1), (1, 2), (2, 3)
        assertEquals(4, alignment.size)
        assertNull(alignment[0].doc1PageIndex)
        assertEquals(0, alignment[0].doc2PageIndex) // Cover page inserted in doc2

        assertEquals(0, alignment[1].doc1PageIndex)
        assertEquals(1, alignment[1].doc2PageIndex) // Intro matched

        assertEquals(1, alignment[2].doc1PageIndex)
        assertEquals(2, alignment[2].doc2PageIndex) // Section 2 matched

        assertEquals(2, alignment[3].doc1PageIndex)
        assertEquals(3, alignment[3].doc2PageIndex) // Section 3 matched
    }

    @Test
    fun testAlignPages_deletedPage_detectsDeletionAndAlignsRemaining() {
        val doc1 = listOf(
            "Title: Modern compiler design and AST representations",
            "Obsolete deprecated appendix that will be removed next release",
            "Bibliography and academic reference citations"
        )
        val doc2 = listOf(
            "Title: Modern compiler design and AST representations",
            "Bibliography and academic reference citations"
        )

        val alignment = PdfDiffEngine.alignPages(doc1, doc2)

        // Expected: (0, 0), (1, null), (2, 1)
        assertEquals(3, alignment.size)
        assertEquals(0, alignment[0].doc1PageIndex)
        assertEquals(0, alignment[0].doc2PageIndex)

        assertEquals(1, alignment[1].doc1PageIndex)
        assertNull(alignment[1].doc2PageIndex) // Deprecated appendix deleted

        assertEquals(2, alignment[2].doc1PageIndex)
        assertEquals(1, alignment[2].doc2PageIndex) // Bibliography matched
    }

    @Test
    fun testAlignPages_emptyDocuments_handlesGracefully() {
        val emptyList1 = emptyList<String>()
        val emptyList2 = emptyList<String>()
        val result = PdfDiffEngine.alignPages(emptyList1, emptyList2)
        assertTrue(result.isEmpty())

        val onePage = listOf("Single page test")
        val resultOne = PdfDiffEngine.alignPages(onePage, emptyList2)
        assertEquals(1, resultOne.size)
        assertEquals(0, resultOne[0].doc1PageIndex)
        assertNull(resultOne[0].doc2PageIndex)
    }

    @Test fun rejectsQuadraticAlignmentAboveTheMemoryBudget() {
        val pages = java.util.Collections.nCopies(1000, "page")
        assertThrows(IllegalArgumentException::class.java) { PdfDiffEngine.alignPages(pages, pages) }
    }

    @Test fun rejectsAnUnboundedOneSidedPageList() {
        val pages = java.util.Collections.nCopies(com.pdfchemy.app.security.SecurityLimits.MAX_PAGE_COUNT + 1, "")
        assertThrows(IllegalArgumentException::class.java) { PdfDiffEngine.alignPages(pages, emptyList()) }
    }
}
