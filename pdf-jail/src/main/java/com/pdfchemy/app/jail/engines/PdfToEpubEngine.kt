package com.pdfchemy.app.jail.engines

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.pdfchemy.app.jail.AppLogger
import com.pdfchemy.app.jail.FdZipFile
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.jail.JailScratch
import com.pdfchemy.app.security.BoundedOutputStream
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.action.PDActionURI
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.IdentityHashMap
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.math.roundToInt

object PdfToEpubEngine {
    private const val MAX_CONTAINER_CHARS = 64_000
    private const val MAX_OPF_CHARS = 1_000_000
    private const val MAX_CHAPTER_CHARS = 4_000_000
    private const val MAX_BOOK_TEXT_CHARS = 32_000_000
    private const val MAX_IMAGE_BYTES = 16L * 1024 * 1024
    private const val MAX_TOTAL_IMAGE_BYTES = 64L * 1024 * 1024

    private data class Glyph(
        val text: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val fontSize: Float,
        val bold: Boolean
    )

    private data class TextLine(
        val text: String,
        val x: Float,
        val y: Float,
        val width: Float,
        val height: Float,
        val fontSize: Float,
        val bold: Boolean,
        val href: String? = null
    )

    private data class LinkContent(val uri: String, val rectangle: PDRectangle)
    private data class ImageData(
        val fileName: String,
        val mediaType: String,
        val bytes: ByteArray,
        val width: Int,
        val height: Int
    )
    private data class PageContent(
        val lines: List<TextLine>,
        val images: List<ImageData>
    )

    private class PdfImageCollector {
        val identities = IdentityHashMap<com.tom_roush.pdfbox.cos.COSBase, ImageData>()
        private var totalBytes = 0L

        fun collect(page: PDPage): List<ImageData> {
            val images = mutableListOf<ImageData>()
            val forms = IdentityHashMap<com.tom_roush.pdfbox.cos.COSBase, Boolean>()
            fun visit(resources: com.tom_roush.pdfbox.pdmodel.PDResources?, depth: Int) {
                if (resources == null) return
                require(depth <= 32) { "PDF form nesting quota exceeded" }
                for (name in resources.xObjectNames) {
                    when (val xObject = resources.getXObject(name)) {
                        is PDImageXObject -> {
                            val existing = identities[xObject.cosObject]
                            if (existing != null) {
                                images.add(existing)
                            } else {
                                SecurityLimits.enforceItemCount(identities.size + 1, SecurityLimits.MAX_OUTPUT_FILES, "EPUB images")
                                val image = encodePdfImage(xObject, identities.size + 1)
                                totalBytes += image.bytes.size
                                require(totalBytes <= MAX_TOTAL_IMAGE_BYTES) { "EPUB image quota exceeded" }
                                identities[xObject.cosObject] = image
                                images.add(image)
                            }
                        }
                        is PDFormXObject -> if (forms.put(xObject.cosObject, true) == null) visit(xObject.resources, depth + 1)
                    }
                }
            }
            visit(page.resources, 0)
            return images
        }
    }

    private sealed interface EpubBlock {
        data class Text(val value: String, val heading: Int = 0, val href: String? = null) : EpubBlock
        data class Image(val path: String, val alt: String) : EpubBlock
        data class Table(val rows: List<List<String>>) : EpubBlock
    }
    private data class Chapter(val title: String, val blocks: MutableList<EpubBlock>)
    private data class ManifestItem(val path: String, val mediaType: String, val properties: String)

