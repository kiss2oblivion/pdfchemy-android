package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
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

/** Measure files created by PDFchemy operations without clearing shared app storage. */
@RunWith(AndroidJUnit4::class)
class ResourceLeakStressTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context
    private val cacheDir: File get() = files.root

    private data class ResourceSnapshot(
        val heapUsedBytes: Long,
        val files: Set<File>,
        val timestampMs: Long
    )

    private fun cacheFiles(): List<File> =
        (checkNotNull(context.cacheDir.listFiles()) + checkNotNull(cacheDir.listFiles())).filter { it.isFile }

    private fun captureSnapshot(): ResourceSnapshot {
        forceGc()
        val runtime = Runtime.getRuntime()
        return ResourceSnapshot(
            runtime.totalMemory() - runtime.freeMemory(),
            cacheFiles().toSet(),
            SystemClock.elapsedRealtime()
        )
    }

    private fun forceGc() {
        System.gc()
        System.runFinalization()
        System.gc()
        Thread.sleep(100)
    }

    private fun elapsedSec(before: ResourceSnapshot, after: ResourceSnapshot): Double =
        (after.timestampMs - before.timestampMs) / 1000.0

    private fun heapDeltaMb(before: ResourceSnapshot, after: ResourceSnapshot): Double =
        (after.heapUsedBytes - before.heapUsedBytes) / (1024.0 * 1024.0)

    private fun newTempFiles(before: ResourceSnapshot, after: ResourceSnapshot): Int =
        (after.files - before.files).size

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    /** Creates a multi-page text PDF, ~10 KB per page with random text. */
    private fun generateTextPdf(pageCount: Int, file: File) {
        val doc = PDDocument()
        val rng = java.util.Random(0xDEAD)
        for (i in 0 until pageCount) {
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 10f)
                cs.newLineAtOffset(50f, 780f)
                // Write ~40 lines of text per page
                for (line in 0 until 40) {
                    val sb = StringBuilder()
                    for (w in 0 until 12) {
                        sb.append("word${rng.nextInt(9999)} ")
                    }
                    cs.showText(sb.toString())
                    cs.newLineAtOffset(0f, -18f)
                }
                cs.endText()
            }
        }
        doc.save(file)
        doc.close()
    }

    /** Creates a heavy PDF with embedded uncompressed images. */
    private fun generateHeavyImagePdf(pageCount: Int, imgWidth: Int, imgHeight: Int, file: File) {
        val doc = PDDocument()
        val rng = java.util.Random(42)
        for (i in 0 until pageCount) {
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val bmp = Bitmap.createBitmap(imgWidth, imgHeight, Bitmap.Config.ARGB_8888)
            val pixels = IntArray(imgWidth * imgHeight)
            for (p in pixels.indices) {
                pixels[p] = Color.rgb(rng.nextInt(256), rng.nextInt(256), rng.nextInt(256))
            }
            bmp.setPixels(pixels, 0, imgWidth, 0, 0, imgWidth, imgHeight)
            val pdImg = LosslessFactory.createFromImage(doc, bmp)
            PDPageContentStream(doc, page).use { cs ->
                cs.drawImage(pdImg, 0f, 0f, 595f, 842f)
            }
            bmp.recycle()
        }
        FileOutputStream(file).use { doc.save(it) }
        doc.close()
    }

    @Test
    fun test01_repeatedCompressionMemoryLeak() = runBlocking<Unit> {
        val sourceFile = File(cacheDir, "leak_compress_source.pdf")
        generateHeavyImagePdf(3, 800, 800, sourceFile)
        val originalSize = sourceFile.length()
        assertTrue("Source must be at least 100 KB", originalSize > 100_000)

        val before = captureSnapshot()

        for (iteration in 1..20) {
            val outFile = File(cacheDir, "leak_compress_out_$iteration.pdf")
            val result = PdfCompressor.compressPdf(
                context = context,
                sourceUri = Uri.fromFile(sourceFile),
                destUri = Uri.fromFile(outFile),
                quality = 0.3f
            )
            assertTrue("Compression iteration $iteration must succeed", result.isSuccess)
            assertTrue("Output must be smaller than input on iteration $iteration",
                outFile.length() in 1L until originalSize)

            // Clean up output immediately to isolate temp file detection
            outFile.delete()
        }

        val after = captureSnapshot()
        val heapGrowth = heapDeltaMb(before, after)
        val orphanFiles = newTempFiles(before, after)
        assertTrue("Heap growth after 20 compressions must be < 20 MB (was ${"%.2f".format(heapGrowth)} MB)",
            heapGrowth < 20.0)
        assertEquals("Unexpected files after compression", 0, orphanFiles)
    }

    @Test
    fun test02_repeatedTextExtractionMemoryLeak() = runBlocking<Unit> {
        val sourceFile = File(cacheDir, "leak_text_source.pdf")
        generateTextPdf(50, sourceFile)

        val before = captureSnapshot()

        for (iteration in 1..15) {
            val outFile = File(cacheDir, "leak_text_out_$iteration.txt")
            val success = PdfTextExtractor.extractText(
                context = context,
                sourceUri = Uri.fromFile(sourceFile),
                destUri = Uri.fromFile(outFile)
            )
            assertTrue("Text extraction iteration $iteration must succeed", success)
            assertTrue("Extracted text file must not be empty", outFile.length() > 0)
            outFile.delete()
        }

        val after = captureSnapshot()
        val heapGrowth = heapDeltaMb(before, after)
        val orphanFiles = newTempFiles(before, after)
        assertTrue("Heap growth must be < 15 MB (was ${"%.2f".format(heapGrowth)} MB)",
            heapGrowth < 15.0)
        assertEquals("Unexpected files after extraction", 0, orphanFiles)
    }

    @Test
    fun test04_concurrentCompressionBomb() = runBlocking<Unit> {
        val sources = (0 until 16).map { i ->
            File(cacheDir, "concurrent_src_$i.pdf").also {
                generateHeavyImagePdf(2, 400, 400, it)
            }
        }

        val before = captureSnapshot()

        val results = (0 until 16).map { i ->
            async(Dispatchers.IO) {
                val outFile = File(cacheDir, "concurrent_out_$i.pdf")
                val result = PdfCompressor.compressPdf(
                    context = context,
                    sourceUri = Uri.fromFile(sources[i]),
                    destUri = Uri.fromFile(outFile),
                    quality = 0.4f
                )
                if (result.isFailure) {
                    val err = result.exceptionOrNull()
                    assertTrue(
                        "Excess work must be rejected with BUSY (got ${err?.javaClass?.simpleName}: '${err?.message}')",
                        err?.message.orEmpty().contains("BUSY")
                    )
                } else {
                    assertTrue("Admitted job $i produced no output", outFile.length() > 0)
                }
                outFile.delete()
                result.isSuccess
            }
        }.awaitAll()

        val after = captureSnapshot()
        val heapGrowth = heapDeltaMb(before, after)
        val orphanFiles = newTempFiles(before, after)
        val elapsed = elapsedSec(before, after)
        assertTrue("An admitted job must complete", results.any { it })
        val recovered = File(cacheDir, "concurrent_recovery.pdf")
        try {
            assertTrue("The worker must remain usable after BUSY rejections", PdfCompressor.compressPdf(context, Uri.fromFile(sources.first()), Uri.fromFile(recovered)).isSuccess)
        } finally { recovered.delete() }
        assertTrue("Heap growth must be < 50 MB (was ${"%.2f".format(heapGrowth)} MB)",
            heapGrowth < 50.0)
        assertTrue("Elapsed must be < 120 sec (was ${"%.2f".format(elapsed)} sec)",
            elapsed < 120.0)
        assertEquals("Unexpected files after concurrent compression", 0, orphanFiles)
    }

    @Test
    fun test05_repairEngineTempFileAudit() = runBlocking<Unit> {
        val validFile = File(cacheDir, "repair_valid.pdf")
        generateTextPdf(3, validFile)
        val validBytes = validFile.readBytes()
        validFile.delete()
        val before = captureSnapshot()

        // Each variation starts from the same PDF. Keep the repeated cleanup check.
        for (i in 1..10) {
            val damagedFile = File(cacheDir, "repair_damaged_$i.pdf")
            val corruptedBytes = when (i % 3) {
                0 -> {
                    // Truncate trailer
                    validBytes.copyOfRange(0, (validBytes.size * 0.8).toInt())
                }
                1 -> {
                    // Inject garbage header
                    "GARBAGE_${i}_NOISE\n".toByteArray(Charsets.US_ASCII) + validBytes
                }
                else -> {
                    // Zero out middle section
                    val copy = validBytes.copyOf()
                    val mid = copy.size / 2
                    for (j in mid until (mid + 200).coerceAtMost(copy.size)) {
                        copy[j] = 0
                    }
                    copy
                }
            }
            FileOutputStream(damagedFile).use { it.write(corruptedBytes) }

            val repairedFile = File(cacheDir, "repair_output_$i.pdf")
            val result = PdfRepairEngine.repairPdf(
                context,
                Uri.fromFile(damagedFile),
                Uri.fromFile(repairedFile)
            )

            if (result.isSuccess) {
                assertTrue("Repair $i reported success without output", repairedFile.length() > 0)
            } else {
                assertFalse("Failed repair $i published output", repairedFile.exists())
            }
            damagedFile.delete()
            repairedFile.delete()
        }

        val after = captureSnapshot()
        val heapGrowth = heapDeltaMb(before, after)
        val orphanFiles = newTempFiles(before, after)
        assertTrue("No orphan temp files (found $orphanFiles)", orphanFiles <= 0)
        assertTrue("Heap growth must be < 10 MB (was ${"%.2f".format(heapGrowth)} MB)",
            heapGrowth < 10.0)
    }

    @Test
    fun largeDocumentCompressionBoundsHeap() = runBlocking<Unit> {
        val source = File(cacheDir, "large.pdf")
        val output = File(cacheDir, "compressed.pdf")
        generateTextPdf(100, source)
        val before = captureSnapshot()
        PdfCompressor.compressPdf(context, Uri.fromFile(source), Uri.fromFile(output), quality = 0.5f).getOrThrow()
        assertTrue(output.length() > 0)
        val growth = heapDeltaMb(before, captureSnapshot())
        assertTrue("100-page compression retained $growth MB", growth < 40.0)
    }

    @Test
    fun mixedOperationsBoundCacheHeapAndLatency() = runBlocking<Unit> {
        val imageSource = File(cacheDir, "images.pdf")
        generateHeavyImagePdf(5, 600, 600, imageSource)
        val sources = (1..5).map { index ->
            File(cacheDir, "text_$index.pdf").also { generateTextPdf(5, it) }
        }
        val totalSourceSize = sources.sumOf { it.length() }
        val sourceUris = sources.map { Uri.fromFile(it) }
        val before = captureSnapshot()
        val existing = before.files.filterTo(mutableSetOf()) { it.parentFile != cacheDir }

        suspend fun measureOutput(file: File, operation: suspend () -> Unit) {
            val start = SystemClock.elapsedRealtime()
            operation()
            val duration = SystemClock.elapsedRealtime() - start
            assertTrue("No output for $file", file.length() > 0)
            assertTrue("Operation took $duration ms", duration < 30_000)
        }

        for (cycle in 1..5) {
            val compressed = File(cacheDir, "compressed_$cycle.pdf")
            val merged = File(cacheDir, "merged_$cycle.pdf")
            val extracted = File(cacheDir, "extracted_$cycle.txt")
            val cropped = File(cacheDir, "cropped_$cycle.pdf")
            measureOutput(compressed) {
                PdfCompressor.compressPdf(context, Uri.fromFile(imageSource), Uri.fromFile(compressed), quality = 0.4f).getOrThrow()
            }
            measureOutput(merged) {
                PdfManipulator.mergePdfs(context, sourceUris, Uri.fromFile(merged))
            }
            assertTrue("Merged file grew beyond twice the input size", merged.length() < totalSourceSize * 2)
            PDDocument.load(merged).use { assertEquals(25, it.numberOfPages) }

            measureOutput(extracted) {
                assertTrue(PdfTextExtractor.extractText(context, Uri.fromFile(merged), Uri.fromFile(extracted)))
            }
            measureOutput(cropped) {
                assertTrue(PdfCropEngine.cropPdf(
                    context, Uri.fromFile(imageSource), Uri.fromFile(cropped),
                    NormalizedCropRect(0.1f, 0.1f, 0.9f, 0.9f)
                ).getOrThrow())
            }

            val bytes = cacheFiles().filterNot { it in existing }.sumOf { it.length() }
            assertTrue("Cycle $cycle used $bytes bytes of cache", bytes < 50L * 1024 * 1024)
            for (file in listOf(compressed, merged, extracted, cropped)) {
                assertTrue("Could not remove output", file.delete())
            }
        }

        val after = captureSnapshot()
        assertTrue("Mixed operations exceeded 300 seconds", elapsedSec(before, after) < 300.0)
        assertTrue("Mixed operations retained 30 MB or more", heapDeltaMb(before, after) < 30.0)
        assertEquals("Unexpected files after mixed operations", 0, newTempFiles(before, after))
    }
}
