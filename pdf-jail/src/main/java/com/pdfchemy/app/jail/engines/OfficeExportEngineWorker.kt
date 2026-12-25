package com.pdfchemy.app.jail.engines

import android.content.Context
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.logic.OfficeFormat
import com.pdfchemy.app.logic.OfficeExportReport

import com.pdfchemy.app.sandbox.JailNativeRendererCoordinator
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import android.graphics.BitmapFactory
import com.pdfchemy.app.security.SecurityLimits
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import com.pdfchemy.app.jail.capabilityInput as FileInputStream
import com.pdfchemy.app.jail.boundedFileOutput as FileOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object OfficeExportEngineWorker {
    private data class WordLine(val text: String, val heading: Int, val bold: Boolean)
    private data class WordImage(
        val name: String,
        val bytes: ByteArray,
        val width: Int,
        val height: Int
    )
    private data class WordPage(
        val widthPoints: Float,
        val heightPoints: Float,
        val lines: List<WordLine>,
        val images: List<WordImage>
    )

    private class WordImageCollector {
        private val identities = java.util.IdentityHashMap<com.tom_roush.pdfbox.cos.COSBase, WordImage>()
        private var totalBytes = 0L

        fun collect(page: com.tom_roush.pdfbox.pdmodel.PDPage): List<WordImage> {
            val images = mutableListOf<WordImage>()
            val forms = java.util.IdentityHashMap<com.tom_roush.pdfbox.cos.COSBase, Boolean>()
            fun visit(resources: com.tom_roush.pdfbox.pdmodel.PDResources?, depth: Int) {
                if (resources == null) return
                require(depth <= 32) { "PDF form nesting quota exceeded" }
                for (name in resources.xObjectNames) {
                    when (val xObject = resources.getXObject(name)) {
                        is com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject -> {
                            val existing = identities[xObject.cosObject]
                            if (existing != null) {
                                images.add(existing)
                                continue
                            }
                            SecurityLimits.enforceItemCount(identities.size + 1, SecurityLimits.MAX_OUTPUT_FILES, "Word images")
                            val bitmap = SafePdfImage.decode(xObject)
                            val image = try {
                                val png = bitmap.hasAlpha()
                                val output = java.io.ByteArrayOutputStream()
                                check(bitmap.compress(if (png) android.graphics.Bitmap.CompressFormat.PNG else android.graphics.Bitmap.CompressFormat.JPEG,
                                    92, com.pdfchemy.app.security.BoundedOutputStream(output, 16L * 1024 * 1024))) {
                                    "Could not encode Word image"
                                }
                                WordImage("image_${identities.size + 1}.${if (png) "png" else "jpg"}",
                                    output.toByteArray(), bitmap.width, bitmap.height)
                            } finally {
                                bitmap.recycle()
                            }
                            totalBytes += image.bytes.size
                            require(totalBytes <= 64L * 1024 * 1024) { "Word image quota exceeded" }
                            identities[xObject.cosObject] = image
                            images.add(image)
                        }
                        is com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject ->
                            if (forms.put(xObject.cosObject, true) == null) visit(xObject.resources, depth + 1)
                    }
                }
            }
            visit(page.resources, 0)
            return images
        }
    }

    private fun readWordPages(document: PDDocument): List<WordPage> {
        require(document.numberOfPages in 1..SecurityLimits.MAX_OUTPUT_FILES) { "No readable pages or page quota exceeded" }
        val positioned = (0 until document.numberOfPages).map { PdfPositionedTextExtractor.extractPage(document, it) }
        val sizes = positioned.flatten().map { it.fontSize }.sorted()
        val bodySize = if (sizes.isEmpty()) 11f else sizes[sizes.size / 2]
        val images = WordImageCollector()
        return positioned.mapIndexed { index, lines ->
            val page = document.getPage(index)
            val box = page.cropBox
            val rotation = ((page.rotation % 360) + 360) % 360
            require(rotation in listOf(0, 90, 180, 270)) { "Invalid page rotation" }
            val width = if (rotation == 90 || rotation == 270) box.height else box.width
            val height = if (rotation == 90 || rotation == 270) box.width else box.height
            require(width.isFinite() && height.isFinite() && width > 0 && height > 0) { "Invalid page dimensions" }
            WordPage(width, height, lines.map { line ->
                val heading = when {
                    line.text.length <= 180 && line.fontSize >= bodySize * 1.6f -> 1
                    line.text.length <= 180 && line.fontSize >= bodySize * 1.25f -> 2
                    line.text.length <= 120 && line.bold && line.fontSize > bodySize * 1.05f -> 3
                    else -> 0
                }
                WordLine(line.text, heading, line.bold)
            }, images.collect(page))
        }
    }

    fun exportToWord(context: Context, sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor): String {
        return try {
            var doc: PDDocument? = null
            var totalItems = 0
            var pageCount = 0
            try {
                FileInputStream(sourceFd.fileDescriptor).use { inStream ->
                    doc = PDDocument.load(inStream, com.pdfchemy.app.jail.JailMemory.settings())
                }
                val pages = readWordPages(doc!!)
                pageCount = pages.size
                FileOutputStream(targetFd.fileDescriptor).use { out ->
                    totalItems = writeDocxArchive(out, pages)
                }
            } finally {
                try { doc?.close() } catch (_: Exception) {}
            }
            val outSize = com.pdfchemy.app.jail.JailScratch.outputSize(targetFd.fileDescriptor)
            JSONObject().put("success", true).put("pageCount", pageCount)
                .put("outputSizeBytes", outSize).put("itemsExtracted", totalItems).toString()
        } catch (e: Exception) {
            JSONObject().put("error", e.message).toString()
        }
    }

    fun exportToExcel(context: Context, sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor): String {
        return try {
            var doc: PDDocument? = null
            var totalCells = 0
            var pageCount = 0
            try {
                FileInputStream(sourceFd.fileDescriptor).use { inStream ->
                    doc = PDDocument.load(inStream, com.pdfchemy.app.jail.JailMemory.settings())
                }
                
                pageCount = doc!!.numberOfPages
                val pagesRows = PdfTableExtractorWorker.extractRowsByPage(doc!!)
                FileOutputStream(targetFd.fileDescriptor).use { out ->
                    totalCells = writeXlsxArchive(out, pagesRows)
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
        } catch (e: Exception) {
            JSONObject().put("error", e.message).toString()
        }
    }

    private data class PresentationPage(val width: Double, val height: Double)

    fun exportToPowerPoint(context: Context, sourceFd: ParcelFileDescriptor, targetFd: ParcelFileDescriptor, rendererBinder: android.os.IBinder? = null): String {
        return try {
            checkNotNull(rendererBinder) { "PowerPoint export requires the isolated renderer" }
            val pages = FileInputStream(sourceFd.fileDescriptor).use { input ->
                PDDocument.load(input, com.pdfchemy.app.jail.JailMemory.settings()).use { document ->
                    require(document.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT) { "No readable pages or page quota exceeded" }
                    document.pages.map { page ->
                        val box = page.cropBox
                        val rotation = ((page.rotation % 360) + 360) % 360
                        require(rotation in listOf(0, 90, 180, 270)) { "Invalid page rotation" }
                        val width = box.width.toDouble(); val height = box.height.toDouble()
                        require(width.isFinite() && height.isFinite() && width > 0 && height > 0) { "Invalid page dimensions" }
                        if (rotation == 90 || rotation == 270) PresentationPage(height, width)
                        else PresentationPage(width, height)
                    }
                }
            }
            runBlocking {
                val count = JailNativeRendererCoordinator.getPageCount(sourceFd, rendererBinder)
                check(count == pages.size) { "Renderer page count does not match the PDF" }
                FileOutputStream(targetFd.fileDescriptor).use { output ->
                    writePptxArchive(output, pages) { index, page, zip, budget ->
                        streamPresentationImage(sourceFd, index, page, zip, budget, rendererBinder)
                    }
                }
            }
            JSONObject().put("success", true).put("pageCount", pages.size)
                .put("outputSizeBytes", com.pdfchemy.app.jail.JailScratch.outputSize(targetFd.fileDescriptor))
                .put("itemsExtracted", pages.size).toString()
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

    private fun writeDocxArchive(outputStream: OutputStream, pages: List<WordPage>): Int {
        val zip = ZipOutputStream(outputStream)
        val media = pages.flatMap { it.images }.distinctBy { it.name }
        var totalItems = 0
        fun entry(name: String, xml: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(xml.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
        entry("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="png" ContentType="image/png"/><Default Extension="jpg" ContentType="image/jpeg"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>""")
        entry("_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""")
        val imageRelationships = media.mapIndexed { index, image ->
            """<Relationship Id="rIdImage${index + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/image" Target="media/${image.name}"/>"""
        }.joinToString("")
        entry("word/_rels/document.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/>$imageRelationships</Relationships>""")
        entry("word/styles.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Calibri"/><w:sz w:val="22"/><w:szCs w:val="22"/><w:color w:val="222222"/></w:rPr></w:rPrDefault></w:docDefaults><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style><w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:pPr><w:keepNext/><w:spacing w:before="240" w:after="120"/></w:pPr><w:rPr><w:b/><w:sz w:val="32"/></w:rPr></w:style><w:style w:type="paragraph" w:styleId="Heading2"><w:name w:val="heading 2"/><w:basedOn w:val="Normal"/><w:pPr><w:keepNext/><w:spacing w:before="200" w:after="100"/></w:pPr><w:rPr><w:b/><w:sz w:val="28"/></w:rPr></w:style><w:style w:type="paragraph" w:styleId="Heading3"><w:name w:val="heading 3"/><w:basedOn w:val="Normal"/><w:pPr><w:keepNext/><w:spacing w:before="160" w:after="80"/></w:pPr><w:rPr><w:b/><w:sz w:val="24"/></w:rPr></w:style></w:styles>""")
        for (image in media) {
            zip.putNextEntry(ZipEntry("word/media/${image.name}"))
            zip.write(image.bytes)
            zip.closeEntry()
        }

        val document = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships" xmlns:wp="http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" xmlns:pic="http://schemas.openxmlformats.org/drawingml/2006/picture"><w:body>""")
        val relationshipIds = media.mapIndexed { index, image -> image.name to "rIdImage${index + 1}" }.toMap()
        var drawingId = 0
        fun section(page: WordPage, nextPage: Boolean): String {
            val width = (page.widthPoints * 20f).roundToInt()
            val height = (page.heightPoints * 20f).roundToInt()
            require(width in 1..31680 && height in 1..31680) { "PDF page dimensions exceed the Word format quota" }
            val margin = minOf(1440, (minOf(width, height) / 10f).roundToInt()).coerceAtLeast(1)
            val orientation = if (width > height) " w:orient=\"landscape\"" else ""
            return "<w:sectPr>${if (nextPage) "<w:type w:val=\"nextPage\"/>" else ""}<w:pgSz w:w=\"$width\" w:h=\"$height\"$orientation/><w:pgMar w:top=\"$margin\" w:right=\"$margin\" w:bottom=\"$margin\" w:left=\"$margin\"/></w:sectPr>"
        }
        pages.forEachIndexed { pageIndex, page ->
            for (line in page.lines) {
                val value = escapeXml(line.text)
                if (value.isEmpty()) continue
                totalItems++
                document.append("<w:p>")
                if (line.heading > 0) document.append("<w:pPr><w:pStyle w:val=\"Heading${line.heading}\"/></w:pPr>")
                document.append("<w:r>")
                if (line.bold && line.heading == 0) document.append("<w:rPr><w:b/></w:rPr>")
                document.append("<w:t xml:space=\"preserve\">$value</w:t></w:r></w:p>")
            }
            for (image in page.images) {
                totalItems++
                val marginPoints = minOf(72f, minOf(page.widthPoints, page.heightPoints) / 10f)
                val availableWidth = (page.widthPoints - marginPoints * 2).coerceAtLeast(1f)
                val availableHeight = (page.heightPoints - marginPoints * 2).coerceAtLeast(1f)
                val scale = minOf(1f, availableWidth / image.width.toFloat(), availableHeight / image.height.toFloat())
                val width = (image.width * scale * 12700).roundToLong().coerceAtLeast(1)
                val height = (image.height * scale * 12700).roundToLong().coerceAtLeast(1)
                val id = ++drawingId
                val relationship = relationshipIds.getValue(image.name)
                document.append("""<w:p><w:r><w:drawing><wp:inline distT="0" distB="0" distL="0" distR="0"><wp:extent cx="$width" cy="$height"/><wp:effectExtent l="0" t="0" r="0" b="0"/><wp:docPr id="$id" name="PDF image $id"/><wp:cNvGraphicFramePr><a:graphicFrameLocks noChangeAspect="1"/></wp:cNvGraphicFramePr><a:graphic><a:graphicData uri="http://schemas.openxmlformats.org/drawingml/2006/picture"><pic:pic><pic:nvPicPr><pic:cNvPr id="0" name="${escapeXml(image.name)}"/><pic:cNvPicPr/></pic:nvPicPr><pic:blipFill><a:blip r:embed="$relationship"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill><pic:spPr><a:xfrm><a:off x="0" y="0"/><a:ext cx="$width" cy="$height"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></pic:spPr></pic:pic></a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>""")
            }
            if (pageIndex < pages.lastIndex) document.append("<w:p><w:pPr>${section(page, true)}</w:pPr></w:p>")
        }
        document.append(section(pages.last(), false)).append("</w:body></w:document>")
        entry("word/document.xml", document.toString())
        zip.finish()
        return totalItems
    }

    // =========================================================================
    // Excel (.xlsx) OpenXML Archive Builder
    // =========================================================================

    private val EXCEL_NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[Ee][+-]?[0-9]+)?")

    private fun writeXlsxArchive(outputStream: OutputStream, pagesRows: List<List<List<String>>>): Int {
        val zip = ZipOutputStream(outputStream)
        var totalCells = 0
        fun entry(name: String, xml: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(xml.toByteArray(StandardCharsets.UTF_8))
            zip.closeEntry()
        }
        val sheetTypes = pagesRows.indices.joinToString("") {
            """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>"""
        }
        entry("[Content_Types].xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>$sheetTypes<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/></Types>""")
        entry("_rels/.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
        val sheetRelationships = pagesRows.indices.joinToString("") {
            """<Relationship Id="rIdSheet${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>"""
        }
        entry("xl/_rels/workbook.xml.rels", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$sheetRelationships<Relationship Id="rIdStyles" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>""")
        entry("xl/styles.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><fonts count="1"><font><sz val="11"/><name val="Calibri"/></font></fonts><fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills><borders count="1"><border><left/><right/><top/><bottom/></border></borders><cellXfs count="1"><xf fontId="0" fillId="0" borderId="0"/></cellXfs></styleSheet>""")
        val sheets = pagesRows.indices.joinToString("") {
            """<sheet name="Page ${it + 1}" sheetId="${it + 1}" r:id="rIdSheet${it + 1}"/>"""
        }
        entry("xl/workbook.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>$sheets</sheets></workbook>""")

        pagesRows.forEachIndexed { pageIndex, rows ->
            val sheet = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
            rows.forEachIndexed { rowIndex, tokens ->
                if (tokens.isEmpty()) return@forEachIndexed
                require(rowIndex < 1_048_576 && tokens.size <= 16_384) { "PDF table exceeds Excel row or column limits" }
                val rowNumber = rowIndex + 1
                sheet.append("<row r=\"$rowNumber\">")
                tokens.forEachIndexed { columnIndex, token ->
                    val cellRef = "${getColumnLetter(columnIndex)}$rowNumber"
                    if (token.matches(EXCEL_NUMBER)) {
                        sheet.append("<c r=\"$cellRef\" t=\"n\"><v>$token</v></c>")
                    } else {
                        val cleanText = escapeXml(PdfTableExtractorWorker.sanitizeCell(token, true))
                        sheet.append("<c r=\"$cellRef\" t=\"inlineStr\"><is><t xml:space=\"preserve\">$cleanText</t></is></c>")
                    }
                    totalCells++
                }
                sheet.append("</row>")
            }
            sheet.append("</sheetData></worksheet>")
            entry("xl/worksheets/sheet${pageIndex + 1}.xml", sheet.toString())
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
            append("""<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Default Extension="jpeg" ContentType="image/jpeg"/>""")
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
        for ((index, page) in pages.withIndex()) {
            currentCoroutineContext().ensureActive()
            val number = index + 1
            zip.putNextEntry(ZipEntry("ppt/media/image$number.jpeg"))
            imageBytes += image(index, page, zip, SecurityLimits.MAX_OUTPUT_BYTES - imageBytes)
            zip.closeEntry()
            rels("ppt/slides/_rels/slide$number.xml.rels", rel("rIdImage", "image", "../media/image$number.jpeg") + rel("rIdLayout", "slideLayout", "../slideLayouts/slideLayout1.xml"))
            val scale = minOf(slideWidth / page.width, slideHeight / page.height)
            val width = (page.width * scale).roundToLong().coerceIn(1L, slideWidth)
            val height = (page.height * scale).roundToLong().coerceIn(1L, slideHeight)
            val x = (slideWidth - width) / 2; val y = (slideHeight - height) / 2
            xml("ppt/slides/slide$number.xml", """<p:sld xmlns:a="$a" xmlns:r="$r" xmlns:p="$p"><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="FFFFFF"/></a:solidFill></p:bgPr></p:bg><p:spTree>$group<p:pic><p:nvPicPr><p:cNvPr id="2" name="PDF page $number"/><p:cNvPicPr><a:picLocks noChangeAspect="1"/></p:cNvPicPr><p:nvPr/></p:nvPicPr><p:blipFill><a:blip r:embed="rIdImage"/><a:stretch><a:fillRect/></a:stretch></p:blipFill><p:spPr><a:xfrm><a:off x="$x" y="$y"/><a:ext cx="$width" cy="$height"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom></p:spPr></p:pic></p:spTree></p:cSld><p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr></p:sld>""")
        }
        zip.finish()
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