    /** Converts PDF text, outline chapters, external links, and embedded images to reflowable EPUB 3. */
    suspend fun pdfToEpub(
        context: Context,
        inputStream: InputStream,
        outputStream: java.io.OutputStream,
        bookTitle: String = "Untitled E-Book",
        authorName: String = "Unknown Author"
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        PDFBoxResourceLoader.init(context)
        var document: PDDocument? = null
        var tempEpubFile: File? = null
        try {
            document = PDDocument.load(inputStream, JailMemory.settings())
            val pageCount = document.numberOfPages
            require(pageCount in 1..SecurityLimits.MAX_OUTPUT_FILES) { "PDF page count is outside the EPUB conversion quota" }
            val outlineTitles = readOutlineTitles(document)
            val imageCollector = PdfImageCollector()
            val pages = (0 until pageCount).map { pageIndex ->
                currentCoroutineContext().ensureActive()
                extractPdfPage(document!!, pageIndex, imageCollector)
            }
            val detectedLang = document.documentCatalog.language?.takeIf { it.isNotBlank() }
                ?: Locale.getDefault().language
            val chapters = buildPdfChapters(pages, outlineTitles, bookTitle)
            val media = pages.flatMap { it.images }.distinctBy { it.fileName }
            document.close()
            document = null

            val tempFile = JailScratch.namedFile("ebook_${System.currentTimeMillis()}.epub")
            tempEpubFile = tempFile
            val bookId = "urn:uuid:${UUID.randomUUID()}"
            writeEpub(tempFile, bookId, bookTitle, authorName, detectedLang, chapters, media)
            com.pdfchemy.app.jail.CapabilityIo.input(tempFile).use { it.copyTo(outputStream) }
            tempFile.delete()
            tempEpubFile = null
            Result.success(true)
        } catch (error: Exception) {
            AppLogger.e("PdfToEpubEngine: Error converting PDF to EPUB", error)
            Result.failure(error)
        } finally {
            runCatching { document?.close() }
            runCatching { inputStream.close() }
            tempEpubFile?.delete()
        }
    }

    private fun readOutlineTitles(document: PDDocument): Map<Int, String> {
        val titles = mutableMapOf<Int, String>()
        val outline = document.documentCatalog.documentOutline ?: return emptyMap()
        fun collect(node: com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode, depth: Int) {
            require(depth <= 64) { "PDF outline nesting quota exceeded" }
            var current = node.firstChild
            var count = 0
            while (current != null) {
                require(++count <= SecurityLimits.MAX_BOOKMARKS) { "PDF outline entry quota exceeded" }
                val page = (current.destination as? com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageDestination)
                    ?.retrievePageNumber() ?: -1
                val title = current.title?.trim()
                if (page >= 0 && !title.isNullOrEmpty()) titles.putIfAbsent(page, title)
                if (current.hasChildren()) collect(current, depth + 1)
                current = current.nextSibling
            }
        }
        collect(outline, 0)
        return titles
    }

    private fun extractPdfPage(document: PDDocument, pageIndex: Int, imageCollector: PdfImageCollector): PageContent {
        val page = document.getPage(pageIndex)
        val glyphs = mutableListOf<Glyph>()
        val stripper = object : PDFTextStripper() {
            override fun processTextPosition(text: TextPosition) {
                val value = text.unicode
                if (!value.isNullOrEmpty()) {
                    val fontSize = text.fontSizeInPt.takeIf { it.isFinite() && it > 0f }
                        ?: text.heightDir.takeIf { it.isFinite() && it > 0f } ?: 11f
                    glyphs.add(Glyph(
                        value,
                        text.xDirAdj,
                        text.yDirAdj,
                        text.widthDirAdj,
                        text.heightDir,
                        fontSize,
                        text.font?.name?.contains("bold", ignoreCase = true) == true
                    ))
                }
                super.processTextPosition(text)
            }
        }
        stripper.startPage = pageIndex + 1
        stripper.endPage = pageIndex + 1
        stripper.writeText(document, java.io.StringWriter())

        val lines = mutableListOf<MutableList<Glyph>>()
        for (glyph in glyphs.sortedWith(compareBy({ it.y }, { it.x }))) {
            val line = lines.lastOrNull()
            val referenceY = line?.firstOrNull()?.y
            if (line == null || referenceY == null || abs(glyph.y - referenceY) > maxOf(2f, glyph.height * 0.45f)) {
                lines.add(mutableListOf(glyph))
            } else {
                line.add(glyph)
            }
        }
        val links = page.annotations.mapNotNull { annotation ->
            val link = annotation as? PDAnnotationLink ?: return@mapNotNull null
            val uri = (link.action as? PDActionURI)?.uri?.let(::safeExternalLink) ?: return@mapNotNull null
            link.rectangle?.let { LinkContent(uri, it) }
        }
        val pageHeight = page.cropBox.height
        val textLines = lines.mapNotNull { lineGlyphs ->
            val sorted = lineGlyphs.sortedBy { it.x }
            val content = StringBuilder()
            var previous: Glyph? = null
            for (glyph in sorted) {
                val prior = previous
                if (prior != null && !content.endsWith(' ') && !glyph.text.startsWith(' ') &&
                    glyph.x - (prior.x + prior.width) > maxOf(1f, prior.fontSize * 0.16f)
                ) content.append(' ')
                content.append(glyph.text)
                previous = glyph
            }
            val value = content.toString().replace(Regex("\\s+"), " ").trim()
            if (value.isEmpty()) return@mapNotNull null
            val first = sorted.first()
            val last = sorted.last()
            val top = sorted.minOf { it.y }
            val bottom = sorted.maxOf { it.y + it.height }
            val left = first.x
            val right = last.x + last.width
            val href = links.firstOrNull { link ->
                val rect = link.rectangle
                val linkTop = pageHeight - rect.upperRightY
                val linkBottom = pageHeight - rect.lowerLeftY
                right >= rect.lowerLeftX - 2f && left <= rect.upperRightX + 2f &&
                    bottom >= linkTop - 2f && top <= linkBottom + 2f
            }?.uri
            val nonBlank = sorted.filter { it.text.isNotBlank() }
            TextLine(
                value,
                left,
                top,
                right - left,
                bottom - top,
                nonBlank.maxOfOrNull { it.fontSize } ?: 11f,
                nonBlank.count { it.bold } * 2 >= nonBlank.size.coerceAtLeast(1),
                href
            )
        }
        return PageContent(textLines, imageCollector.collect(page))
    }

