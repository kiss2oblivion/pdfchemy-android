package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import kotlinx.coroutines.runBlocking
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfNUpEngineTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    @Test
    fun twoAndFourUpKeepEachPageOnTheExpectedSheet() = runBlocking<Unit> {
        val source = File(files.root, "slides.pdf")
        PDDocument().use { document ->
            repeat(8) { index ->
                val page = PDPage().also(document::addPage)
                PDPageContentStream(document, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 18f)
                    stream.newLineAtOffset(70f, 600f)
                    stream.showText("Slide$index")
                    stream.endText()
                }
            }
            document.save(source)
        }

        val cases = listOf(
            NUpConfig(layout = NUpLayout.FOUR_UP, order = NUpOrder.HORIZONTAL, drawBorders = true) to 4,
            NUpConfig(layout = NUpLayout.TWO_UP, order = NUpOrder.VERTICAL, drawBorders = false) to 2
        )
        for ((config, perSheet) in cases) {
            val output = File(files.root, "slides_$perSheet.pdf")
            assertTrue(PdfNUpEngine.generateNUpPdf(context, Uri.fromFile(source), Uri.fromFile(output), config).getOrThrow())
            PDDocument.load(output).use { document ->
                assertEquals(8 / perSheet, document.numberOfPages)
                for (sheet in 0 until document.numberOfPages) {
                    val text = PDFTextStripper().apply {
                        startPage = sheet + 1
                        endPage = sheet + 1
                    }.getText(document)
                    val slides = Regex("Slide([0-7])").findAll(text).map { it.groupValues[1].toInt() }.toList()
                    val expected = List(perSheet) { sheet * perSheet + it }
                    assertEquals("$perSheet-up sheet $sheet", expected, slides.sorted())
                }
            }
        }
    }
}
