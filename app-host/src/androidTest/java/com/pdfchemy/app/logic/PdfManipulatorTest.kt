package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfManipulatorTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context
    private lateinit var source: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        source = fixture("source.pdf", 1..5)
    }

    // Distinct page widths make order and duplication observable without rendering bitmaps.
    private fun fixture(name: String, pages: IntRange): File {
        val file = File(files.root, name)
        PDDocument().use { document ->
            for (page in pages) document.addPage(PDPage(PDRectangle(300f + page, 500f)))
            document.save(file)
        }
        return file
    }

    private fun assertPages(file: File, expected: List<Int>, rotated: Set<Int> = emptySet()) {
        PDDocument.load(file).use { document ->
            assertEquals(expected.size, document.numberOfPages)
            expected.forEachIndexed { index, id ->
                val page = document.getPage(index)
                assertEquals("Page $index", 300f + id, page.mediaBox.width, 0.01f)
                assertEquals(if (id in rotated) 90 else 0, page.rotation)
            }
        }
    }

    @Test
    fun deletePages_removesCorrectPages() = runTest {
        val output = File(files.root, "deleted.pdf")
        PdfManipulator.deletePages(context, Uri.fromFile(source), Uri.fromFile(output), "1, 3")
        assertPages(output, listOf(2, 4, 5))
    }

    @Test
    fun mergePdfs_combinesMultiplePdfs() = runTest {
        val second = fixture("second.pdf", 6..8)
        val output = File(files.root, "merged.pdf")
        PdfManipulator.mergePdfs(context, listOf(Uri.fromFile(source), Uri.fromFile(second)), Uri.fromFile(output))
        assertPages(output, (1..8).toList())
    }

    @Test
    fun splitPdf_createsMultipleDocuments() = runTest {
        val directory = files.newFolder("split")
        val results = PdfManipulator.splitPdf(
            context, Uri.fromFile(source), DocumentFile.fromFile(directory), "base", "1-2, 4"
        )
        assertEquals(3, results.size)
        assertEquals(3, requireNotNull(directory.listFiles()).size)
        for ((index, id) in listOf(1, 2, 4).withIndex()) {
            assertPages(File(requireNotNull(results[index].path)), listOf(id))
        }
    }

    @Test
    fun rotatePdf_rotatesPagesCorrectly() = runTest {
        val output = File(files.root, "rotated.pdf")
        PdfManipulator.rotatePdf(context, Uri.fromFile(source), Uri.fromFile(output), 90, "1, 3")
        assertPages(output, (1..5).toList(), rotated = setOf(1, 3))
    }
}
