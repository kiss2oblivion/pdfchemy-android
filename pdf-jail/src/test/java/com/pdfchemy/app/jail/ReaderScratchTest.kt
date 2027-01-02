package com.pdfchemy.app.jail

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdfparser.PDFParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class ReaderScratchTest {
    private val chunk = 8192
    private val original = ByteArray(4 * chunk + 37) { (it * 17 + it / 257).toByte() }

    @Test fun eitherComparisonPathChecksEveryByteAndStopsSampling() {
        for (directFaster in listOf(false, true)) {
            var ticks = 0
            var nanos = 0L
            val matcher = ReaderChunkMatcher {
                val loopFirst = ticks / 3 % 2 == 0
                val loop = if (ticks % 3 == 1) loopFirst else !loopFirst
                nanos += if (loop == directFaster) 1L else 100L
                ticks++
                nanos
            }
            val left = original.copyOf(chunk)
            val right = left.copyOf()
            repeat(16) { assertTrue(matcher.matches(left, right)) }
            assertEquals(48, ticks)
            for (i in right.indices) {
                right[i] = (left[i].toInt() xor 1).toByte()
                assertFalse(matcher.matches(left, right))
                right[i] = left[i]
            }
            assertTrue(matcher.matches(left, right))
            assertFalse(matcher.matches(left, right.copyOf(chunk - 1)))
            assertEquals(48, ticks)
        }
    }

    @Test fun fragmentedReadsAndOffsetWritesCannotReuseAStaleComparison() {
        ReaderScratch().use { store ->
            val input = store.createBuffer(original.inputStream())
            val stream = store.createBuffer()
            val block = input.readFully(chunk)
            stream.write(block)
            val split = 173
            assertEquals(split, input.read(block, 0, split))
            assertEquals(chunk - split, input.read(block, split, chunk - split))
            stream.write(block)
            val padded = ByteArray(chunk + 2)
            assertEquals(chunk, input.read(padded, 1, chunk))
            padded[1]++
            stream.write(padded, 1, chunk)
            val expected = original.copyOf(3 * chunk)
            expected[2 * chunk]++
            stream.seek(0)
            assertArrayEquals(expected, stream.readFully(expected.size))
            store.requireHealthy()
        }
    }

    @Test fun parserReturnsEveryRawAndDecodedByteFromMixedStreams() {
        val key = COSName.getPDFName("SyntheticBytes")
        val encoded = COSName.getPDFName("SyntheticEncoded")
        val payload = ByteArray(131073).also { java.util.Random(47L).nextBytes(it) }
        val pdf = ByteArrayOutputStream()
        PDDocument().use { document ->
            document.addPage(PDPage())
            val catalog = document.documentCatalog.cosObject
            catalog.setItem(key, PDStream(document, original.inputStream()))
            catalog.setItem(encoded, PDStream(document, payload.inputStream(), COSName.FLATE_DECODE))
            document.save(pdf)
        }
        ReaderScratch().use { store ->
            val parser = PDFParser(store.createBuffer(pdf.toByteArray().inputStream()), "", store)
            parser.parse()
            parser.pdDocument.use { document ->
                val catalog = document.documentCatalog.cosObject
                val first = catalog.getDictionaryObject(key) as COSStream
                val second = catalog.getDictionaryObject(encoded) as COSStream
                assertArrayEquals(payload, second.createInputStream().use { it.readBytes() })
                assertArrayEquals(original, first.createRawInputStream().use { it.readBytes() })
            }
            store.requireHealthy()
        }
    }

    @Test fun streamRewindsAcrossAnUnalignedSharedPrefixAndItsShortTail() {
        ReaderScratch().use { store ->
            val input = store.createBuffer(original.inputStream())
            val stream = store.createBuffer()
            input.seek(11)
            val bytes = ByteArray(chunk)
            repeat(3) {
                assertEquals(chunk, input.read(bytes))
                stream.write(bytes)
            }
            stream.write(input.readFully(13))
            val expected = original.copyOfRange(11, 11 + 3 * chunk + 13)
            stream.seek(0)
            assertArrayEquals(expected, stream.readFully(expected.size))
            assertEquals(-1, stream.peek())
            stream.rewind(18)
            val output = ByteArray(24)
            assertEquals(18, stream.read(output, 3, 21))
            assertArrayEquals(expected.takeLast(18).toByteArray(), output.copyOfRange(3, 21))
            stream.close()
            input.seek(0)
            assertArrayEquals(original, input.readFully(original.size))
        }
    }

    @Test fun aChangedByteBreaksSharingAndClearCannotAlterTheInput() {
        ReaderScratch().use { store ->
            val input = store.createBuffer(original.inputStream())
            val stream = store.createBuffer()
            stream.write(input.readFully(chunk))
            val changed = input.readFully(chunk)
            changed[changed.lastIndex]++
            stream.write(changed)
            stream.write(input.readFully(chunk))
            val expected = original.copyOf(3 * chunk)
            expected[2 * chunk - 1]++
            stream.seek(0)
            assertArrayEquals(expected, stream.readFully(expected.size))
            stream.clear()
            stream.write(255)
            stream.seek(0)
            assertEquals(255, stream.read())
            input.seek(0)
            assertArrayEquals(original, input.readFully(original.size))
        }
    }

    @Test fun identicalCopiesStillChargeTheFullBudgetAndFailureStaysFatal() {
        ReaderScratch().use { store ->
            val input = store.createBuffer(original.copyOf(chunk).inputStream())
            val bytes = input.readFully(chunk)
            // Exceed the in-memory block without a broker. All copies must be
            // backed by the same source range, and all must count toward quota.
            val copies = (SecurityLimits.MAX_OUTPUT_BYTES / chunk).toInt() - 1
            repeat(copies) { store.createBuffer().use { it.write(bytes) } }
            store.requireHealthy()
            assertThrows(IllegalArgumentException::class.java) { store.createBuffer().write(bytes) }
            assertThrows(IllegalStateException::class.java) { store.requireHealthy() }
        }
    }

    @Test fun storageFailureCannotBeMistakenForARecoveredDocument() {
        val store = ReaderScratch()
        val stream = store.createBuffer()
        try {
            // Outside the service there is deliberately no scratch broker.
            assertThrows(Exception::class.java) { stream.write(ByteArray(8 * 1024 * 1024 + 1)) }
            assertThrows(IllegalStateException::class.java) { store.requireHealthy() }
            assertThrows(IllegalStateException::class.java) { store.createBuffer() }
        } finally { store.close() }
        assertTrue(stream.isClosed)
    }
}
