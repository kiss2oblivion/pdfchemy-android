package com.pdfchemy.app.security

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pdfchemy.app.sandbox.NativeRendererAccess
import com.pdfchemy.app.sandbox.ReaderSession
import com.pdfchemy.app.utils.DocumentStager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReaderSnapshotDeviceTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun exercise(action: suspend (ReaderSession, File) -> Unit) = runBlocking<Unit> {
        PDFBoxResourceLoader.init(context)
        val file = File.createTempFile("reader_", ".pdf", context.cacheDir)
        try {
            PDDocument().use { pdf ->
                repeat(3) { i ->
                    val page = PDPage().also(pdf::addPage)
                    PDPageContentStream(pdf, page).use { cs ->
                        cs.addRect(80f + 50 * i, 160f, 85f, 120f)
                        cs.fill()
                    }
                }
                pdf.save(file)
            }
            val original = file.readBytes()
            val lease = DocumentStager.stageDocumentWithLease(context, Uri.fromFile(file))
            try {
                val staged = File(requireNotNull(lease.document.uri.path))
                assertNotEquals(file.canonicalPath, staged.canonicalPath)
                val session = ReaderSession(context, lease.document.uri)
                session.use {
                    val first = requireNotNull(it.render(0, 512))
                    try {
                        assertEquals(512, first.width)
                        assertTrue(first.height > first.width)
                    } finally { first.recycle() }
                    android.util.Log.i("UiEvidence", "readerSealed=${it.isSealed}")
                    if (Build.VERSION.SDK_INT < 30) assertFalse(it.isSealed)
                    action(it, staged)
                }
                assertTrue(runCatching { session.render(0, 512)?.recycle() }.isFailure)
            } finally { lease.discard() }
            assertArrayEquals(original, file.readBytes())
        } finally { file.delete() }
    }

    @Test fun changedAfterCountCannotSupplyTheFirstFrameOrAnotherCount() = exercise { previous, staged ->
        previous.close()
        ReaderSession(context, previous.uri).use { candidate ->
            assertEquals(3, candidate.pageCount())
            val size = staged.length()
            check(staged.setWritable(true))
            try {
                RandomAccessFile(staged, "rw").use { file ->
                    file.seek(10)
                    val value = file.read()
                    file.seek(10)
                    file.write(value xor 1)
                }
            } finally { check(staged.setWritable(false)) }
            assertEquals(size, staged.length())
            assertTrue(runCatching { candidate.render(0, 512)?.recycle() }.isFailure)
            assertTrue(runCatching { candidate.pageCount() }.isFailure)
        }
    }

    @Test fun sameLengthMutationCannotBecomeTheNextPage() = exercise { session, staged ->
        val size = staged.length()
        check(staged.setWritable(true))
        RandomAccessFile(staged, "rw").use { file ->
            file.seek(10)
            val byte = file.read()
            file.seek(10)
            file.write(byte xor 1)
        }
        check(staged.setWritable(false))
        assertEquals(size, staged.length())
        repeat(2) {
            assertTrue(runCatching { session.render(1, 512)?.recycle() }.isFailure)
        }
    }

    @Test fun replacedInodeAndChangedBytesAreRejected() = exercise { session, staged ->
        val replacement = File.createTempFile("swap_", ".pdf", staged.parentFile)
        try {
            val changed = staged.readBytes()
            changed[10] = (changed[10].toInt() xor 1).toByte()
            replacement.writeBytes(changed)
            check(replacement.setWritable(false))
            android.system.Os.rename(replacement.path, staged.path)
            assertTrue(runCatching { session.render(2, 512)?.recycle() }.isFailure)
        } finally { replacement.delete() }
    }

    @Test fun closingReaderCancelsQueuedFramesBeforeAnotherClientReleasesAdmission() = exercise { session, staged ->
        withContext(Dispatchers.IO) {
            val original = DocumentStager.activeLeases(session.uri)
            NativeRendererAccess.acquire().use {
                // Count and both frames suspend at the occupied permit with their own snapshot leases.
                val requests = (1..2).map { page ->
                    async(start = CoroutineStart.UNDISPATCHED) {
                        runCatching { session.render(page, 512)?.recycle() }.exceptionOrNull()
                    }
                } + async(start = CoroutineStart.UNDISPATCHED) {
                    runCatching { session.pageCount() }.exceptionOrNull()
                }
                assertEquals(3, requests.size)
                assertEquals(original + requests.size, DocumentStager.activeLeases(session.uri))
                session.close()
                session.close()
                val cancelled = withTimeoutOrNull(2_000) {
                    requests.all { it.await() is CancellationException }
                }
                assertEquals(true, cancelled)
                assertEquals(original, DocumentStager.activeLeases(session.uri))
                assertTrue(staged.exists())
            }
            ReaderSession(context, session.uri).use { other ->
                assertEquals(3, other.pageCount())
                requireNotNull(other.render(1, 512)).recycle()
            }
        }
    }

    @Test fun exactFrameBudgetAndRecoveryAfterInvalidPage() = exercise { session, _ ->
        val limit = 512L * 1024
        val preview = requireNotNull(session.render(1, 2048, budgetBytes = limit))
        try {
            assertTrue(preview.allocationByteCount <= limit)
            assertTrue(preview.width > 0 && preview.height > 0)
        } finally { preview.recycle() }
        assertTrue(runCatching { session.render(3, 512)?.recycle() }.isFailure)
        session.trim()
        requireNotNull(session.render(2, 512)).recycle()
    }
}
