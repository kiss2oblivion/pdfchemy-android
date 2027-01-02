package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PdfSecurityAndImageExportTest {

    @get:Rule val files = TemporaryFolder(ApplicationProvider.getApplicationContext<Context>().cacheDir)
    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    private fun createSamplePdf(file: File, pageCount: Int = 2) {
        val document = PDDocument()
        for (i in 0 until pageCount) {
            val page = PDPage()
            document.addPage(page)
            val contentStream = PDPageContentStream(document, page)
            contentStream.beginText()
            contentStream.setFont(PDType1Font.HELVETICA_BOLD, 16f)
            contentStream.newLineAtOffset(50f, 700f)
            contentStream.showText("Security Test Page ${i + 1}")
            contentStream.endText()
            contentStream.close()
        }
        document.save(file)
        document.close()
    }

    @Test
    fun defaultProtectionRejectsWrongPasswordAndUnlocksWithCorrectPassword() = runBlocking<Unit> {
        val srcFile = File(files.root, "unprotected.pdf")
        val protectedFile = File(files.root, "protected.pdf")
        val unlockedFile = File(files.root, "unlocked.pdf")
        
        createSamplePdf(srcFile, pageCount = 2)

        // 1. Initially unprotected
        val isProtectedInitially = PdfManipulator.isPdfPasswordProtected(context, Uri.fromFile(srcFile))
        assertFalse("Source PDF should not be protected initially", isProtectedInitially)

        // 2. Protect with password
        val password = "SecretPass123!"
        PdfManipulator.protectPdf(
            context = context,
            sourceUri = Uri.fromFile(srcFile),
            destUri = Uri.fromFile(protectedFile),
            userPassword = password
        )

        assertTrue("Protected file should exist", protectedFile.exists() && protectedFile.length() > 0)
        val isProtectedAfter = PdfManipulator.isPdfPasswordProtected(context, Uri.fromFile(protectedFile))
        assertTrue("Protected file should be detected as encrypted", isProtectedAfter)

        try {
            PDDocument.load(protectedFile, "").use { fail("Protected PDF opened without a password") }
        } catch (_: InvalidPasswordException) {
            // Expected for a protected PDF. Other read errors must fail this test.
        }
        PDDocument.load(protectedFile, password).use { encrypted ->
            assertEquals(256, requireNotNull(encrypted.encryption).length)
        }

        val rejected = runCatching {
                PdfManipulator.unlockPdf(
                    context = context,
                    sourceUri = Uri.fromFile(protectedFile),
                    destUri = Uri.fromFile(unlockedFile),
                    password = "WrongPassword789"
                )
        }
        assertTrue("Wrong password must fail", rejected.isFailure)
        assertFalse("Failed unlock published a file", unlockedFile.exists())

        // 3. Unlock with correct password
        PdfManipulator.unlockPdf(
            context = context,
            sourceUri = Uri.fromFile(protectedFile),
            destUri = Uri.fromFile(unlockedFile),
            password = password
        )

        assertTrue("Unlocked file should exist", unlockedFile.exists() && unlockedFile.length() > 0)
        val isProtectedFinal = PdfManipulator.isPdfPasswordProtected(context, Uri.fromFile(unlockedFile))
        assertFalse("Unlocked PDF should no longer be encrypted", isProtectedFinal)

        // Document should open cleanly without password
        PDDocument.load(unlockedFile).use { document ->
            assertFalse("Document should not be encrypted", document.isEncrypted)
            assertEquals(2, document.numberOfPages)
        }
    }
}
