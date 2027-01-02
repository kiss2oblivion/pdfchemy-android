package com.pdfchemy.app.jail.engines

import android.content.Context
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.logic.OfficeFormat
import com.pdfchemy.app.logic.OfficeExportReport

import com.pdfchemy.app.sandbox.JailNativeRendererCoordinator
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import org.json.JSONObject
import android.graphics.BitmapFactory
import com.pdfchemy.app.security.SecurityLimits
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToLong
import com.pdfchemy.app.jail.capabilityInput as FileInputStream
import com.pdfchemy.app.jail.boundedFileOutput as FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object OfficeExportEngineWorker {
    suspend fun exportToWord(
        context: Context,
        sourceFd: ParcelFileDescriptor,
        targetFd: ParcelFileDescriptor,
        paramsJson: String = "{}"
    ): String {
        return try {
            var doc: PDDocument? = null
            var totalParagraphs = 0
            var pageCount = 0
            try {
                FileInputStream(sourceFd.fileDescriptor).use { inStream ->
                    doc = PDDocument.load(inStream, com.pdfchemy.app.jail.JailMemory.settings())
                }
                
                pageCount = doc!!.numberOfPages
                val document = checkNotNull(doc)
                require(pageCount in 1..SecurityLimits.MAX_OUTPUT_FILES) { "Office page count limit exceeded" }
                val job = currentCoroutineContext()
                val checkActive: () -> Unit = { job.ensureActive() }
                VisibleRegions(sourceFd, checkActive).use { regions ->
                    val params = JSONObject(paramsJson)
                    val display = if (params.has("pageImages")) {
                        params.get("pageImages") as? Boolean ?: error("Invalid Word page mode")
                    } else false
                    val collector = VisiblePageCollector(regions, checkActive, retainVectors = !display)
                    val geometry = document.pages.map { OfficePageGeometry.read(it) }
                    val content = if (display) {
                        // Retain the same operator, form, optional-content and decode admission as editable export.
                        document.pages.mapIndexed { index, page ->
                            collector.collect(index, page)
                            val size = geometry[index]
                            OfficePageContent(index, size, PdfOfficeText.Page(size.width, size.height, emptyList()),
                                collector.displayPage(index, size), OfficePageContent.Source.DISPLAY)
                        }
                    } else {
                        val graphics = document.pages.mapIndexed(collector::collect).toMutableList()
                        graphics.forEach(WordGraphics::requireReadableText)
                        val native = PdfOfficeText.extract(document, forWord = true, captureInk = true)
                        val pages = native.toMutableList()
                        if (params.optBoolean("recognizeScans", true)) {
                            val language = com.pdfchemy.app.logic.OcrLanguage.requireModel(params.optString("language", "eng"))
                            WordScanText.recognize(context, sourceFd, language, pages, graphics, collector)
                        }
                        val bodySize = PdfOfficeText.bodySize(pages)
                        pages.mapIndexed { index, page ->
                            val source = if (native[index] === page) OfficePageContent.Source.NATIVE else OfficePageContent.Source.OCR
                            val artwork = collector.withArtwork(index, geometry[index], page, graphics[index], bodySize)
                            OfficePageContent(index, geometry[index], page, artwork, source)
                        }
                    }
                    checkActive()
                    FileOutputStream(targetFd.fileDescriptor).use { out ->
                        totalParagraphs = writeDocxArchive(out, content, checkActive)
                        if (display) require(totalParagraphs == pageCount) { "Incomplete Word page images" }
                    }
                }
            } finally {
                try { doc?.close() } catch (_: Exception) {}
            }
            
            val outSize = com.pdfchemy.app.jail.JailScratch.outputSize(targetFd.fileDescriptor)
            val obj = JSONObject()
            obj.put("success", true)
            obj.put("pageCount", pageCount)
            obj.put("outputSizeBytes", outSize)
            obj.put("itemsExtracted", totalParagraphs)
            obj.toString()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            JSONObject().put("error", e.message).toString()
        }
    }

    suspend fun exportToExcel(context: Context, sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor): String {
        return try {
            var doc: PDDocument? = null
            var totalCells = 0
            var pageCount = 0
            try {
                FileInputStream(sourceFd.fileDescriptor).use { inStream ->
                    doc = PDDocument.load(inStream, com.pdfchemy.app.jail.JailMemory.settings())
                }
                
                pageCount = doc!!.numberOfPages
                require(pageCount in 1..SecurityLimits.MAX_OUTPUT_FILES) { "Excel page count limit exceeded" }
                val document = checkNotNull(doc)
                val coroutine = currentCoroutineContext()
                val checkActive: () -> Unit = { coroutine.ensureActive() }
                VisibleRegions(sourceFd, checkActive).use { regions ->
                    val collector = VisiblePageCollector(regions, checkActive)
                    val content = document.pages.mapIndexed { index, page ->
                        OfficePageGeometry.read(page) to collector.collect(index, page).also(WordGraphics::requireReadableText)
                    }
                    val text = PdfOfficeText.extract(document, forWord = true)
                    val bodySize = PdfOfficeText.bodySize(text)
                    val sheets = text.asSequence().mapIndexed { index, page ->
                        checkActive()
                        val (geometry, graphics) = content[index]
                        val item = OfficePageContent(index, geometry, page, graphics, OfficePageContent.Source.NATIVE)
                        OfficeSheet.from(item, bodySize, checkActive)
                    }
                    FileOutputStream(targetFd.fileDescriptor).use { out ->
                        totalCells = writeXlsxArchive(out, pageCount, sheets, checkActive)
                        require(totalCells > 0) { "No table text detected. Run OCR before exporting to Excel." }
                    }
                }
            } finally {
                try { doc?.close() } catch (_: Exception) {}
            }
            
            val outSize = com.pdfchemy.app.jail.JailScratch.outputSize(targetFd.fileDescriptor)
            val obj = JSONObject()
            obj.put("success", true)
            obj.put("pageCount", pageCount)
            obj.put("outputSizeBytes", outSize)
            obj.put("itemsExtracted", totalCells)
            obj.toString()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            JSONObject().put("error", e.message).toString()
        }
    }

    private data class PresentationPage(
        val width: Double,
        val height: Double,
        val lines: List<PdfOfficeText.Line> = emptyList(),
        val drawings: List<WordDrawing> = emptyList()
    )

    private fun presentationPage(item: OfficePageContent, includeGraphics: Boolean): PresentationPage {
        val width = item.geometry.width.toDouble()
        val height = item.geometry.height.toDouble()
        val page = PresentationPage(width, height)
        val lines = item.text.lines
        val graphics = item.graphics
        if (lines.isEmpty() || graphics.uncertainText || item.geometry.rotation != 0) return page
        if (!includeGraphics) return page.copy(lines = lines)
        if (graphics.composite || lines.size.toLong() * graphics.images.size > 250_000L) return page
        // A composited image contains every mark on top. Never overlay a second copy of that text.
        for (drawing in graphics.images) {
            val b = drawing.bounds
            if (lines.any { it.left < b.right && it.right > b.left &&
                    it.baseline - it.points * 1.3f < b.bottom && it.baseline + it.points * .5f > b.top }) return page
        }
        // Resolve lazy pixels while the verified input and its isolated renderer are still leased.
        graphics.images.forEach { it.media }
        return page.copy(lines = lines, drawings = graphics.images)
    }

    suspend fun exportToPowerPoint(
        context: Context,
        sourceFd: ParcelFileDescriptor,
        targetFd: ParcelFileDescriptor,
        rendererBinder: android.os.IBinder? = null,
        editableText: Boolean = false,
        includeGraphics: Boolean = false
    ): String {
        return try {
            checkNotNull(rendererBinder) { "PowerPoint export requires the isolated renderer" }
            require(!includeGraphics || editableText) { "Invalid presentation mode" }
            val coroutine = currentCoroutineContext()
            val checkActive: () -> Unit = { coroutine.ensureActive() }
            val pages = FileInputStream(sourceFd.fileDescriptor).use { input ->
                PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { document ->
                    require(document.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT) { "No readable pages or page quota exceeded" }
                    if (!editableText) {
                        val annotations = OfficeAnnotationCheck(checkActive)
                        document.pages.map { page ->
                            checkActive()
                            annotations.inspect(page)
                            val size = OfficePageGeometry.read(page)
                            PresentationPage(size.width.toDouble(), size.height.toDouble())
                        }
                    } else VisibleRegions(sourceFd, checkActive).use { regions ->
                        require(document.numberOfPages <= SecurityLimits.MAX_OUTPUT_FILES)
                        val collector = VisiblePageCollector(regions, checkActive)
                        val artwork = document.pages.mapIndexed(collector::collect)
                        val text = PdfOfficeText.extract(document, forWord = includeGraphics)
                        document.pages.mapIndexed { index, page ->
                            checkActive()
                            val geometry = OfficePageGeometry.read(page)
                            val item = OfficePageContent(index, geometry, text[index], artwork[index], OfficePageContent.Source.NATIVE)
                            presentationPage(item, includeGraphics)
                        }
                    }
                }
            }
            require(11L + pages.size * 3L <= SecurityLimits.MAX_ARCHIVE_FILE_COUNT) { "Presentation archive limit exceeded" }
            val count = JailNativeRendererCoordinator.getPageCount(sourceFd, rendererBinder)
            check(count == pages.size) { "Renderer page count does not match the PDF" }
            FileOutputStream(targetFd.fileDescriptor).use { output ->
                writePptxArchive(output, pages) { index, page, zip, budget ->
                    streamPresentationImage(sourceFd, index, page, zip, budget, rendererBinder)
                }
            }
            JSONObject().put("success", true).put("pageCount", pages.size)
                .put("outputSizeBytes", com.pdfchemy.app.jail.JailScratch.outputSize(targetFd.fileDescriptor))
                .put("itemsExtracted", pages.size).toString()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            JSONObject().put("error", error.message ?: "PowerPoint export failed").toString()
        }
    }

    /** Shared validation for raster archives; uses the unchanged presentation JPEG pipeline. */
    internal suspend fun streamValidatedPageJpeg(
        source: ParcelFileDescriptor, index: Int, width: Double, height: Double,
        output: OutputStream, budget: Long, renderer: android.os.IBinder
    ): Long = streamPresentationImage(source, index, PresentationPage(width, height), output, budget, renderer)

    /** One bounded JPEG pipe at a time; no page-image files accumulate in worker scratch. */
    private suspend fun streamPresentationImage(
        source: ParcelFileDescriptor, index: Int, page: PresentationPage,
        output: OutputStream, budget: Long, renderer: android.os.IBinder
    ): Long = coroutineScope {
        val pipe = ParcelFileDescriptor.createPipe()
        val producer = async(Dispatchers.IO) {
            try {
                check(JailNativeRendererCoordinator.renderPageToJpeg(source, index, pipe[1], renderer) == true) {
                    "Renderer did not complete page ${index + 1}"
                }
            } finally { pipe[1].close() }
        }
        try {
            ParcelFileDescriptor.AutoCloseInputStream(pipe[0]).use { input ->
                val cancellation = currentCoroutineContext()
                var bytes = 0L
                var prefix = 0; var prefixBytes = 0; var trailer = 0
                fun record(buffer: ByteArray, offset: Int, count: Int) {
                    cancellation.ensureActive()
                    require(count.toLong() <= budget - bytes) { "Presentation image quota exceeded" }
                    for (n in offset until offset + minOf(count, 2 - prefixBytes)) {
                        prefix = (prefix shl 8) or (buffer[n].toInt() and 255); prefixBytes++
                    }
                    if (count >= 2) trailer = ((buffer[offset + count - 2].toInt() and 255) shl 8) or (buffer[offset + count - 1].toInt() and 255)
                    else if (count == 1) trailer = ((trailer shl 8) or (buffer[offset].toInt() and 255)) and 65535
                    output.write(buffer, offset, count)
                    bytes += count
                }
                // Decode bounds through a tee, then drain the rest. This checks a
                // real JPEG frame without allocating a second raster or buffering
                // the image. Decoder read-ahead is recorded exactly once as well.
                val recording = object : java.io.InputStream() {
                    private val single = ByteArray(1)
                    override fun read(): Int {
                        val value = input.read()
                        if (value >= 0) { single[0] = value.toByte(); record(single, 0, 1) }
                        return value
                    }
                    override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                        val read = input.read(buffer, offset, count)
                        if (read > 0) record(buffer, offset, read)
                        return read
                    }
                    override fun skip(count: Long): Long {
                        val buffer = ByteArray(8192)
                        var skipped = 0L
                        while (skipped < count) {
                            val read = read(buffer, 0, minOf(buffer.size.toLong(), count - skipped).toInt())
                            if (read < 0) break
                            skipped += read
                        }
                        return skipped
                    }
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeStream(recording, null, bounds)?.recycle()
                check(bounds.outMimeType == "image/jpeg") { "Renderer did not return a JPEG" }
                SecurityLimits.requirePixels(bounds.outWidth, bounds.outHeight)
                val aspectError = kotlin.math.abs(bounds.outWidth.toDouble() / bounds.outHeight - page.width / page.height)
                check(aspectError <= 2.0 / minOf(bounds.outWidth, bounds.outHeight)) { "Rendered page aspect ratio mismatch" }
                val buffer = ByteArray(64 * 1024)
                while (true) { val read = recording.read(buffer); if (read < 0) break }
                producer.await()
                check(bytes >= 4 && prefix == 0xffd8 && trailer == 0xffd9) { "Incomplete rendered JPEG" }
                bytes
            }
        } finally {
            runCatching { pipe[0].close() }; runCatching { pipe[1].close() }
            producer.cancel()
        }
    }

    // =========================================================================
    // Word (.docx) OpenXML Archive Builder
    // =========================================================================

    private fun writeDocxArchive(
        outputStream: OutputStream,
        content: List<OfficePageContent>,
        checkActive: () -> Unit
    ): Int {
        val zip = ZipOutputStream(outputStream)
        val media = content.flatMap { it.graphics.images }.map { it.media }.distinctBy { it.name }
        val running = WordRunningText.detect(content, checkActive)
        val numbering = if (WordNumbering.possible(content)) WordNumbering() else null
        require(5 + media.size + running.parts.size + (if (numbering == null) 0 else 1) <= SecurityLimits.MAX_ARCHIVE_FILE_COUNT) {
            "Too many Word package parts"
        }
        val numberType = if (numbering == null) "" else
            """<Override PartName="/word/numbering.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml"/>"""
        val numberRelationship = if (numbering == null) "" else
            """<Relationship Id="rIdNumbering" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/numbering" Target="numbering.xml"/>"""
        val relationshipIds = media.mapIndexed { index, image -> image.name to "rIdImage${index + 1}" }.toMap()

        // 1. [Content_Types].xml
        zip.putNextEntry(ZipEntry("[Content_Types].xml"))
        val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
    <Default Extension="xml" ContentType="application/xml"/>
    <Default Extension="png" ContentType="image/png"/>
    <Default Extension="jpg" ContentType="image/jpeg"/>
    <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
    $numberType${running.parts.joinToString("") {
        """<Override PartName="/word/${it.path}" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.${it.kind}+xml"/>"""
    }}
    <Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/>
</Types>"""
        zip.write(contentTypesXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        // 2. _rels/.rels
        zip.putNextEntry(ZipEntry("_rels/.rels"))
        val rootRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
</Relationships>"""
        zip.write(rootRelsXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        // 3. word/_rels/document.xml.rels
        zip.putNextEntry(ZipEntry("word/_rels/document.xml.rels"))
        val imageRelationships = media.joinToString("\n") { image ->
            val relationship = relationshipIds.getValue(image.name)
            """<Relationship Id="$relationship" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/${image.name}"/>"""
        }
        val docRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
    $numberRelationship${running.parts.joinToString("") {
        """<Relationship Id="${it.id}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/${it.kind}" Target="${it.path}"/>"""
    }}
    $imageRelationships
</Relationships>"""
        zip.write(docRelsXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        // 4. word/styles.xml
        zip.putNextEntry(ZipEntry("word/styles.xml"))
        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
    <w:docDefaults>
        <w:rPrDefault>
            <w:rPr>
                <w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Calibri"/>
                <w:sz w:val="22"/>
                <w:szCs w:val="22"/>
                <w:color w:val="222222"/>
            </w:rPr>
        </w:rPrDefault>
    </w:docDefaults>
    <w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style>
    <w:style w:type="paragraph" w:styleId="Heading1">
        <w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
        <w:pPr><w:keepNext/><w:outlineLvl w:val="0"/></w:pPr>
    </w:style>
    <w:style w:type="paragraph" w:styleId="Heading2">
        <w:name w:val="heading 2"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
        <w:pPr><w:keepNext/><w:outlineLvl w:val="1"/></w:pPr>
    </w:style>
    <w:style w:type="paragraph" w:styleId="Heading3">
        <w:name w:val="heading 3"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/>
        <w:pPr><w:keepNext/><w:outlineLvl w:val="2"/></w:pPr>
    </w:style>
</w:styles>"""
        zip.write(stylesXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        for (image in media) {
            zip.putNextEntry(ZipEntry("word/media/${image.name}"))
            zip.write(image.bytes)
            zip.closeEntry()
        }

        // 5. word/document.xml
        zip.putNextEntry(ZipEntry("word/document.xml"))
        val writer = OutputStreamWriter(zip, StandardCharsets.UTF_8)
        writer.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>""")
        val body = WordBodyWriter(writer, relationshipIds, ::escapeXml, numbering)
        val totalParagraphs = body.write(content, running, checkActive)
        writer.write("</w:body></w:document>")
        writer.flush()
        zip.closeEntry()

        for (part in running.parts) {
            checkActive()
            zip.putNextEntry(ZipEntry("word/${part.path}"))
            body.writeRunningText(part, content.first(), running)
            writer.flush()
            zip.closeEntry()
        }
        if (numbering != null) {
            checkActive()
            zip.putNextEntry(ZipEntry("word/numbering.xml"))
            numbering.write(writer)
            writer.flush()
            zip.closeEntry()
        }
        zip.finish()
        return totalParagraphs
    }

    // =========================================================================
    // Excel (.xlsx) OpenXML Archive Builder
    // =========================================================================

    private fun writeXlsxArchive(
        outputStream: OutputStream,
        pageCount: Int,
        pagesRows: Sequence<OfficeSheet>,
        checkActive: () -> Unit
    ): Int {
        val zip = ZipOutputStream(outputStream)
        val pageNumbers = 1..pageCount
        var totalCells = 0

        // 1. [Content_Types].xml
        zip.putNextEntry(ZipEntry("[Content_Types].xml"))
        val sheetTypes = pageNumbers.joinToString("\n") { number ->
            """<Override PartName="/xl/worksheets/sheet$number.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>"""
        }
        val contentTypesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
    <Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/>
    <Default Extension="xml" ContentType="application/xml"/>
    <Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>
    $sheetTypes
    <Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>
</Types>"""
        zip.write(contentTypesXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        // 2. _rels/.rels
        zip.putNextEntry(ZipEntry("_rels/.rels"))
        val rootRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/>
</Relationships>"""
        zip.write(rootRelsXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        // 3. xl/_rels/workbook.xml.rels
        zip.putNextEntry(ZipEntry("xl/_rels/workbook.xml.rels"))
        val sheetRelationships = pageNumbers.joinToString("\n") { number ->
            """<Relationship Id="rIdSheet$number" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet$number.xml"/>"""
        }
        val wbRelsXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
    $sheetRelationships
    <Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>
</Relationships>"""
        zip.write(wbRelsXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        // 4. xl/styles.xml
        zip.putNextEntry(ZipEntry("xl/styles.xml"))
        val decimalFormats = (1..PdfSpreadsheetRows.MAX_DECIMAL_PLACES).joinToString("") { scale ->
            """<numFmt numFmtId="${163 + scale}" formatCode="0.${"0".repeat(scale)}"/>"""
        }
        val decimalStyles = (1..PdfSpreadsheetRows.MAX_DECIMAL_PLACES).joinToString("") { scale ->
            """<xf numFmtId="${163 + scale}" fontId="0" fillId="0" borderId="0" xfId="0" applyNumberFormat="1"/>"""
        }
        val stylesXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
    <numFmts count="${PdfSpreadsheetRows.MAX_DECIMAL_PLACES}">$decimalFormats</numFmts>
    <fonts count="1">
        <font><sz val="11"/><name val="Calibri"/></font>
    </fonts>
    <fills count="2">
        <fill><patternFill patternType="none"/></fill>
        <fill><patternFill patternType="gray125"/></fill>
    </fills>
    <borders count="1">
        <border><left/><right/><top/><bottom/></border>
    </borders>
    <cellStyleXfs count="1"><xf numFmtId="0" fontId="0" fillId="0" borderId="0"/></cellStyleXfs>
    <cellXfs count="${PdfSpreadsheetRows.MAX_DECIMAL_PLACES + 1}">
        <xf numFmtId="0" fontId="0" fillId="0" borderId="0" xfId="0"/>
        $decimalStyles
    </cellXfs>
    <cellStyles count="1"><cellStyle name="Normal" xfId="0" builtinId="0"/></cellStyles>
</styleSheet>"""
        zip.write(stylesXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        // 5. xl/workbook.xml
        zip.putNextEntry(ZipEntry("xl/workbook.xml"))
        val workbookSheets = pageNumbers.joinToString("\n") { number ->
            """<sheet name="Page $number" sheetId="$number" r:id="rIdSheet$number"/>"""
        }
        val wbXml = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
    <sheets>
        $workbookSheets
    </sheets>
</workbook>"""
        zip.write(wbXml.toByteArray(StandardCharsets.UTF_8))
        zip.closeEntry()

        var extractedBytes = 0
        for ((pageIndex, pageRows) in pagesRows.withIndex()) {
            zip.putNextEntry(ZipEntry("xl/worksheets/sheet${pageIndex + 1}.xml"))
            val sheet = OutputStreamWriter(zip, Charsets.UTF_8)
            sheet.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")

            var rowIndex = 1
            for (row in pageRows.rows) {
                if (rowIndex % 128 == 1) checkActive()
                require(rowIndex <= 1_048_576 && row.size <= 16_384) { "Excel row or column limit exceeded" }
                sheet.write("<row r=\"$rowIndex\">")
                for ((column, value) in row.withIndex()) {
                    if (value.isEmpty()) continue
                    require(value.length <= 32_767) { "Excel cell text limit exceeded" }
                    extractedBytes += value.toByteArray(Charsets.UTF_8).size
                    require(extractedBytes <= SecurityLimits.MAX_TEXT_BYTES) { "Excel text limit exceeded" }
                    val cell = "${getColumnLetter(column)}$rowIndex"
                    val scale = PdfSpreadsheetRows.numberScale(value)
                    if (scale != null) {
                        sheet.write("<c r=\"$cell\" t=\"n\" s=\"$scale\"><v>$value</v></c>")
                    } else {
                        val safeText = PdfTableExtractorWorker.sanitizeCell(value, safeMode = true)
                        val text = escapeXml(PdfSpreadsheetRows.escapeLiteralCellText(safeText))
                        sheet.write("<c r=\"$cell\" t=\"inlineStr\"><is><t xml:space=\"preserve\">$text</t></is></c>")
                    }
                    totalCells++
                }
                sheet.write("</row>")
                rowIndex++
            }
            sheet.write("</sheetData>")
            if (pageRows.merges.isNotEmpty()) {
                sheet.write("""<mergeCells count="${pageRows.merges.size}">""")
                for (span in pageRows.merges) {
                    val first = getColumnLetter(span.left) + (span.top + 1)
                    val last = getColumnLetter(span.right) + (span.bottom + 1)
                    sheet.write("""<mergeCell ref="$first:$last"/>""")
                }
                sheet.write("</mergeCells>")
            }
            sheet.write("</worksheet>")
            sheet.flush()
            zip.closeEntry()
        }

        zip.finish()
        return totalCells
    }

    private fun getColumnLetter(colIndex: Int): String {
        var temp = colIndex
        val sb = StringBuilder()
        while (temp >= 0) {
            sb.insert(0, ('A'.code + (temp % 26)).toChar())
            temp = (temp / 26) - 1
        }
        return sb.toString()
    }

    // =========================================================================
    // PowerPoint (.pptx) OpenXML Archive Builder
    // =========================================================================

    private suspend fun writePptxArchive(
        outputStream: OutputStream,
        pages: List<PresentationPage>,
        image: suspend (Int, PresentationPage, OutputStream, Long) -> Long
    ) {
        val zip = ZipOutputStream(outputStream)
        val p = "http://schemas.openxmlformats.org/presentationml/2006/main"
        val a = "http://schemas.openxmlformats.org/drawingml/2006/main"
        val r = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        fun xml(name: String, body: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>" + body).toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
        fun rel(id: String, type: String, target: String) = """<Relationship Id="$id" Type="$r/$type" Target="$target"/>"""
        fun rels(name: String, body: String) = xml(name, """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$body</Relationships>""")
        val group = """<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>"""
        val types = buildString {
            append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="jpeg" ContentType="image/jpeg"/><Default Extension="png" ContentType="image/png"/><Default Extension="jpg" ContentType="image/jpeg"/>""")
            for ((name, type) in listOf("presentation.xml" to "presentation.main", "slideMasters/slideMaster1.xml" to "slideMaster", "slideLayouts/slideLayout1.xml" to "slideLayout")) {
                append("""<Override PartName="/ppt/$name" ContentType="application/vnd.openxmlformats-officedocument.presentationml.$type+xml"/>""")
            }
            append("""<Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>""")
            for (i in pages.indices) append("""<Override PartName="/ppt/slides/slide${i + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.presentationml.slide+xml"/>""")
            append("</Types>")
        }
        xml("[Content_Types].xml", types)
        rels("_rels/.rels", rel("rId1", "officeDocument", "ppt/presentation.xml"))
        rels("ppt/_rels/presentation.xml.rels", rel("rIdMaster", "slideMaster", "slideMasters/slideMaster1.xml") +
            pages.indices.joinToString("") { rel("rId${it + 1}", "slide", "slides/slide${it + 1}.xml") })
        val slideIds = pages.indices.joinToString("") { """<p:sldId id="${256 + it}" r:id="rId${it + 1}"/>""" }
        val slideWidth = 12192000L; val slideHeight = 6858000L
        xml("ppt/presentation.xml", """<p:presentation xmlns:a="$a" xmlns:r="$r" xmlns:p="$p"><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rIdMaster"/></p:sldMasterIdLst><p:sldIdLst>$slideIds</p:sldIdLst><p:sldSz cx="$slideWidth" cy="$slideHeight"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""")
        xml("ppt/slideMasters/slideMaster1.xml", """<p:sldMaster xmlns:a="$a" xmlns:r="$r" xmlns:p="$p"><p:cSld name="PDF pages"><p:spTree>$group</p:spTree></p:cSld><p:clrMap accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" bg1="lt1" bg2="lt2" folHlink="folHlink" hlink="hlink" tx1="dk1" tx2="dk2"/><p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rIdLayout"/></p:sldLayoutIdLst></p:sldMaster>""")
        rels("ppt/slideMasters/_rels/slideMaster1.xml.rels", rel("rIdLayout", "slideLayout", "../slideLayouts/slideLayout1.xml") + rel("rIdTheme", "theme", "../theme/theme1.xml"))
        xml("ppt/slideLayouts/slideLayout1.xml", """<p:sldLayout xmlns:a="$a" xmlns:r="$r" xmlns:p="$p" type="blank" preserve="1"><p:cSld name="Blank"><p:spTree>$group</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sldLayout>""")
        rels("ppt/slideLayouts/_rels/slideLayout1.xml.rels", rel("rIdMaster", "slideMaster", "../slideMasters/slideMaster1.xml"))
        val colors = listOf("dk1" to "000000", "lt1" to "FFFFFF", "dk2" to "222222", "lt2" to "EEEEEE", "accent1" to "4472C4", "accent2" to "ED7D31", "accent3" to "A5A5A5", "accent4" to "FFC000", "accent5" to "5B9BD5", "accent6" to "70AD47", "hlink" to "0000FF", "folHlink" to "800080")
            .joinToString("") { (name, color) -> """<a:$name><a:srgbClr val="$color"/></a:$name>""" }
        val solid = """<a:solidFill><a:schemeClr val="phClr"/></a:solidFill>"""
        val fonts = """<a:latin typeface="Arial"/><a:ea typeface=""/><a:cs typeface=""/>"""
        xml("ppt/theme/theme1.xml", """<a:theme xmlns:a="$a" name="PDF pages"><a:themeElements><a:clrScheme name="PDF pages">$colors</a:clrScheme><a:fontScheme name="PDF pages"><a:majorFont>$fonts</a:majorFont><a:minorFont>$fonts</a:minorFont></a:fontScheme><a:fmtScheme name="PDF pages"><a:fillStyleLst>${solid.repeat(3)}</a:fillStyleLst><a:lnStyleLst>${("<a:ln w=\"9525\">" + solid + "<a:prstDash val=\"solid\"/></a:ln>").repeat(3)}</a:lnStyleLst><a:effectStyleLst>${"<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)}</a:effectStyleLst><a:bgFillStyleLst>${solid.repeat(3)}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>""")
        var imageBytes = 0L
        val stored = mutableSetOf<String>()
        fun picture(id: Int, name: String, rid: String, x: Long, y: Long, w: Long, h: Long) =
            """<p:pic><p:nvPicPr><p:cNvPr id="$id" name="$name"/><p:cNvPicPr><a:picLocks noChangeAspect="1"/></p:cNvPicPr><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="$rid"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$w" cy="$h"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic>"""
        for ((index, page) in pages.withIndex()) {
            currentCoroutineContext().ensureActive()
            val number = index + 1
            val scale = minOf(slideWidth / page.width, slideHeight / page.height)
            val width = (page.width * scale).roundToLong().coerceIn(1L, slideWidth)
            val height = (page.height * scale).roundToLong().coerceIn(1L, slideHeight)
            val x = (slideWidth - width) / 2
            val y = (slideHeight - height) / 2
            val layout = rel("rIdLayout", "slideLayout", "../slideLayouts/slideLayout1.xml")
            val imageShape = if (page.lines.isEmpty()) {
                zip.putNextEntry(ZipEntry("ppt/media/image$number.jpeg"))
                imageBytes += image(index, page, zip, SecurityLimits.MAX_OUTPUT_BYTES - imageBytes)
                zip.closeEntry()
                val imageRel = rel("rIdImage", "image", "../media/image$number.jpeg")
                rels("ppt/slides/_rels/slide$number.xml.rels", imageRel + layout)
                picture(2, "PDF page $number", "rIdImage", x, y, width, height)
            } else {
                val relationships = StringBuilder(layout)
                val pictures = StringBuilder()
                for ((i, drawing) in page.drawings.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val media = drawing.media
                    val path = "media/${media.name}"
                    if (stored.add(path)) {
                        imageBytes += media.bytes.size
                        require(imageBytes <= SecurityLimits.MAX_OUTPUT_BYTES)
                        require(11L + pages.size * 3L + stored.size <= SecurityLimits.MAX_ARCHIVE_FILE_COUNT)
                        zip.putNextEntry(ZipEntry("ppt/$path"))
                        zip.write(media.bytes)
                        zip.closeEntry()
                    }
                    val rid = "rIdPic$i"
                    relationships.append(rel(rid, "image", "../$path"))
                    val box = drawing.bounds
                    val left = (box.left * scale).roundToLong().coerceIn(0L, width - 1)
                    val top = (box.top * scale).roundToLong().coerceIn(0L, height - 1)
                    val w = (box.width() * scale).roundToLong().coerceIn(1L, width - left)
                    val h = (box.height() * scale).roundToLong().coerceIn(1L, height - top)
                    pictures.append(picture(i + 2, "Image ${i + 1}", rid, x + left, y + top, w, h))
                }
                rels("ppt/slides/_rels/slide$number.xml.rels", relationships.toString())
                pictures.toString()
            }
            zip.putNextEntry(ZipEntry("ppt/slides/slide$number.xml"))
            val writer = OutputStreamWriter(zip, StandardCharsets.UTF_8)
            writer.write("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
<p:sld xmlns:a="$a" xmlns:r="$r" xmlns:p="$p"><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></p:bgPr></p:bg><p:spTree>$group""")
            writer.write(imageShape)
            for ((lineIndex, line) in page.lines.withIndex()) {
                currentCoroutineContext().ensureActive()
                writeSlideTextBox(writer, line, lineIndex + 2 + page.drawings.size, scale, x, y, width, height)
            }
            writer.write("</p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>")
            writer.flush()
            zip.closeEntry()
        }
        zip.finish()
    }

    private fun writeSlideTextBox(
        writer: OutputStreamWriter,
        line: PdfOfficeText.Line,
        id: Int,
        scale: Double,
        pageX: Long,
        pageY: Long,
        pageWidth: Long,
        pageHeight: Long
    ) {
        val left = (line.left * scale).roundToLong().coerceIn(0, pageWidth - 1)
        val top = ((line.baseline - line.points) * scale).roundToLong().coerceIn(0, pageHeight - 1)
        val width = ((line.right - line.left + line.points / 2) * scale).roundToLong()
            .coerceIn(1, pageWidth - left)
        val height = (line.points * scale * 1.25).roundToLong().coerceIn(1, pageHeight - top)
        writer.write("""<p:sp><p:nvSpPr><p:cNvPr id="$id" name="Text ${id - 1}"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr>""")
        writer.write("""<p:spPr><a:xfrm><a:off x="${pageX + left}" y="${pageY + top}"/><a:ext cx="$width" cy="$height"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr>""")
        writer.write("""<p:txBody><a:bodyPr wrap="none" lIns="0" tIns="0" rIns="0" bIns="0"/><a:lstStyle/><a:p>""")
        for (run in line.runs) {
            val size = (run.style.size * 50 * scale / 12700).roundToLong().coerceIn(100, 40000)
            val bold = if (run.style.bold) 1 else 0
            val italic = if (run.style.italic) 1 else 0
            writer.write("""<a:r><a:rPr sz="$size" b="$bold" i="$italic"/><a:t>${escapeXml(run.text)}</a:t></a:r>""")
        }
        writer.write("</a:p></p:txBody></p:sp>")
    }

    private val INVALID_XML_CONTROL_CHARS = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]")

    private fun escapeXml(text: String): String {
        val sanitized = INVALID_XML_CONTROL_CHARS.replace(text, "")
        return sanitized
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")
    }
}
