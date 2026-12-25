package com.pdfchemy.app.logic

import android.content.Context
import android.net.Uri
import android.system.Os
import androidx.core.content.FileProvider
import com.pdfchemy.app.security.BoundedOutputStream
import com.pdfchemy.app.security.SecurityLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class SavedScan(val name: String, val uri: Uri, val modifiedAt: Long)

internal class SavedScanStore(private val context: Context) {
    private val directory = File(context.filesDir, "scans")
    private val authority = "${context.packageName}.fileprovider"

    suspend fun list(): List<SavedScan> = withContext(Dispatchers.IO) {
        directory.listFiles().orEmpty().asSequence()
            .filter { it.isFile && it.extension.equals("pdf", ignoreCase = true) && it.length() > 0 }
            .map(::describe)
            .sortedWith(compareByDescending<SavedScan> { it.modifiedAt }.thenBy { it.name })
            .toList()
    }

    suspend fun save(source: Uri, prefix: String): SavedScan = withContext(Dispatchers.IO) {
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create the scan directory" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
        val pending = File.createTempFile("$prefix${stamp}_", ".part", directory)
        try {
            val input = requireNotNull(context.contentResolver.openInputStream(source)) { "Cannot read scanned PDF" }
            input.use {
                BoundedOutputStream(pending.outputStream(), SecurityLimits.MAX_PDF_FILESIZE).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                    }
                }
            }
            require(pending.length() > 0) { "Scanned PDF is empty" }
            currentCoroutineContext().ensureActive()
            val output = File(directory, pending.nameWithoutExtension + ".pdf")
            Os.rename(pending.path, output.path)
            describe(output)
        } finally {
            pending.delete()
        }
    }

    fun matches(uri: Uri?): Boolean =
        uri?.scheme == "content" && uri.authority == authority &&
            uri.pathSegments.size == 2 && uri.pathSegments.first() == "internal_scans"

    private fun describe(file: File): SavedScan =
        SavedScan(file.name, FileProvider.getUriForFile(context, authority, file), file.lastModified())
}
