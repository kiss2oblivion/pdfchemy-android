package com.pdfchemy.app.jail.engines

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PageSelectionResourcesTest {
    @Before fun init() { PDFBoxResourceLoader.init(ApplicationProvider.getApplicationContext<Context>()) }

    private fun form(doc: PDDocument, text: String = "") = PDFormXObject(doc).apply {
        bBox = PDRectangle(120f, 60f)
        resources = PDResources()
        cosObject.createOutputStream().use { it.write(text.toByteArray()) }
    }

    @Test fun nestedFormKeepsOnlyItsOwnInvocationsAndLeavesOtherCategoriesAlone() {
        PDDocument().use { doc ->
            val page = PDPage().also(doc::addPage)
            val group = form(doc, "/Keep Do")
            val keep = COSName.getPDFName("Keep")
            val other = COSName.getPDFName("Other")
            group.resources.put(keep, form(doc))
            group.resources.put(other, form(doc))
            group.resources.put(other, PDType1Font.HELVETICA)
            PDPageContentStream(doc, page).use { it.drawForm(group) }
            val scope = PageSelectionResources {}
            RedactionResources.pruneUnused(doc, scope)
            assertEquals(listOf(keep), group.resources.xObjectNames.toList())
            assertEquals(listOf(other), group.resources.fontNames.toList())
            PageGraph(doc) {}.assertNoDetachedPages(scope)
        }
    }

    @Test fun alternateCatalogReferenceCannotCarryDiscardedForm() {
        PDDocument().use { doc ->
            val page = PDPage().also(doc::addPage)
            val stale = form(doc)
            page.resources = PDResources().apply { put(COSName.getPDFName("Other"), stale) }
            doc.documentCatalog.cosObject.setItem(COSName.getPDFName("FixtureAlias"), stale)
            val scope = PageSelectionResources {}
            RedactionResources.pruneUnused(doc, scope)
            // PDPage caches the resources assigned to that wrapper. The walker updates
            // the same PDF dictionary through a new wrapper from the page tree.
            val current = doc.getPage(0)
            assertSame(page.cosObject, current.cosObject)
            assertFalse((page.cosObject.getDictionaryObject(COSName.RESOURCES) as com.tom_roush.pdfbox.cos.COSDictionary)
                .containsKey(COSName.XOBJECT))
            assertTrue(current.resources.xObjectNames.none())
            val problem = assertThrows(IllegalArgumentException::class.java) {
                PageGraph(doc) {}.assertNoDetachedPages(scope)
            }
            assertTrue(problem.message.orEmpty().contains("unused page resource"))
        }
    }

    @Test fun missingInvocationFailsBeforeSaving() {
        PDDocument().use { doc ->
            val page = PDPage().also(doc::addPage)
            PDPageContentStream(doc, page).use { it.drawForm(form(doc, "/Missing Do")) }
            assertThrows(IllegalArgumentException::class.java) {
                RedactionResources.pruneUnused(doc, PageSelectionResources {})
            }
        }
    }

    @Test fun cancellationInterruptsOneLongContentStream() {
        PDDocument().use { doc ->
            val stream = form(doc, "q Q ".repeat(4000))
            var consumed = 0
            val scope = PageSelectionResources { if (consumed > 0) throw CancellationException() }
            assertThrows(CancellationException::class.java) { scope.read(stream) { consumed++ } }
            assertTrue(consumed in 1..256)
        }
    }
}
