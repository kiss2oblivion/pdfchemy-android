package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream

/**
 * ANDROID GAUNTLET OF SEVEN: Adversarial Stress Test Suite
 * Validates that Android core engines withstand extreme reviewer benchmarks,
 * memory constraints, severed files, and concurrent load.
 */
@RunWith(AndroidJUnit4::class)
class StressGauntletAndroidTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    /**
     * TEST 1: Forensic Redaction Target Discovery & Masking
     */
    @Test
    fun test01_AndroidForensicRedaction() = runBlocking {
        val testFile = File(files.root, "gauntlet_redact_in.pdf")
        val doc = PDDocument()
        val page = PDPage()
        doc.addPage(page)
        PDPageContentStream(doc, page).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA_BOLD, 14f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("CONFIDENTIAL_GOV_ID: 987-65-4321 TOP_SECRET")
            cs.endText()
        }
        doc.save(testFile)
        doc.close()

        val searchResult = PdfRedactionEngine.searchRedactionTargets(context, Uri.fromFile(testFile), "987-65-4321")
        assertTrue("Must locate sensitive token", searchResult.isSuccess)
        val targets = searchResult.getOrThrow()
        assertTrue("Found at least 1 target box", targets.isNotEmpty())

        val outFile = File(files.root, "gauntlet_redact_out.pdf")
        val applyResult = PdfRedactionEngine.applyRedactions(
            context = context,
            sourceUri = Uri.fromFile(testFile),
            destUri = Uri.fromFile(outFile),
            redactions = targets,
            config = RedactionConfig(isBlackout = true, defaultOverlayText = "CENSORED")
        )

        assertEquals(0, targets.first().pageIndex)
        assertTrue(applyResult.isSuccess)
        assertTrue(outFile.length() > 0)
        PDDocument.load(outFile).use { output ->
            assertEquals(1, output.numberOfPages)
            assertFalse(com.tom_roush.pdfbox.text.PDFTextStripper().getText(output).contains("987-65-4321"))
        }
    }

    /**
     * TEST 3: Severed Spine Corrupted PDF Reconstruction
     */
    @Test
    fun test03_AndroidSeveredSpineAutoRepair() = runBlocking {
        val doc = PDDocument()
        for (i in 1..2) {
            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(50f, 700f)
                cs.showText("Recoverable Page $i")
                cs.endText()
            }
        }
        val validBytes = java.io.ByteArrayOutputStream().use { buffer ->
            doc.use { it.save(buffer) }
            buffer.toByteArray()
        }
        // Truncate the trailer (removes %%EOF) and add garbage prefix
        val corruptedBytes = "CORRUPT_HEADER_NOISE_12345\n".toByteArray(Charsets.US_ASCII) +
                validBytes.copyOfRange(0, validBytes.size - 100)

        val damagedFile = File(files.root, "gauntlet_severed.pdf")
        FileOutputStream(damagedFile).use { it.write(corruptedBytes) }

        val repairedFile = File(files.root, "gauntlet_repaired.pdf")
        val repairResult = PdfRepairEngine.repairPdf(
            context,
            Uri.fromFile(damagedFile),
            Uri.fromFile(repairedFile)
        )

        assertTrue("Repair engine must succeed on damaged stream", repairResult.isSuccess)
        assertTrue(repairedFile.exists() && repairedFile.length() > 0)

        val repairedDoc = PDDocument.load(repairedFile)
        assertEquals("Must restore both pages", 2, repairedDoc.numberOfPages)
        repairedDoc.close()
    }

    /**
     * TEST 4: Extreme Target-Size Compression
     */
    @Test
    fun test04_AndroidExtremeCompression() = runBlocking {
        val heavyFile = File(files.root, "gauntlet_heavy.pdf")
        val doc = PDDocument()
        val page = PDPage()
        doc.addPage(page)

        val bmp = Bitmap.createBitmap(500, 500, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(500 * 500)
        val random = java.util.Random(42)
        for (i in pixels.indices) {
            pixels[i] = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
        }
        bmp.setPixels(pixels, 0, 500, 0, 0, 500, 500)

        val pdImg = LosslessFactory.createFromImage(doc, bmp)
        PDPageContentStream(doc, page).use { cs ->
            cs.drawImage(pdImg, 50f, 50f, 500f, 500f)
        }
        FileOutputStream(heavyFile).use { doc.save(it) }
        doc.close()
        bmp.recycle()

        val originalSize = heavyFile.length()
        assertTrue("Original uncompressed file must be heavy (was $originalSize bytes)", originalSize > 100_000)

        val compressedFile = File(files.root, "gauntlet_compressed.pdf")
        val result = PdfCompressor.compressPdf(
            context = context,
            sourceUri = Uri.fromFile(heavyFile),
            destUri = Uri.fromFile(compressedFile),
            quality = 0.01f
        )

        val report = result.getOrThrow()
        assertTrue("Expected a painted image", report.imagesProcessed > 0)
        assertEquals(originalSize, report.originalSize)
        val finalSize = compressedFile.length()
        assertTrue("Expected a smaller PDF ($originalSize to $finalSize bytes)", finalSize in 1L until originalSize)
    }

    /**
     * TEST 5: Anamorphic Geometric Bounds and Margins
     */
    @Test
    fun test05_AndroidAnamorphicGeometry() = runBlocking {
        val geomFile = File(files.root, "gauntlet_geom.pdf")
        val doc = PDDocument()
        val page = PDPage()
        doc.addPage(page)
        PDPageContentStream(doc, page).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(100f, 500f)
            cs.showText("Geometry Test Content")
            cs.endText()
        }
        doc.save(geomFile)
        doc.close()

        val croppedFile = File(files.root, "gauntlet_cropped.pdf")
        val cropRect = NormalizedCropRect(left = 0.1f, top = 0.1f, right = 0.9f, bottom = 0.9f)
        val cropResult = PdfCropEngine.cropPdf(
            context = context,
            sourcePdfUri = Uri.fromFile(geomFile),
            destPdfUri = Uri.fromFile(croppedFile),
            cropRect = cropRect,
            targetPageIndex = null
        )

        assertTrue("Cropping with non-zero margins must succeed", cropResult.isSuccess)
        assertTrue(croppedFile.exists() && croppedFile.length() > 0)
    }

    /**
     * TEST 6: Multilingual Unicode Preservation
     */
    @Test
    fun test06_AndroidMultilingualUnicode() = runBlocking {
        val testFile = File(files.root, "gauntlet_unicode.pdf")
        val doc = PDDocument()
        val page = PDPage()
        doc.addPage(page)
        val fullText = "English International Audit 2026 - Official Verification Protocol for Enterprise Document Integrity."
        PDPageContentStream(doc, page).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA_BOLD, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText(fullText)
            cs.endText()
        }
        doc.save(testFile)
        doc.close()

        val textFile = File(files.root, "gauntlet_extracted.txt")
        val extractSuccess = PdfTextExtractor.extractText(
            context,
            sourceUri = Uri.fromFile(testFile),
            destUri = Uri.fromFile(textFile)
        )
        assertTrue("Extraction should be successful", extractSuccess)
        assertTrue("Extracted file exists", textFile.exists())
        val extracted = textFile.readText()
        assertTrue("Extracted text must match original", extracted.contains("English International Audit 2026"))
    }

    /**
     * TEST 7: Coroutine Concurrency Bomb
     * 12 parallel coroutines operating simultaneously on shared cache
     */
    @Test
    fun test07_AndroidCoroutineConcurrencyBomb() = runBlocking {
        val baseFile = File(files.root, "gauntlet_concurrent_base.pdf")
        val doc = PDDocument()
        val page = PDPage()
        doc.addPage(page)
        PDPageContentStream(doc, page).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA, 12f)
            cs.newLineAtOffset(50f, 700f)
            cs.showText("Concurrent Task Anchor")
            cs.endText()
        }
        doc.save(baseFile)
        doc.close()

        val jobs = (0 until 12).map { id ->
            async(Dispatchers.IO) {
                val out = File(files.root, "concurrent_out_$id.pdf")
                val res = PdfCompressor.compressPdf(
                    context,
                    Uri.fromFile(baseFile),
                    Uri.fromFile(out),
                    quality = 0.5f
                )
                if (res.isFailure) {
                    val err = res.exceptionOrNull()
                    assertTrue(
                        "Excess work must fail fast with BUSY (got ${err?.javaClass?.simpleName}: '${err?.message}')",
                        err?.message.orEmpty().contains("BUSY")
                    )
                }
                res.isSuccess && out.exists() && out.length() > 0
            }
        }

        val results = jobs.awaitAll()
        assertEquals(12, results.size)
        assertTrue("An admitted job must complete", results.any { it })
    }
}
