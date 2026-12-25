package com.pdfchemy.app.logic

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import io.mockk.every
import io.mockk.mockk

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PdfDiffEngineRegressionTest {

    @Test
    fun visualFailureIsUnknownAndCannotCountAsIdentical() {
        val first = bitmap(2, 2, Color.WHITE)
        val second = mockk<Bitmap>()
        every { second.width } returns 2
        every { second.height } returns 2
        every { second.getPixels(any(), any(), any(), any(), any(), any(), any()) } throws IllegalStateException("Injected pixel-read failure")

        val visual = PdfDiffEngine.generateVisualDiff(first, second)
        val page = pageDiff(visual, doc1PageIndex = 0, doc2PageIndex = 0)

        assertEquals(VisualDiffStatus.UNKNOWN, visual.status)
        assertNull(visual.bitmap)
        assertFalse(page.isIdentical())
        first.recycle()
    }

    @Test
    fun unequalDimensionsIncludeNonOverlappingArea() {
        val first = bitmap(2, 2, Color.WHITE)
        val second = bitmap(1, 2, Color.WHITE)

        val visual = PdfDiffEngine.generateVisualDiff(first, second)

        assertEquals(VisualDiffStatus.DIFFERENT, visual.status)
        assertEquals(50f, visual.diffPercent, 0.001f)
        assertEquals(2, visual.bitmap?.width)
        assertEquals(2, visual.bitmap?.height)
        assertFalse(pageDiff(visual).isIdentical())
        visual.bitmap?.recycle()
        first.recycle()
        second.recycle()
    }

    @Test
    fun differentImageOnlyPagesAtSameIndexAreNotIdentical() {
        val first = bitmap(2, 2, Color.WHITE)
        val second = bitmap(2, 2, Color.WHITE)
        second.setPixel(1, 1, Color.BLACK)

        val visual = PdfDiffEngine.generateVisualDiff(first, second)
        val page = pageDiff(visual, doc1PageIndex = 0, doc2PageIndex = 0)

        assertEquals(VisualDiffStatus.DIFFERENT, visual.status)
        assertTrue(visual.diffPercent > 0f)
        assertFalse(page.isIdentical())
        visual.bitmap?.recycle()
        first.recycle()
        second.recycle()
    }

    @Test
    fun equalImagesRemainIdentical() {
        val first = bitmap(2, 2, Color.WHITE)
        val second = bitmap(2, 2, Color.WHITE)

        val visual = PdfDiffEngine.generateVisualDiff(first, second)

        assertEquals(VisualDiffStatus.IDENTICAL, visual.status)
        assertEquals(0f, visual.diffPercent, 0.001f)
        assertTrue(pageDiff(visual).isIdentical())
        visual.bitmap?.recycle()
        first.recycle()
        second.recycle()
    }

    @Test
    fun lowContrastPixelBelowPreviousThresholdStillChangesPage() {
        val first = bitmap(100, 100, Color.WHITE)
        val second = bitmap(100, 100, Color.WHITE).apply { setPixel(30, 40, Color.rgb(254, 254, 254)) }
        val visual = PdfDiffEngine.generateVisualDiff(first, second)
        try {
            assertEquals(VisualDiffStatus.DIFFERENT, visual.status)
            assertTrue(visual.diffPercent > 0f && visual.diffPercent < 0.05f)
            assertFalse(pageDiff(visual).isIdentical())
        } finally {
            visual.bitmap?.recycle()
            first.recycle()
            second.recycle()
        }
    }

    @Test
    fun textDifferenceBeyondLine600IsCompared() {
        val first = (1..601).map { "line $it" }
        val second = first.toMutableList().apply { this[600] = "changed after line 600" }

        val text = PdfDiffEngine.computeLineDiff(first, second)
        val page = PageDiffResult(
            pageIndex = 0,
            diffPercent = 0f,
            diffBitmap = null,
            textAddedLines = text.added,
            textRemovedLines = text.removed
        )

        assertEquals(listOf("changed after line 600"), text.added)
        assertEquals(listOf("line 601"), text.removed)
        assertFalse(page.isIdentical())
    }

    private fun bitmap(width: Int, height: Int, color: Int): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun pageDiff(
        visual: PdfDiffEngine.VisualDiffResult,
        doc1PageIndex: Int? = 0,
        doc2PageIndex: Int? = 0
    ) = PageDiffResult(
        pageIndex = 0,
        diffPercent = visual.diffPercent,
        diffBitmap = visual.bitmap,
        textAddedLines = emptyList(),
        textRemovedLines = emptyList(),
        doc1PageIndex = doc1PageIndex,
        doc2PageIndex = doc2PageIndex,
        visualDiffStatus = visual.status
    )
}