    private fun encodePdfImage(image: PDImageXObject, number: Int): ImageData {
        val bitmap = SafePdfImage.decode(image)
        try {
            val png = bitmap.hasAlpha()
            val output = ByteArrayOutputStream()
            check(bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 92,
                BoundedOutputStream(output, MAX_IMAGE_BYTES))) { "Could not encode PDF image" }
            return ImageData("image_$number.${if (png) "png" else "jpg"}",
                if (png) "image/png" else "image/jpeg", output.toByteArray(), bitmap.width, bitmap.height)
        } finally {
            bitmap.recycle()
        }
    }

    private fun buildPdfChapters(
        pages: List<PageContent>, outlineTitles: Map<Int, String>, bookTitle: String
    ): List<Chapter> {
        val bodySize = pages.flatMap { it.lines }.map { it.fontSize }.sorted()
            .let { if (it.isEmpty()) 11f else it[it.size / 2] }
        val chapters = mutableListOf<Chapter>()
        pages.forEachIndexed { pageIndex, page ->
            val outline = outlineTitles[pageIndex]
            if (chapters.isEmpty() || outline != null) {
                chapters.add(Chapter(outline ?: if (pageIndex == 0) bookTitle else "Page ${pageIndex + 1}", mutableListOf()))
            }
            val chapter = chapters.last()
            var previousLine: TextLine? = null
            for (line in page.lines) {
                val heading = when {
                    line.text.length <= 180 && line.fontSize >= bodySize * 1.6f -> 1
                    line.text.length <= 180 && line.fontSize >= bodySize * 1.25f -> 2
                    line.text.length <= 120 && line.bold && line.fontSize > bodySize * 1.05f -> 3
                    else -> 0
                }
                val previous = previousLine
                val last = chapter.blocks.lastOrNull()
                val canMerge = heading == 0 && previous != null && last is EpubBlock.Text && last.heading == 0 &&
                    last.href == line.href && abs(line.x - previous.x) <= bodySize * 2 &&
                    line.y - previous.y <= bodySize * 2.2f
                if (canMerge) {
                    chapter.blocks[chapter.blocks.lastIndex] = EpubBlock.Text("${last.value} ${line.text}", href = line.href)
                } else {
                    chapter.blocks.add(EpubBlock.Text(line.text, heading, line.href))
                }
                previousLine = line
            }
            for (image in page.images) {
                chapter.blocks.add(EpubBlock.Image("images/${image.fileName}", "Image from PDF page ${pageIndex + 1}"))
            }
            previousLine = null
        }
        return chapters.ifEmpty { listOf(Chapter(bookTitle, mutableListOf())) }
    }

    private fun writeEpub(
        file: File,
        bookId: String,
        bookTitle: String,
        authorName: String,
        language: String,
        chapters: List<Chapter>,
        media: List<ImageData>
    ) {
        com.pdfchemy.app.jail.boundedFileOutput(file).use { fileOutput ->
            ZipOutputStream(fileOutput).use { zip ->
                val mimeBytes = "application/epub+zip".toByteArray(Charsets.US_ASCII)
                val mimeEntry = ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = mimeBytes.size.toLong()
                    compressedSize = size
                    setCrc(CRC32().apply { update(mimeBytes) }.value)
                }
                zip.putNextEntry(mimeEntry); zip.write(mimeBytes); zip.closeEntry()
                fun textEntry(name: String, value: String) {
                    zip.putNextEntry(ZipEntry(name)); zip.write(value.toByteArray(Charsets.UTF_8)); zip.closeEntry()
                }
                textEntry("META-INF/container.xml", """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container"><rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles></container>""")
                textEntry("OEBPS/stylesheet.css", """body { font-family: sans-serif; line-height: 1.55; margin: 5% 8%; color: #1a1a1a; }
h1, h2, h3 { line-height: 1.25; margin-top: 1.4em; }
p { margin: .65em 0; }
a { color: #0645ad; }
figure { margin: 1.2em 0; text-align: center; }
img { display: block; max-width: 100%; max-height: 85vh; height: auto; margin: 0 auto; }
figcaption { font-size: .85em; color: #555; }
table { border-collapse: collapse; width: 100%; margin: 1em 0; }
th, td { border: 1px solid #888; padding: .35em; text-align: left; }
@media (prefers-color-scheme: dark) { body { color: #e0e0e0; background: #121212; } a { color: #8ab4f8; } }""")
                for (image in media) {
                    zip.putNextEntry(ZipEntry("OEBPS/images/${image.fileName}"))
                    zip.write(image.bytes)
                    zip.closeEntry()
                }
                chapters.forEachIndexed { index, chapter ->
                    val body = chapter.blocks.joinToString("\n") { block -> epubBlockHtml(block) }
                    textEntry("OEBPS/chapter_${index + 1}.xhtml", """<?xml version="1.0" encoding="utf-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="${escapeHtml(language)}"><head><title>${escapeHtml(chapter.title)}</title><link rel="stylesheet" type="text/css" href="stylesheet.css"/></head><body><h1>${escapeHtml(chapter.title)}</h1>
$body
</body></html>""")
                }
                val navigation = chapters.indices.joinToString("") { """<li><a href="chapter_${it + 1}.xhtml">${escapeHtml(chapters[it].title)}</a></li>""" }
                textEntry("OEBPS/nav.xhtml", """<?xml version="1.0" encoding="utf-8"?><html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="${escapeHtml(language)}"><head><title>Table of Contents</title></head><body><nav epub:type="toc" id="toc"><h1>Table of Contents</h1><ol>$navigation</ol></nav></body></html>""")
                val navPoints = chapters.indices.joinToString("") { """<navPoint id="np_${it + 1}" playOrder="${it + 1}"><navLabel><text>${escapeHtml(chapters[it].title)}</text></navLabel><content src="chapter_${it + 1}.xhtml"/></navPoint>""" }
                textEntry("OEBPS/toc.ncx", """<?xml version="1.0" encoding="UTF-8"?><ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1"><head><meta name="dtb:uid" content="$bookId"/><meta name="dtb:depth" content="1"/><meta name="dtb:totalPageCount" content="0"/><meta name="dtb:maxPageNumber" content="0"/></head><docTitle><text>${escapeHtml(bookTitle)}</text></docTitle><docAuthor><text>${escapeHtml(authorName)}</text></docAuthor><navMap>$navPoints</navMap></ncx>""")
                val chapterManifest = chapters.indices.joinToString("") { """<item id="chap_${it + 1}" href="chapter_${it + 1}.xhtml" media-type="application/xhtml+xml"/>""" }
                val mediaManifest = media.joinToString("") { """<item id="media_${it.fileName.substringBeforeLast('.')}" href="images/${it.fileName}" media-type="${it.mediaType}"/>""" }
                val spine = chapters.indices.joinToString("") { """<itemref idref="chap_${it + 1}"/>""" }
                val modified = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.format(Date())
                textEntry("OEBPS/content.opf", """<?xml version="1.0" encoding="utf-8"?><package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="BookId"><metadata xmlns:dc="http://purl.org/dc/elements/1.1/"><dc:identifier id="BookId">$bookId</dc:identifier><dc:title>${escapeHtml(bookTitle)}</dc:title><dc:creator>${escapeHtml(authorName)}</dc:creator><dc:language>${escapeHtml(language)}</dc:language><meta property="dcterms:modified">$modified</meta></metadata><manifest><item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/><item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/><item id="css" href="stylesheet.css" media-type="text/css"/>$chapterManifest$mediaManifest</manifest><spine toc="ncx">$spine</spine></package>""")
            }
        }
    }

    private fun epubBlockHtml(block: EpubBlock): String = when (block) {
        is EpubBlock.Text -> {
            val tag = if (block.heading in 1..6) "h${block.heading}" else "p"
            val value = block.href?.let { """<a href="${escapeHtml(it)}">${escapeHtml(block.value)}</a>""" }
                ?: escapeHtml(block.value)
            "<$tag>$value</$tag>"
        }
        is EpubBlock.Image -> """<figure><img src="${escapeHtml(block.path)}" alt="${escapeHtml(block.alt)}"/><figcaption>${escapeHtml(block.alt)}</figcaption></figure>"""
        is EpubBlock.Table -> "<table>${block.rows.joinToString("") { row -> "<tr>${row.joinToString("") { "<td>${escapeHtml(it)}</td>" }}</tr>" }}</table>"
    }

    /** Converts local EPUB spine content to A4 PDF with embedded Unicode text and bounded media. */
    suspend fun epubToPdf(
        context: Context,
        inputStream: InputStream,
        outputStream: java.io.OutputStream,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): Result<Boolean> = withContext(Dispatchers.IO) {
        PDFBoxResourceLoader.init(context)
        var tempFile: File? = null
        var archive: FdZipFile? = null
        var document: PDDocument? = null
        try {
            tempFile = JailScratch.namedFile("epub_in_${System.currentTimeMillis()}.epub")
            com.pdfchemy.app.jail.boundedFileOutput(tempFile).use { inputStream.copyTo(it) }
            val zip = FdZipFile(tempFile)
            archive = zip
            val containerEntry = zip.getEntry("META-INF/container.xml")
                ?: throw IllegalStateException("EPUB container.xml not found")
            val container = parseXml(readZipEntry(zip, containerEntry, MAX_CONTAINER_CHARS))
            val rootfile = container.allElements().firstOrNull {
                localName(it) == "rootfile" && it.attr("media-type").equals("application/oebps-package+xml", true)
            } ?: container.allElements().firstOrNull { localName(it) == "rootfile" }
            val rootPath = rootfile?.attr("full-path")?.takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("EPUB package rootfile not declared")
            val opfPath = resolveArchivePath("", rootPath)
            val opfEntry = zip.getEntry(opfPath) ?: throw IllegalStateException("EPUB package document not found")
            val opf = parseXml(readZipEntry(zip, opfEntry, MAX_OPF_CHARS))
            val bookTitle = opf.allElements().firstOrNull { localName(it) == "title" }?.text()?.trim()
                ?.takeIf { it.isNotEmpty() } ?: "Converted E-Book"
            val manifest = mutableMapOf<String, ManifestItem>()
            for (item in opf.allElements().filter { localName(it) == "item" }) {
                val id = item.attr("id")
                val href = item.attr("href")
                if (id.isNotEmpty() && href.isNotEmpty()) {
                    val path = resolveArchivePath(opfPath.substringBeforeLast('/', ""), href)
                    manifest[id] = ManifestItem(path, item.attr("media-type"), item.attr("properties"))
                }
            }
            val spine = opf.allElements().filter { localName(it) == "itemref" && !it.attr("linear").equals("no", true) }
                .mapNotNull { manifest[it.attr("idref")] }
                .filter { it.mediaType.equals("application/xhtml+xml", true) || it.mediaType.equals("text/html", true) ||
                    it.path.endsWith(".xhtml", true) || it.path.endsWith(".html", true) || it.path.endsWith(".htm", true) }
            SecurityLimits.enforceItemCount(spine.size, SecurityLimits.MAX_OUTPUT_FILES, "EPUB spine")
            require(spine.isNotEmpty()) { "No readable content chapters found in EPUB spine" }

            val chapters = mutableListOf<Chapter>()
            var totalText = 0
            for ((index, item) in spine.withIndex()) {
                currentCoroutineContext().ensureActive()
                onProgress(index, spine.size)
                val entry = zip.getEntry(item.path) ?: throw IllegalStateException("EPUB spine resource missing: ${item.path}")
                val html = readZipEntry(zip, entry, MAX_CHAPTER_CHARS)
                totalText += html.length
                require(totalText <= MAX_BOOK_TEXT_CHARS) { "EPUB text quota exceeded" }
                val parsed = if (item.mediaType.equals("application/xhtml+xml", true) || item.path.endsWith(".xhtml", true))
                    Jsoup.parse(html, "", Parser.xmlParser()) else Jsoup.parse(html)
                chapters.add(Chapter("Chapter ${index + 1}", parseEpubBlocks(parsed.body(), item.path)))
            }
            onProgress(spine.size, spine.size)
            document = PDDocument(JailMemory.settings())
            val renderer = EpubPdfRenderer(document)
            renderer.use {
                it.title(bookTitle)
                for (chapter in chapters) for (block in chapter.blocks) {
                    currentCoroutineContext().ensureActive()
                    when (block) {
                        is EpubBlock.Text -> it.text(block)
                        is EpubBlock.Table -> it.table(block.rows)
                        is EpubBlock.Image -> it.image(readEpubImage(zip, block.path), block.alt)
                    }
                }
            }
            document.save(outputStream)
            Result.success(true)
        } catch (error: Exception) {
            AppLogger.e("PdfToEpubEngine: Error converting EPUB to PDF", error)
            Result.failure(error)
        } finally {
            runCatching { archive?.close() }
            runCatching { document?.close() }
            tempFile?.delete()
        }
    }

    private fun parseEpubBlocks(body: Element, chapterPath: String): MutableList<EpubBlock> {
        val blocks = mutableListOf<EpubBlock>()
        val blockTags = setOf("h1", "h2", "h3", "h4", "h5", "h6", "p", "li", "table")
        for (element in body.select("h1,h2,h3,h4,h5,h6,p,li,table,img")) {
            val tag = element.tagName().lowercase(Locale.ROOT)
            if (tag != "img" && element.parents().any { it.tagName().lowercase(Locale.ROOT) in blockTags }) continue
            if (tag == "img" && element.parents().any { it.tagName().equals("table", true) }) continue
            when (tag) {
                "table" -> {
                    val rows = element.select("tr").map { row ->
                        row.select("th,td").filter { cell -> cell.parents().none { it != element && it.tagName().equals("table", true) } }
                            .map { normalizeText(it.text()) }
                    }.filter { it.isNotEmpty() }
                    if (rows.isNotEmpty()) blocks.add(EpubBlock.Table(rows))
                }
                "img" -> {
                    val source = element.attr("src")
                    val alt = normalizeText(element.attr("alt")).ifEmpty { "EPUB image" }
                    val path = runCatching { resolveArchivePath(chapterPath.substringBeforeLast('/', ""), source) }.getOrNull()
                    if (path != null) blocks.add(EpubBlock.Image(path, alt))
                    else if (source.isNotBlank()) blocks.add(EpubBlock.Text("$alt: $source"))
                }
                else -> {
                    val value = normalizeText(element.wholeText())
                    if (value.isNotEmpty()) {
                        val anchor = if (tag == "a") element else element.selectFirst("a[href]")
                        val href = anchor?.attr("href")?.let(::safeExternalLink)
                        val heading = if (tag.length == 2 && tag[0] == 'h') tag[1] - '0' else 0
                        blocks.add(EpubBlock.Text(value, heading, href))
                    }
                }
            }
        }
        return blocks
    }

    private fun readEpubImage(zip: FdZipFile, path: String): ByteArray {
        val entry = zip.getEntry(path) ?: throw IllegalStateException("EPUB image not found: $path")
        require(entry.size in 1..MAX_IMAGE_BYTES) { "EPUB image byte quota exceeded" }
        return zip.getInputStream(entry).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                output.write(buffer, 0, count)
                require(output.size().toLong() <= MAX_IMAGE_BYTES) { "EPUB image byte quota exceeded" }
            }
            output.toByteArray()
        }
    }

    private class EpubPdfRenderer(private val document: PDDocument) : AutoCloseable {
        private val font = PDFBoxResourceLoader.getStream("com/tom_roush/pdfbox/resources/ttf/LiberationSans-Regular.ttf").use {
            PDType0Font.load(document, it, true)
        }
        private val pageWidth = PDRectangle.A4.width
        private val pageHeight = PDRectangle.A4.height
        private val margin = 50f
        private val contentWidth = pageWidth - margin * 2
        private var page: PDPage? = null
        private var stream: PDPageContentStream? = null
        private var y = 0f

        private fun newPage() {
            stream?.close()
            page = PDPage(PDRectangle.A4).also(document::addPage)
            stream = PDPageContentStream(document, page)
            y = pageHeight - margin
        }

        private fun requireSpace(height: Float) {
            if (stream == null || y - height < margin) newPage()
        }

        fun title(value: String) = draw(value, 20f, 18f, null)

        fun text(block: EpubBlock.Text) {
            val size = when (block.heading) { 1 -> 19f; 2 -> 16f; 3 -> 14f; 4 -> 12.5f; else -> 11f }
            val leading = size * 1.4f
            draw(block.value, size, leading, block.href)
            y -= if (block.heading > 0) 7f else 5f
        }

        private fun draw(value: String, size: Float, leading: Float, href: String?) {
            val text = normalizeText(value)
            if (text.isEmpty()) return
            // Font encoding intentionally throws on unsupported glyphs; never transliterate or drop them.
            font.encode(text)
            for (line in wordWrap(text, font, size, contentWidth)) {
                requireSpace(leading)
                val currentStream = checkNotNull(stream)
                currentStream.beginText()
                currentStream.setFont(font, size)
                currentStream.newLineAtOffset(margin, y)
                currentStream.showText(line)
                currentStream.endText()
                if (href != null) {
                    val width = font.getStringWidth(line) / 1000f * size
                    val annotation = PDAnnotationLink()
                    annotation.rectangle = PDRectangle(margin, y - size * 0.25f, width, size * 1.3f)
                    annotation.action = PDActionURI().apply { uri = href }
                    checkNotNull(page).annotations.add(annotation)
                }
                y -= leading
            }
        }

        fun table(rows: List<List<String>>) {
            val columns = rows.maxOfOrNull { it.size } ?: return
            require(columns in 1..100) { "EPUB table column quota exceeded" }
            val size = 9f
            val leading = 12f
            val cellWidth = contentWidth / columns
            for (row in rows) {
                val wrapped = (0 until columns).map { index -> wordWrap(row.getOrElse(index) { "" }, font, size, cellWidth - 8f) }
                val height = wrapped.maxOf { it.size }.coerceAtLeast(1) * leading + 8f
                requireSpace(height)
                wrapped.forEachIndexed { column, lines ->
                    lines.forEachIndexed { lineIndex, line ->
                        font.encode(line)
                        val currentStream = checkNotNull(stream)
                        currentStream.beginText()
                        currentStream.setFont(font, size)
                        currentStream.newLineAtOffset(margin + column * cellWidth + 4f, y - size - lineIndex * leading)
                        currentStream.showText(line)
                        currentStream.endText()
                    }
                }
                val currentStream = checkNotNull(stream)
                currentStream.setLineWidth(0.4f)
                for (column in 0 until columns) {
                    currentStream.addRect(margin + column * cellWidth, y - height, cellWidth, height)
                }
                currentStream.stroke()
                y -= height
            }
            y -= 8f
        }

        fun image(bytes: ByteArray, alt: String) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            SecurityLimits.requireImageDecodePixels(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (bounds.outWidth / sample > 2048 || bounds.outHeight / sample > 2048 ||
                bounds.outWidth.toLong() * bounds.outHeight / sample / sample > SecurityLimits.MAX_RENDER_PIXELS
            ) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)) { "Unsupported EPUB image" }
            try {
                SecurityLimits.requirePixels(bitmap.width, bitmap.height)
                val width = minOf(contentWidth, bitmap.width.toFloat())
                val height = width * bitmap.height / bitmap.width
                val fittedHeight = minOf(height, pageHeight - margin * 2 - 30f)
                val fittedWidth = width * fittedHeight / height
                requireSpace(fittedHeight + 20f)
                val image = JPEGFactory.createFromImage(document, bitmap, 0.92f)
                checkNotNull(stream).drawImage(image, margin + (contentWidth - fittedWidth) / 2, y - fittedHeight, fittedWidth, fittedHeight)
                y -= fittedHeight + 12f
                if (alt.isNotBlank()) draw(alt, 9f, 12f, null)
            } finally {
                bitmap.recycle()
            }
        }

        override fun close() {
            stream?.close()
            stream = null
        }
    }

    private fun readZipEntry(zip: FdZipFile, entry: ZipEntry, maxChars: Int): String {
        require(entry.size in 0..maxChars.toLong()) { "EPUB metadata or chapter exceeds its size quota" }
        return zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { reader ->
            val buffer = CharArray(8192)
            val value = StringBuilder()
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) break
                value.append(buffer, 0, count)
                require(value.length <= maxChars) { "EPUB text entry exceeds its character quota" }
            }
            value.toString()
        }
    }

    private fun parseXml(value: String) = Jsoup.parse(value, "", Parser.xmlParser())

    private fun localName(element: Element) = element.tagName().substringAfter(':').substringAfter('|').lowercase(Locale.ROOT)

    private fun Element.allElements(): List<Element> = getAllElements().toList()

    private fun resolveArchivePath(base: String, href: String): String {
        require(href.isNotBlank() && href.length <= SecurityLimits.MAX_METADATA_LENGTH) { "Invalid EPUB resource path" }
        val uri = URI(href)
        require(uri.scheme == null && uri.rawAuthority == null) { "External EPUB resources are not read" }
        val rawPath = uri.rawPath ?: throw IllegalArgumentException("EPUB resource path missing")
        require(!rawPath.startsWith('/') && !rawPath.contains('\\') && !rawPath.contains('\u0000')) { "Unsafe EPUB resource path" }
        val decoded = URLDecoder.decode(rawPath.replace("+", "%2B"), "UTF-8")
        val segments = if (base.isEmpty()) decoded else "$base/$decoded"
        val normalized = mutableListOf<String>()
        for (segment in segments.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> require(normalized.removeLastOrNull() != null) { "EPUB resource escapes the archive root" }
                else -> {
                    require(!segment.contains('/') && !segment.contains('\\')) { "Unsafe EPUB resource path" }
                    normalized.add(segment)
                }
            }
        }
        require(normalized.isNotEmpty()) { "EPUB resource path missing" }
        return normalized.joinToString("/")
    }

    private fun safeExternalLink(value: String): String? {
        val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return null
        return if (uri.scheme?.lowercase(Locale.ROOT) in setOf("http", "https", "mailto")) value.trim() else null
    }

    private fun normalizeText(value: String): String = value.replace('\u00a0', ' ').replace(Regex("\\s+"), " ").trim()

    private fun wordWrap(text: String, font: PDFont, fontSize: Float, maxWidth: Float): List<String> {
        val lines = mutableListOf<String>()
        var current = StringBuilder()
        fun appendWord(word: String) {
            val candidate = if (current.isEmpty()) word else "$current $word"
            if (font.getStringWidth(candidate) / 1000f * fontSize <= maxWidth) {
                current = StringBuilder(candidate)
                return
            }
            if (current.isNotEmpty()) {
                lines.add(current.toString())
                current = StringBuilder()
            }
            if (font.getStringWidth(word) / 1000f * fontSize <= maxWidth) {
                current = StringBuilder(word)
                return
            }
            var fragment = ""
            var offset = 0
            while (offset < word.length) {
                val point = word.codePointAt(offset)
                val character = String(Character.toChars(point))
                val candidateFragment = fragment + character
                if (fragment.isNotEmpty() && font.getStringWidth(candidateFragment) / 1000f * fontSize > maxWidth) {
                    lines.add(fragment)
                    fragment = character
                } else fragment = candidateFragment
                offset += Character.charCount(point)
            }
            current = StringBuilder(fragment)
        }
        text.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach(::appendWord)
        if (current.isNotEmpty()) lines.add(current.toString())
        return lines
    }

    private fun escapeHtml(text: String): String = text.replace("&", "&amp;")
        .replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")
}
