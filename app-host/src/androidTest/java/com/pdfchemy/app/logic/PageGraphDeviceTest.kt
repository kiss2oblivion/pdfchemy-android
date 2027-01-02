package com.pdfchemy.app.logic

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDPageLabelRange
import com.tom_roush.pdfbox.pdmodel.common.PDPageLabels
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.PDPageFitDestination
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDDocumentOutline
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDAcroForm
import com.tom_roush.pdfbox.pdmodel.interactive.form.PDTextField
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PageGraphDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun fixture(file: File) {
        PDFBoxResourceLoader.init(context)
        PDDocument().use { pdf ->
            val catalog = pdf.documentCatalog
            val tree = pdf.pages.cosObject
            val pages = List(3) { PDPage().also(pdf::addPage) }
            val resources = PDResources()
            tree.setItem(COSName.RESOURCES, resources)
            tree.setItem(COSName.MEDIA_BOX, PDRectangle(10f, 20f, 400f, 520f))
            tree.setItem(COSName.CROP_BOX, PDRectangle(15f, 25f, 380f, 500f))
            tree.setInt(COSName.ROTATE, 180)
            val logo = android.graphics.Bitmap.createBitmap(32, 24, android.graphics.Bitmap.Config.ARGB_8888)
            logo.eraseColor(android.graphics.Color.BLUE)
            val image = try {
                com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory.createFromImage(pdf, logo)
            } finally { logo.recycle() }
            for ((i, page) in pages.withIndex()) {
                page.cosObject.removeItem(COSName.MEDIA_BOX)
                page.resources = resources
                PDPageContentStream(pdf, page).use { cs ->
                    cs.drawImage(image, 125f, 230f, 80f, 60f)
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 18f)
                    cs.newLineAtOffset(45f, 370f)
                    cs.showText("Sheet ${i + 1}")
                    cs.endText()
                    cs.addRect(60f, 70f, 90f, 85f)
                    cs.fill()
                }
                page.cosObject.removeItem(COSName.RESOURCES)
            }
            val outline = PDDocumentOutline()
            catalog.documentOutline = outline
            val start = PDOutlineItem().apply {
                title = "Start"
                destination = PDPageFitDestination().apply { page = pages[0] }
            }
            start.addLast(PDOutlineItem().apply {
                title = "End"
                destination = PDPageFitDestination().apply { page = pages[2] }
            })
            outline.addLast(start)
            catalog.pageLabels = PDPageLabels(pdf).apply {
                setLabelItem(0, PDPageLabelRange().apply {
                    prefix = "A-"
                    style = PDPageLabelRange.STYLE_DECIMAL
                    this.start = 10
                })
            }
            for (p in listOf(1, 2)) {
                pages[0].annotations.add(PDAnnotationLink().apply {
                    rectangle = PDRectangle(70f, 160f + p * 35, 40f, 20f)
                    page = pages[0]
                    destination = PDPageFitDestination().apply { page = pages[p] }
                })
            }
            catalog.cosObject.setItem(COSName.DESTS, COSDictionary().apply {
                setItem(COSName.getPDFName("end"), PDPageFitDestination().apply { page = pages[2] })
                setItem(COSName.getPDFName("removed"), PDPageFitDestination().apply { page = pages[1] })
            })
            pdf.save(file)
        }
    }

    private fun verify(file: File, expected: List<Int?>, rotations: List<Int>) {
        PDDocument.load(file).use { pdf ->
            assertEquals(expected.size, pdf.numberOfPages)
            val labels = requireNotNull(pdf.documentCatalog.pageLabels).labelsByPageIndices
            for ((i, number) in expected.withIndex()) {
                val page = pdf.getPage(i)
                assertEquals(rotations[i], page.rotation)
                if (number == null) continue
                assertEquals(380f, page.cropBox.width, 0f)
                assertEquals(10f, page.mediaBox.lowerLeftX, 0f)
                assertTrue(page.resources.fontNames.iterator().hasNext())
                assertTrue(page.resources.xObjectNames.any { page.resources.isImageXObject(it) })
                assertEquals("A-${number + 9}", labels[i])
                val rotation = page.rotation
                page.rotation = 0
                val text = PDFTextStripper().apply { startPage = i + 1; endPage = i + 1 }.getText(pdf)
                page.rotation = rotation
                assertEquals("Sheet $number", text.trim())
            }
            if (1 in expected && 3 in expected) {
                val start = requireNotNull(pdf.documentCatalog.documentOutline.firstChild)
                assertSame(pdf.getPage(expected.indexOf(1)).cosObject, start.findDestinationPage(pdf).cosObject)
                val end = pdf.getPage(expected.indexOf(3)).cosObject
                assertSame(end, start.firstChild.findDestinationPage(pdf).cosObject)
                val names = pdf.documentCatalog.cosObject.getDictionaryObject(COSName.DESTS) as COSDictionary
                assertSame(end, (names.getDictionaryObject(COSName.getPDFName("end")) as COSArray).getObject(0))
                assertFalse(names.containsKey(COSName.getPDFName("removed")))
                val links = pdf.getPage(expected.indexOf(1)).annotations.filterIsInstance<PDAnnotationLink>()
                assertEquals(1, links.size)
                assertSame(end, (links.single().destination as PDPageFitDestination).page.cosObject)
            }
            val pageObjects = pdf.document.objects.mapNotNull { it.`object` as? COSDictionary }
                .filter { it.getCOSName(COSName.TYPE) == COSName.PAGE }
            assertEquals(expected.size, pageObjects.size)
        }
    }

    private fun capture(file: File, name: String) {
        val run = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("graphFixtureRun") ?: return
        require(run.matches(Regex("[a-zA-Z0-9_-]+")))
        val dir = File(context.getExternalFilesDir(null), "page-fixtures/$run").apply { mkdirs() }
        file.copyTo(File(dir, "$name.pdf"))
    }

    private fun exercise(block: suspend (File, File) -> Unit) = runBlocking<Unit> {
        val source = File.createTempFile("inherited_", ".pdf", context.cacheDir)
        val output = File.createTempFile("organized_", ".pdf", context.cacheDir)
        try {
            fixture(source)
            val bytes = source.readBytes()
            block(source, output)
            assertArrayEquals(bytes, source.readBytes())
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test fun reorderAndDuplicateRetainInheritedContentAndMapDestinations() = exercise { source, output ->
        val actions = listOf(PageAction(2, 90), PageAction(isBlank = true, rotationDegrees = -90),
            PageAction(0), PageAction(2))
        assertTrue(PdfPageOrganizer.reorganizePages(context, Uri.fromFile(source), Uri.fromFile(output), actions))
        capture(source, "source")
        capture(output, "organize")
        verify(output, listOf(3, null, 1, 3), listOf(270, 270, 180, 180))
        val before = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(source), 2, 380))
        try {
            val after = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(output), 3, 380))
            try { assertTrue(before.sameAs(after)) } finally { after.recycle() }
        } finally { before.recycle() }
    }

    @Test fun deletionRetainsOnlySurvivingLinksAndLabels() = exercise { source, output ->
        PdfManipulator.deletePages(context, Uri.fromFile(source), Uri.fromFile(output), "2")
        capture(output, "delete")
        verify(output, listOf(1, 3), listOf(180, 180))
    }

    @Test fun splitOutputsAreSelfContained() = exercise { source, _ ->
        val directory = File(context.cacheDir, "graph_" + java.util.UUID.randomUUID())
        check(directory.mkdir())
        try {
            val results = PdfManipulator.splitPdf(context, Uri.fromFile(source), DocumentFile.fromFile(directory), "part", "1,3")
            assertEquals(2, results.size)
            for ((index, uri) in results.withIndex()) {
                capture(File(requireNotNull(uri.path)), "part$index")
                verify(File(requireNotNull(uri.path)), listOf(if (index == 0) 1 else 3), listOf(180))
            }
        } finally {
            directory.listFiles().orEmpty().forEach { it.delete() }
            directory.delete()
        }
    }

    @Test fun deleteDoesNotKeepOtherScansInInheritedResources() = checkScanSelection("delete")

    @Test fun organizeDoesNotKeepOtherScansInInheritedResources() = checkScanSelection("organize")

    @Test fun splitDoesNotKeepOtherScansInInheritedResources() = checkScanSelection("split")

    private fun checkScanSelection(operation: String) = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val dir = File(context.cacheDir, "scans_" + java.util.UUID.randomUUID())
        check(dir.mkdir())
        val source = File(dir, "source.pdf")
        val output = File(dir, "selected.pdf")
        val colors = listOf(Color.BLUE, Color.RED, Color.GREEN)
        try {
            PDDocument().use { pdf ->
                val common = PDResources()
                pdf.pages.cosObject.setItem(COSName.RESOURCES, common)
                for ((i, color) in colors.withIndex()) {
                    val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(color)
                    val scan = try { LosslessFactory.createFromImage(pdf, bitmap) } finally { bitmap.recycle() }
                    scan.cosObject.setString(COSName.getPDFName("Fixture"), "SYNTHETIC_SCAN_$i")
                    val page = PDPage(PDRectangle(200f, 200f)).also(pdf::addPage)
                    page.resources = common
                    PDPageContentStream(pdf, page).use { cs ->
                        if (i == 0) {
                            cs.drawImage(scan, 20f, 20f, 160f, 160f)
                        } else {
                            val form = PDFormXObject(pdf).apply {
                                setBBox(page.mediaBox)
                                resources = common
                            }
                            PDPageContentStream(pdf, form, form.contentStream.createOutputStream()).use {
                                it.drawImage(scan, 20f, 20f, 160f, 160f)
                            }
                            // The retained form must be able to resolve its caller's image name.
                            form.cosObject.removeItem(COSName.RESOURCES)
                            cs.drawForm(form)
                        }
                    }
                    page.cosObject.removeItem(COSName.RESOURCES)
                }
                pdf.save(source)
            }
            val original = source.readBytes()
            val uri = Uri.fromFile(source)
            val selections = when (operation) {
                "delete" -> {
                    PdfManipulator.deletePages(context, uri, Uri.fromFile(output), "2")
                    listOf(output to listOf(0, 2))
                }
                "organize" -> {
                    val actions = listOf(PageAction(2), PageAction(0), PageAction(2))
                    assertTrue(PdfPageOrganizer.reorganizePages(context, uri, Uri.fromFile(output), actions))
                    listOf(output to listOf(2, 0, 2))
                }
                else -> {
                    val parts = PdfManipulator.splitPdf(context, uri, DocumentFile.fromFile(dir), "scan", "1,3")
                    assertEquals(2, parts.size)
                    parts.mapIndexed { i, part -> File(requireNotNull(part.path)) to listOf(i * 2) }
                }
            }
            assertArrayEquals(original, source.readBytes())
            capture(source, "scans-$operation-source")
            selections.forEachIndexed { i, (file, _) -> capture(file, "scans-$operation-$i") }
            for ((file, indices) in selections) {
                indices.forEachIndexed { i, n ->
                    val rendered = requireNotNull(PdfEditor.renderPageBitmap(context, Uri.fromFile(file), i, 200))
                    try { assertEquals(colors[n], rendered.getPixel(100, 100)) } finally { rendered.recycle() }
                }
                // A page can render perfectly while another scan is still recoverable.
                val bytes = file.readBytes().toString(Charsets.ISO_8859_1)
                for (i in colors.indices) assertEquals(i in indices, "SYNTHETIC_SCAN_$i" in bytes)
                PDDocument.load(file).use { pdf ->
                    assertEquals(indices.size, pdf.numberOfPages)
                    val images = pdf.document.objects.mapNotNull { it.`object` as? COSDictionary }
                        .filter { it.getCOSName(COSName.SUBTYPE) == COSName.IMAGE }
                    // The fixture uses one RGB image and one grayscale soft mask per scan.
                    val scans = images.filter { it.getCOSName(COSName.COLORSPACE) == COSName.DEVICERGB }
                    assertEquals(indices.distinct().size, scans.size)
                    assertEquals(scans.size * 2, images.size)
                    for (scan in scans) {
                        val mask = scan.getDictionaryObject(COSName.SMASK) as COSDictionary
                        assertTrue(mask in images)
                        assertEquals(COSName.DEVICEGRAY, mask.getCOSName(COSName.COLORSPACE))
                    }
                }
            }
        } finally {
            dir.listFiles().orEmpty().forEach { it.delete() }
            dir.delete()
        }
    }

    @Test fun removePagePrunesItsWidgetsAndKeepsSharedFieldEditable() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("shared_widget", ".pdf", context.cacheDir)
        val output = File.createTempFile("retained_widget", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                val pages = List(3) { PDPage().also(pdf::addPage) }
                val form = PDAcroForm(pdf)
                pdf.documentCatalog.acroForm = form
                form.defaultResources = PDResources().apply {
                    put(COSName.getPDFName("Helv"), PDType1Font.HELVETICA)
                }
                form.defaultAppearance = "/Helv 12 Tf 0 g"
                val shared = PDTextField(form).apply { partialName = "Shared" }
                form.fields.add(shared)
                shared.widgets = pages.map { sheet ->
                    PDAnnotationWidget().also { widget ->
                        widget.rectangle = PDRectangle(60f, 60f, 120f, 28f)
                        widget.page = sheet
                        sheet.annotations.add(widget)
                    }
                }
                shared.value = "Editable"
                val removed = PDTextField(form).apply { partialName = "Removed" }
                form.fields.add(removed)
                removed.widgets.single().also { widget ->
                    widget.rectangle = PDRectangle(60f, 110f, 120f, 28f)
                    widget.page = pages[1]
                    pages[1].annotations.add(widget)
                }
                removed.value = "Dropped"
                pdf.save(source)
            }
            val original = source.readBytes()
            PdfManipulator.deletePages(context, Uri.fromFile(source), Uri.fromFile(output), "2")
            assertArrayEquals(original, source.readBytes())
            capture(output, "widgets")
            PDDocument.load(output).use { pdf ->
                assertEquals(2, pdf.numberOfPages)
                val form = requireNotNull(pdf.documentCatalog.acroForm)
                assertNull(form.getField("Removed"))
                val shared = requireNotNull(form.getField("Shared"))
                assertEquals("Editable", shared.valueAsString)
                assertEquals(2, shared.widgets.size)
                for ((i, widget) in shared.widgets.withIndex()) {
                    assertSame(pdf.getPage(i).cosObject, widget.page.cosObject)
                    assertSame(widget.cosObject, pdf.getPage(i).annotations.single().cosObject)
                }
                shared.setValue("Updated")
                assertEquals("Updated", shared.valueAsString)
            }
        } finally {
            source.delete()
            output.delete()
        }
    }

    @Test fun unsupportedStructuresAndSignedRewritesAreRefused() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        for (key in listOf(COSName.STRUCT_TREE_ROOT, COSName.getPDFName("Perms"))) {
            val source = File.createTempFile("guard", ".pdf", context.cacheDir)
            val output = File.createTempFile("refused", ".pdf", context.cacheDir)
            try {
                PDDocument().use { pdf ->
                    repeat(2) { pdf.addPage(PDPage()) }
                    pdf.documentCatalog.cosObject.setItem(key, COSDictionary())
                    pdf.save(source)
                }
                val original = source.readBytes()
                assertFalse(PdfPageOrganizer.reorganizePages(context, Uri.fromFile(source), Uri.fromFile(output),
                    listOf(PageAction(1), PageAction(0))))
                assertArrayEquals(original, source.readBytes())
                assertEquals(0L, output.length())
            } finally {
                source.delete()
                output.delete()
            }
        }
    }

    @Test fun namedChaptersSplitAtTheResolvedPageAndCyclesAreRejected() = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val source = File.createTempFile("chapters_", ".pdf", context.cacheDir)
        val folder = File(context.cacheDir, "chapters_" + java.util.UUID.randomUUID())
        check(folder.mkdir())
        try {
            for (cycle in listOf(false, true)) {
                PDDocument().use { pdf ->
                    val pages = List(3) { PDPage().also(pdf::addPage) }
                    val catalog = pdf.documentCatalog
                    val names = COSArray().apply {
                        add(com.tom_roush.pdfbox.cos.COSString("tail"))
                        add(PDPageFitDestination().apply { page = pages[2] }.cosObject)
                    }
                    val leaf = COSDictionary().apply { setItem(COSName.NAMES, names) }
                    catalog.cosObject.setItem(COSName.NAMES, COSDictionary().apply {
                        setItem(COSName.DESTS, COSDictionary().apply {
                            setItem(COSName.KIDS, COSArray().apply { add(leaf) })
                        })
                    })
                    val outline = PDDocumentOutline()
                    catalog.documentOutline = outline
                    val first = PDOutlineItem().apply {
                        title = "Head"
                        destination = PDPageFitDestination().apply { page = pages[0] }
                    }
                    val last = PDOutlineItem().apply {
                        title = "Tail"
                        cosObject.setString(COSName.DEST, "tail")
                    }
                    outline.addLast(first)
                    outline.addLast(last)
                    if (cycle) last.cosObject.setItem(COSName.NEXT, first.cosObject)
                    pdf.save(source)
                }
                val bytes = source.readBytes()
                val result = runCatching {
                    PdfManipulator.splitByBookmarks(context, Uri.fromFile(source), DocumentFile.fromFile(folder), "chapter")
                }
                assertArrayEquals(bytes, source.readBytes())
                if (cycle) {
                    assertTrue(result.isFailure)
                    assertTrue(folder.listFiles().orEmpty().isEmpty())
                } else {
                    val files = result.getOrThrow().map { File(requireNotNull(it.path)) }
                    assertEquals(2, files.size)
                    files.forEachIndexed { index, file ->
                        PDDocument.load(file).use { pdf ->
                            assertEquals(if (index == 0) 2 else 1, pdf.numberOfPages)
                            val bookmark = requireNotNull(pdf.documentCatalog.documentOutline.firstChild)
                            assertNull(bookmark.nextSibling)
                            assertSame(pdf.getPage(0).cosObject, bookmark.findDestinationPage(pdf).cosObject)
                        }
                        assertTrue(file.delete())
                    }
                }
            }
        } finally {
            source.delete()
            folder.listFiles().orEmpty().forEach { it.delete() }
            folder.delete()
        }
    }

    @Test fun invalidRequestsAreAtomic() = exercise { source, output ->
        for (invalid in listOf(PageAction(3), PageAction(), PageAction(0, 45), PageAction(0, isBlank = true))) {
            assertFalse(PdfPageOrganizer.reorganizePages(context, Uri.fromFile(source), Uri.fromFile(output),
                listOf(PageAction(0), invalid)))
            assertEquals(0L, output.length())
        }
        assertFalse(PdfPageOrganizer.reorganizePages(context, Uri.fromFile(source), Uri.fromFile(output), emptyList()))
        assertEquals(0L, output.length())
    }
}
