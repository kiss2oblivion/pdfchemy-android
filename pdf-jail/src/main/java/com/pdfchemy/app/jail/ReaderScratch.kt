package com.pdfchemy.app.jail

import android.os.ParcelFileDescriptor
import android.system.Os
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.io.RandomAccess
import com.tom_roush.pdfbox.io.ScratchFile
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Single-flight, append-only PDFBox storage for audit and outline reads.
 * Pack streams into shared blocks so many small streams do not need an FD each.
 * Completed blocks use the normal quota-accounted pipe and read-only snapshot.
 * No writable path, no new parser and no unbounded fallback on storage failure.
 */
internal class ReaderScratch : ScratchFile(MemoryUsageSetting.setupMainMemoryOnly(RESERVE)) {
    private companion object {
        const val BLOCK = 8 * 1024 * 1024
        const val WINDOW = 64 * 1024
        const val RAW_CHUNK = 8192
        const val RESERVE = SecurityLimits.MAX_PARSER_MEMORY_BYTES - BLOCK - 2 * WINDOW - RAW_CHUNK
    }

    private val blocks = ArrayList<ParcelFileDescriptor>()
    private val tail = ByteArray(BLOCK)
    private val cache = ByteArray(WINDOW)
    private var cacheStart = -1
    private var used = 0
    private var closed = false
    private var buffers = 0

    // PDFBox 2.0.27 copies a raw stream in 8 KiB chunks immediately after
    // reading it. Reuse an immutable prefix only on exact byte equality.
    // Different chunking, decoded data and short tails take the append path.
    private val comparison = ByteArray(RAW_CHUNK)
    private val matcher = ReaderChunkMatcher()
    private var input: RandomAccess? = null
    private var inputEnd = 0
    private var charged = 0

    // PDFBox may attempt lenient recovery after an I/O failure. Never accept
    // an audit or outline produced after losing part of the scratch store.
    private var failed = false
    fun requireHealthy() = check(!failed) { "Reader scratch unavailable" }
    private inline fun <T> guarded(action: () -> T): T {
        requireHealthy()
        failed = true
        val result = action()
        failed = false
        return result
    }

    override fun createBuffer(): RandomAccess {
        guarded { check(!closed && ++buffers <= SecurityLimits.MAX_GRAPH_NODES) }
        return Slice()
    }

