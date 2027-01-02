package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.system.Os
import android.util.AtomicFile
import androidx.core.content.FileProvider
import com.pdfchemy.app.jail.HostOutputTransaction
import com.pdfchemy.app.security.BoundedOutputStream
import com.pdfchemy.app.security.SecurityLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class SavedScan(
    val id: String, val name: String, val uri: Uri, val modifiedAt: Long, val bytes: Long
)

internal class SavedScanStore(
    private val context: Context,
    private val budget: Long = MAX_SAVED_BYTES
) {
    private val directory = File(context.filesDir, "scans")
    private val authority = "${context.packageName}.fileprovider"
    private val labels = File(context.noBackupFilesDir, "scan-labels")

    companion object {
        const val MAX_SAVED_BYTES = 500L * 1024 * 1024
        private val lock = Mutex()

        fun pdfName(raw: String): String {
            val text = raw.trim()
            val stem = if (text.endsWith(".pdf", ignoreCase = true)) text.dropLast(4).trimEnd() else text
            require(stem.isNotBlank() && stem.length <= 120 && !stem.startsWith('.') && !stem.endsWith('.'))
            require(OutputPolicy.safeName(stem) == stem && stem.none {
                it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029'
            })
            require(stem.toByteArray().size <= 200)
            return "$stem.pdf"
        }
    }

    private fun files(): List<File> {
        if (!directory.exists()) return emptyList()
        return checkNotNull(directory.listFiles()).filter {
            it.isFile && it.extension.equals("pdf", ignoreCase = true) && it.length() > 0L
        }
    }

    // The persistent private filename stays unchanged. Bind a handle to this file,
    // including the inode, so a stale dialog cannot act on a replacement at that path.
    private fun id(file: File): String {
        val stat = Os.lstat(file.path)
        require(android.system.OsConstants.S_ISREG(stat.st_mode))
        val material = "${file.name}/${stat.st_dev}/${stat.st_ino}/${stat.st_size}/${stat.st_mtime}"
        return android.util.Base64.encodeToString(
            java.security.MessageDigest.getInstance("SHA-256").digest(material.toByteArray()),
            android.util.Base64.NO_WRAP or android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING
        )
    }

    private fun find(id: String): File = files().single { this.id(it) == id }
    private fun label(id: String) = AtomicFile(File(labels, id))

    suspend fun list(): List<SavedScan> = withContext(Dispatchers.IO) {
        lock.withLock {
            files().map(::describe)
                .sortedWith(compareByDescending<SavedScan> { it.modifiedAt }.thenBy { it.name })
        }
    }

    suspend fun rename(id: String, requested: String): SavedScan = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = find(id)
            val name = pdfName(requested)
            require(files().none { it != file && describe(it).name.equals(name, ignoreCase = true) })
            check(labels.isDirectory || labels.mkdirs())
            val metadata = label(id)
            val stream = metadata.startWrite()
            try {
                stream.write(name.toByteArray())
                currentCoroutineContext().ensureActive()
                metadata.finishWrite(stream)
            } catch (failure: Throwable) {
                metadata.failWrite(stream)
                throw failure
            }
            describe(file).also { check(it.name == name) }
        }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            val file = find(id)
            currentCoroutineContext().ensureActive()
            check(file.delete())
            label(id).delete()
        }
    }

    suspend fun export(id: String, target: Uri) = withContext(Dispatchers.IO) {
        require(OutputPolicy.isFreshCopy(target) && !matches(target))
        if (target.scheme == "file") require(File(requireNotNull(target.path)).canonicalFile.parentFile != directory.canonicalFile)
        HostOutputTransaction(context, listOf(target)).use { transaction ->
            lock.withLock {
                val file = find(id)
                val size = file.length()
                require(size in 1..SecurityLimits.MAX_PDF_FILESIZE)
                file.inputStream().use { input ->
                    ParcelFileDescriptor.AutoCloseOutputStream(transaction.workerDescriptors.single().dup()).use { output ->
                        copy(input, output, size)
                    }
                }
                check(this@SavedScanStore.id(file) == id)
            }
            transaction.validateAndSnapshot("{\"success\":true}")
            transaction.commit()
        }
    }

    private suspend fun copy(input: InputStream, output: OutputStream, expected: Long? = null) {
        val buffer = ByteArray(64 * 1024)
        var copied = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val count = input.read(buffer)
            if (count < 0) break
            copied += count
            require(count > 0 && copied <= (expected ?: SecurityLimits.MAX_PDF_FILESIZE))
            output.write(buffer, 0, count)
        }
        check(copied > 0 && (expected == null || copied == expected))
    }

    suspend fun save(source: Uri, prefix: String): SavedScan = withContext(Dispatchers.IO) {
        lock.withLock {
            check(directory.isDirectory || directory.mkdirs()) { "Cannot create the scan directory" }
            val entries = checkNotNull(directory.listFiles())
            // Include unfinished writes in accounting. Never evict a saved scan to make space.
            val remaining = budget.coerceIn(0L, MAX_SAVED_BYTES) - entries.sumOf { it.length() }
            require(entries.size < SecurityLimits.MAX_OUTPUT_FILES && remaining > 0)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
            val safe = prefix.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(24)
            val pending = File.createTempFile("$safe$stamp", ".part", directory)
            try {
                requireNotNull(context.contentResolver.openInputStream(source)).use { input ->
                    BoundedOutputStream(pending.outputStream(), minOf(remaining, SecurityLimits.MAX_PDF_FILESIZE)).use {
                        copy(input, it)
                    }
                }
                currentCoroutineContext().ensureActive()
                val output = File(directory, pending.nameWithoutExtension + ".pdf")
                check(!output.exists())
                Os.rename(pending.path, output.path)
                describe(output)
            } finally { pending.delete() }
        }
    }

    fun matches(uri: Uri?): Boolean =
        uri?.scheme == "content" && uri.authority == authority &&
            uri.pathSegments.size == 2 && uri.pathSegments.first() == "internal_scans"

    private fun describe(file: File): SavedScan {
        val id = id(file)
        val name = try {
            label(id).openRead().use {
                require(it.channel.size() in 1..204)
                pdfName(it.readBytes().toString(Charsets.UTF_8))
            }
        } catch (_: java.io.IOException) {
            file.name
        } catch (_: IllegalArgumentException) {
            file.name
        }
        val uri = if (name == file.name) FileProvider.getUriForFile(context, authority, file)
            else FileProvider.getUriForFile(context, authority, file, name)
        return SavedScan(id, name, uri, file.lastModified(), file.length())
    }
}
