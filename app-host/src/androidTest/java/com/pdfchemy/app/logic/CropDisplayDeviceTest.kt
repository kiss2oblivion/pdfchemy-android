package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.pdfchemy.app.sandbox.ReaderSession
import com.pdfchemy.app.security.ReaderRegion
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CropDisplayDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    // Independent clockwise display coordinates of the blue center in each crop.
    private val centers = listOf(50 to 240, 60 to 50, 150 to 60, 240 to 150)

    private fun fixture(block: suspend (Uri) -> Unit) = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val file = File.createTempFile("crop_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { document ->
                for (i in centers.indices) {
                    val page = PDPage(PDRectangle(320f, 400f)).apply {
                        cropBox = PDRectangle(30f, 40f, 200f, 300f)
                        rotation = i * 90
                    }
                    document.addPage(page)
                    PDPageContentStream(document, page).use { cs ->
                        cs.setNonStrokingColor(255, 0, 0)
                        cs.addRect(4f, 4f, 20f, 20f)
                        cs.fill()
                        cs.setNonStrokingColor(0, 0, 255)
                        cs.addRect(65f, 90f, 30f, 20f)
                        cs.fill()
                    }
                }
                document.save(file)
            }
            val original = file.readBytes()
            try { block(Uri.fromFile(file)) } finally { assertArrayEquals(original, file.readBytes()) }
        } finally { file.delete() }
    }

    private fun inspect(i: Int, pixels: Bitmap, tile: Boolean = false): Boolean {
        try {
            val width = if (i % 2 == 0) 200 else 300
            val height = 500 - width
            val (x, y) = centers[i]
            val sample = if (tile) pixels.getPixel(60, 60)
                else pixels.getPixel(x * pixels.width / width, y * pixels.height / height)
            val placed = Color.blue(sample) > 200 && Color.red(sample) < 40 && Color.green(sample) < 40
            val row = IntArray(pixels.width)
            var outside = 0
            for (r in 0 until pixels.height) {
                pixels.getPixels(row, 0, row.size, 0, r, row.size, 1)
                outside += row.count { Color.red(it) > 200 && Color.green(it) < 40 && Color.blue(it) < 40 }
            }
            android.util.Log.i("UiEvidence", "turn=$i tile=$tile positioned=$placed outside=$outside")
            return placed && outside == 0 && (tile || pixels.width * height == pixels.height * width)
        } finally { pixels.recycle() }
    }

    @Test fun wordUsesDisplayedCropAtEveryQuarterTurn() = archive(true)
    @Test fun slidesUseDisplayedCropAtEveryQuarterTurn() = archive(false)

    private fun archive(word: Boolean) = fixture { uri ->
        val output = File.createTempFile("crop_", if (word) ".docx" else ".pptx", context.cacheDir)
        try {
            if (word) OfficeExportEngine.exportToWord(context, uri, Uri.fromFile(output),
                recognizeScans = false, pageImages = true).getOrThrow()
            else OfficeExportEngine.exportToPowerPoint(context, uri, Uri.fromFile(output)).getOrThrow()
            ZipFile(output).use { zip ->
                val media = zip.entries().asSequence().filter { "/media/" in it.name && !it.isDirectory }.toList()
                assertEquals(4, media.size)
                val checks = media.mapIndexed { i, part ->
                    inspect(i, zip.getInputStream(part).use { requireNotNull(BitmapFactory.decodeStream(it)) })
                }
                assertEquals(List(4) { true }, checks)
            }
        } finally { output.delete() }
    }

    @Test fun readerPreviewUsesDisplayedCrop() = reader(false)
    @Test fun readerZoomUsesDisplayedCrop() = reader(true)

    private fun reader(tile: Boolean) = fixture { uri ->
        val lease = DocumentStager.stageDocumentWithLease(context, uri)
        try {
            ReaderSession(context, lease.document.uri).use { session ->
                val checks = centers.mapIndexed { i, (x, y) ->
                    val width = if (i % 2 == 0) 200 else 300
                    val region = if (tile) ReaderRegion(width * 3, (500 - width) * 3,
                        x * 3 - 60, y * 3 - 60, 120, 120) else null
                    inspect(i, requireNotNull(session.render(i, width * 2, region = region)), tile)
                }
                assertEquals(List(4) { true }, checks)
            }
        } finally { lease.discard() }
    }
}