    override fun createBuffer(input: InputStream): RandomAccess {
        val slice = createBuffer()
        val chunk = ByteArray(WINDOW)
        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            require(n > 0 && slice.length() + n <= SecurityLimits.MAX_PDF_FILESIZE)
            slice.write(chunk, 0, n)
        }
        slice.seek(0)
        if (this.input == null) this.input = slice
        return slice
    }

    private fun sealBlock() {
        check(blocks.size < SecurityLimits.MAX_SCRATCH_FDS)
        val file = JailScratch.createTempFile("reader_", ".block")
        try {
            boundedFileOutput(file).use { it.write(tail) }
            val fd = CapabilityIo.fd(file)
            blocks.add(fd)
            check(fd.statSize == BLOCK.toLong())
        } finally { file.delete() }
    }

    private fun append(bytes: ByteArray, off: Int, count: Int) {
        require(count <= SecurityLimits.MAX_OUTPUT_BYTES - used)
        var copied = 0
        while (copied < count) {
            val index = used % BLOCK
            if (index == 0 && used > 0) sealBlock()
            val n = minOf(count - copied, BLOCK - index)
            bytes.copyInto(tail, index, off + copied, off + copied + n)
            used += n
            copied += n
        }
    }

    private fun copy(position: Int, target: ByteArray, off: Int, count: Int) {
        var copied = 0
        while (copied < count) {
            val absolute = position + copied
            val block = absolute / BLOCK
            if (block == blocks.size) {
                val index = absolute % BLOCK
                tail.copyInto(target, off + copied, index, index + count - copied)
                return
            }
            val start = absolute - absolute % WINDOW
            if (cacheStart != start) {
                cacheStart = -1
                var read = 0
                while (read < WINDOW) {
                    val n = Os.pread(blocks[block].fileDescriptor, cache, read, WINDOW - read,
                        (start % BLOCK + read).toLong())
                    if (n <= 0) throw EOFException("Incomplete Reader scratch block")
                    read += n
                }
                cacheStart = start
            }
            val index = absolute - start
            val n = minOf(WINDOW - index, count - copied)
            cache.copyInto(target, off + copied, index, index + n)
            copied += n
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        for (fd in blocks) runCatching { fd.close() }
        blocks.clear()
        super.close()
    }

    private inner class Slice : RandomAccess {
        private var origin = 0
        private var shared = 0
        private var start = 0
        private var size = 0
        private var cursor = 0
        private var released = false
        private val single = ByteArray(1)

        private fun checkOpen() {
            if (isClosed()) throw IOException("Reader buffer closed")
        }
        override fun isClosed() = released || closed
        override fun close() { released = true }
        override fun length() = size.toLong()
        override fun getPosition() = cursor.toLong()
        override fun available() = size - cursor
        override fun isEOF() = cursor == size
        override fun seek(position: Long) {
            checkOpen()
            if (position !in 0L..length()) throw EOFException("Invalid Reader buffer position")
            cursor = position.toInt()
        }
        override fun rewind(count: Int) = seek(getPosition() - count)
        override fun peek(): Int = read().also { if (it >= 0) cursor-- }
        override fun read(): Int = if (read(single) < 0) -1 else single[0].toInt() and 255
        override fun read(bytes: ByteArray) = read(bytes, 0, bytes.size)
        override fun read(bytes: ByteArray, off: Int, len: Int): Int {
            checkOpen()
            require(off >= 0 && len >= 0 && off <= bytes.size - len)
            if (len == 0) return 0
            if (isEOF()) return -1
            val n = minOf(len, available())
            guarded {
                val prefix = (shared - cursor).coerceIn(0, n)
                if (prefix > 0) copy(origin + cursor, bytes, off, prefix)
                if (prefix < n) copy(start + cursor + prefix - shared, bytes, off + prefix, n - prefix)
            }
            cursor += n
            if (this === input) inputEnd = cursor
            return n
        }
        override fun readFully(count: Int): ByteArray {
            checkOpen()
            guarded { require(count <= RESERVE) }
            if (count !in 0..available()) throw EOFException("Reader buffer limit")
            return ByteArray(count).also { read(it) }
        }
        override fun clear() {
            checkOpen()
            guarded { check(this !== input) }
            // Discard the view without refunding its logical charge.
            shared = 0
            size = 0
            cursor = 0
        }
        override fun write(value: Int) {
            single[0] = value.toByte()
            write(single)
        }
        override fun write(bytes: ByteArray) = write(bytes, 0, bytes.size)
        override fun write(bytes: ByteArray, off: Int, len: Int) {
            checkOpen()
            require(off >= 0 && len >= 0 && off <= bytes.size - len)
            guarded {
                check(this !== input && cursor == size) { "Unsupported Reader stream rewrite" }
                require(len <= SecurityLimits.MAX_OUTPUT_BYTES - charged)
                charged += len
                val candidate = inputEnd - RAW_CHUNK
                if (size == shared && len == RAW_CHUNK && bytes.size == len && candidate >= 0 &&
                    (size == 0 || candidate == origin + size)) {
                    copy(candidate, comparison, 0, len)
                    if (matcher.matches(comparison, bytes)) {
                        if (size == 0) origin = candidate
                        shared += len
                        return@guarded
                    }
                }
                if (size == shared) start = used
                check(start + size - shared == used) { "Interleaved Reader stream writes" }
                append(bytes, off, len)
            }
            size += len
            cursor = size
        }
    }
}

/**
 * Equality of two complete raw stream chunks. ART's byte-array intrinsic is much
 * faster on some devices and much slower on others. Compare the same data both
 * ways for at most 128 KiB per document, reversing order on alternate chunks.
 * Keep platform equality unless the direct loop wins at least 3/4 of the trials.
 * After that no clock or second comparison is needed. No byte data is retained.
 */
internal class ReaderChunkMatcher(private val clock: () -> Long = System::nanoTime) {
    private var trials = 0
    private var loopWins = 0

    fun matches(input: ByteArray, stream: ByteArray): Boolean {
        if (input.size != stream.size) return false
        if (trials == 16) {
            return if (loopWins >= 12) equalBytes(input, stream) else input.contentEquals(stream)
        }
        val loopFirst = trials++ % 2 == 0
        val start = clock()
        val first = if (loopFirst) equalBytes(input, stream) else input.contentEquals(stream)
        val middle = clock()
        val second = if (loopFirst) input.contentEquals(stream) else equalBytes(input, stream)
        val end = clock()
        check(first == second) { "Inconsistent Reader chunk comparison" }
        val loopTime = if (loopFirst) middle - start else end - middle
        val platformTime = if (loopFirst) end - middle else middle - start
        if (first && loopTime < platformTime) loopWins++
        return first
    }

    private fun equalBytes(input: ByteArray, stream: ByteArray): Boolean {
        for (i in input.indices) if (input[i] != stream[i]) return false
        return true
    }
}
