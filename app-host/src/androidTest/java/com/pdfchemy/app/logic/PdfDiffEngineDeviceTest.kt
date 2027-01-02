package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import android.graphics.Bitmap
import android.graphics.Color
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfDiffEngineDeviceTest {
    private fun compareFixtures(write: (PDDocument, Boolean) -> Unit, verify: (DocumentDiffSummary) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val files = List(2) { File.createTempFile("geometry_", ".pdf", context.cacheDir) }
        try {
            files.forEachIndexed { index, file ->
                PDDocument().use { document ->
                    write(document, index == 1)
                    document.save(file)
                }
            }
            val result = runBlocking {
                PdfDiffEngine.compareDocuments(context, Uri.fromFile(files[0]), Uri.fromFile(files[1]))
            }
            try { verify(result) } finally { result.recyclePreviews() }
        } finally { files.forEach { it.delete() } }
    }

    @Test fun blankPagesDifferInPhysicalGeometryEvenWhenPixelsMatch() = compareFixtures({ doc, revised ->
        fun blank(w: Float = 400f, h: Float = 600f) = PDPage(PDRectangle(w, h)).also(doc::addPage)
        if (revised) blank(800f, 1200f) else blank()
        blank().rotation = if (revised) 180 else 0
        blank().cropBox = PDRectangle(if (revised) 10f else 0f, 0f, 350f, 500f)
        blank().cosObject.setFloat(COSName.USER_UNIT, if (revised) 2f else 1f)
        blank()
        blank(3000f, 3000f)
    }) { result ->
        assertEquals(4, result.modifiedPages)
        assertTrue(result.pageDiffs.take(4).all { it.geometryChanged && it.isModified() })
        assertEquals(0f, result.pageDiffs[1].diffPercent, 0f)
        assertTrue(result.pageDiffs[4].isIdentical())
        assertEquals(VisualDiffStatus.UNKNOWN, result.pageDiffs[5].visualDiffStatus)
        assertEquals(1, result.inconclusivePages)
        assertTrue(result.pageDiffs.sumOf { it.diffBitmap?.allocationByteCount?.toLong() ?: 0L } <= 40L * 1024 * 1024)
    }

    @Test fun insertedImagePageDoesNotShiftUnchangedScans() = compareFixtures({ doc, revised ->
        val colors = if (revised) listOf(Color.RED, Color.GREEN, Color.BLUE) else listOf(Color.GREEN, Color.BLUE)
        for (color in colors) {
            val page = PDPage(PDRectangle(200f, 200f)).also(doc::addPage)
            val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                PDPageContentStream(doc, page).use {
                    it.drawImage(LosslessFactory.createFromImage(doc, bitmap), 20f, 20f, 160f, 160f)
                }
            } finally { bitmap.recycle() }
        }
    }) { result ->
        assertEquals(listOf(null, 0, 1), result.pageDiffs.map { it.doc1PageIndex })
        assertEquals(listOf(0, 1, 2), result.pageDiffs.map { it.doc2PageIndex })
        assertTrue(result.pageDiffs.drop(1).all { it.isIdentical() })
    }

    @Test fun repeatedHeaderDoesNotHideInsertedScan() = compareLabeledScans(move = false)

    @Test fun repeatedHeaderDoesNotHideReorderedScan() = compareLabeledScans(move = true)

    private fun compareLabeledScans(move: Boolean) = compareFixtures({ doc, revised ->
        val colors = when {
            !revised -> listOf(Color.GREEN, Color.BLUE, Color.MAGENTA)
            move -> listOf(Color.MAGENTA, Color.GREEN, Color.BLUE)
            else -> listOf(Color.RED, Color.GREEN, Color.BLUE, Color.MAGENTA)
        }
        for (color in colors) {
            val page = PDPage(PDRectangle(200f, 200f)).also(doc::addPage)
            val bitmap = Bitmap.createBitmap(12, 12, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(color)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(LosslessFactory.createFromImage(doc, bitmap), 20f, 20f, 160f, 160f)
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 10f)
                    cs.newLineAtOffset(20f, 185f)
                    cs.showText("Report attachment")
                    cs.endText()
                }
            } finally { bitmap.recycle() }
        }
    }) { result ->
        val pages = result.pageDiffs
        android.util.Log.i("UiEvidence", "scanMove=$move unchanged=${result.identicalPages} " +
            "changed=${result.modifiedPages} pairs=" + pages.joinToString { "${it.doc1PageIndex}/${it.doc2PageIndex}" })
        assertEquals(if (move) 2 else 3, result.identicalPages)
        assertEquals(1, result.modifiedPages)
        assertEquals(0, result.inconclusivePages)
        val pairs = pages.filter { it.doc1PageIndex != null }.sortedBy { it.doc1PageIndex }
        assertEquals(listOf(0, 1, 2), pairs.map { it.doc1PageIndex })
        assertEquals(if (move) listOf(1, 2, 0) else listOf(1, 2, 3), pairs.map { it.doc2PageIndex })
        assertTrue(pairs.all { it.visualDiffStatus == VisualDiffStatus.IDENTICAL })
        if (move) {
            assertEquals(3, pages.size)
            assertEquals(2, pages.single { it.reordered }.doc1PageIndex)
        } else {
            assertEquals(0, pages.single { it.doc1PageIndex == null }.doc2PageIndex)
        }
    }

    @Test fun comparesOnlyRequestedPagesAndUsesOriginalPageNumbers() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        PDFBoxResourceLoader.init(context)
        val original = File.createTempFile("compare_original_", ".pdf", context.cacheDir)
        val revised = File.createTempFile("compare_revised_", ".pdf", context.cacheDir)

        fun writeFixture(file: File, pages: List<String>) {
            PDDocument().use { document ->
                for (text in pages) {
                    val page = PDPage().also(document::addPage)
                    PDPageContentStream(document, page).use { stream ->
                        stream.beginText()
                        stream.setFont(PDType1Font.HELVETICA, 11f)
                        stream.newLineAtOffset(70f, 700f)
                        stream.showText(text)
                        stream.endText()
                    }
                }
                document.save(file)
            }
        }

        try {
            writeFixture(original, listOf("Original cover", "Comparison invoice amount paid forty", "Original footer"))
            writeFixture(revised, listOf("Revised cover", "Inserted page", "Comparison invoice amount paid fifty", "Revised footer"))
            val result = PdfDiffEngine.compareDocuments(context, Uri.fromFile(original), Uri.fromFile(revised), "2", "3")
            try {
                assertEquals(3, result.totalPagesDoc1)
                assertEquals(4, result.totalPagesDoc2)
                val change = result.pageDiffs.single()
                assertEquals(1, change.doc1PageIndex)
                assertEquals(2, change.doc2PageIndex)
                assertEquals("Page 2 vs 3", change.alignmentLabel)
                assertEquals(listOf("Comparison invoice amount paid forty"), change.textRemovedLines)
                assertEquals(listOf("Comparison invoice amount paid fifty"), change.textAddedLines)
                assertTrue(change.diffPercent > 0f)
            } finally {
                result.recyclePreviews()
            }
        } finally {
            original.delete()
            revised.delete()
        }
    }
}
