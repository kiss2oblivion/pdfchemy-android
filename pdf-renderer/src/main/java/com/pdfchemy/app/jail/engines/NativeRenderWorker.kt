package com.pdfchemy.app.jail.engines
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import android.os.Process
import androidx.core.graphics.createBitmap
import com.pdfchemy.app.security.*
import java.io.FileOutputStream

class NativeRenderWorker : java.io.Closeable {
    private val reader = if (android.os.Build.VERSION.SDK_INT >= 30) SealedReader() else null
    private val gate = WorkerGate { Process.killProcess(Process.myPid()) }
    private fun <T> execute(pdf: ParcelFileDescriptor, output: ParcelFileDescriptor?, hash: String, size: Long, block: (PdfRenderer) -> T): T {
        try {
            val lease = gate.acquire(SecurityLimits.RENDER_DEADLINE_MS) ?: throw IllegalStateException("BUSY")
            lease.use {
                val start = android.os.SystemClock.elapsedRealtimeNanos()
                StagedIdentity.verifyAndRewind(pdf, hash, size)
                val verified = android.os.SystemClock.elapsedRealtimeNanos()
                return PdfRenderer(pdf).use { renderer ->
                    val opened = android.os.SystemClock.elapsedRealtimeNanos()
                    val value = block(renderer)
                    if (com.pdfchemy.nativerenderer.BuildConfig.DEBUG &&
                        android.util.Log.isLoggable("ReaderTiming", android.util.Log.DEBUG)) {
                        val end = android.os.SystemClock.elapsedRealtimeNanos()
                        android.util.Log.d("ReaderTiming", "verifyUs=${(verified-start)/1000} openUs=${(opened-verified)/1000} frameUs=${(end-opened)/1000}")
                    }
                    value
                }
            }
        } catch (e: Exception) {
            output?.let { runCatching { android.system.Os.ftruncate(it.fileDescriptor, 0) } }
            throw e
        } finally { runCatching { pdf.close() }; runCatching { output?.close() } }
    }
    private fun render(renderer: PdfRenderer, index: Int, maxWidth: Int, output: ParcelFileDescriptor, raw: Boolean,
                       maxPixels: Long = SecurityLimits.MAX_RENDER_PIXELS, region: ReaderRegion? = null,
                       legacyCrop: DisplayCrop? = null,
                       checkActive: () -> Unit = {}) {
        checkActive()
        require(index in 0 until renderer.pageCount)
        renderer.openPage(index).use { page ->
            require(page.width > 0 && page.height > 0)
            require(maxPixels in 1..SecurityLimits.MAX_RENDER_PIXELS)
            val requestedScale = minOf(2.0, maxWidth.coerceIn(1, SecurityLimits.MAX_RENDER_DIMENSION).toDouble() / page.width,
                kotlin.math.sqrt(maxPixels.toDouble() / page.width / page.height))
            val transform = region?.let {
                val sx = it.fullWidth.toFloat() / page.width
                val sy = it.fullHeight.toFloat() / page.height
                require(sx.isFinite() && sy.isFinite() && sx in 0f..64f && sy in 0f..64f)
                require(kotlin.math.abs(sx - sy) <= .02f * maxOf(sx, sy)) { "Viewport aspect mismatch" }
                android.graphics.Matrix().apply {
                    setScale(sx, sy)
                    postTranslate(-it.x.toFloat(), -it.y.toFloat())
                    legacyCrop?.correct(this, page.width, page.height)
                }
            }
            val (w, h) = if (region != null) region.width to region.height else
                SecurityLimits.safeRenderSize(page.width.toDouble(), page.height.toDouble(), requestedScale)
            require(w.toLong() * h <= maxPixels)
            val bitmap = createBitmap(w, h)
            try {
                Canvas(bitmap).drawColor(Color.WHITE)
                checkActive()
                page.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                checkActive()
                FileOutputStream(output.fileDescriptor).use { stream ->
                    val bounded = BoundedOutputStream(stream)
                    if (raw) PixelWire.write(bitmap, bounded, checkActive)
                    else check(bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bounded))
                }
            } finally { bitmap.recycle() }
        }
    }

    fun getPageCount(pdf: ParcelFileDescriptor, hash: String, size: Long) = execute(pdf, null, hash, size) { it.pageCount }
    fun debugBlock(pdf: ParcelFileDescriptor, hash: String, size: Long) {
        execute(pdf, null, hash, size) {
            check(com.pdfchemy.nativerenderer.BuildConfig.DEBUG)
            while (true) Thread.sleep(1000)
        }
    }
    fun jpeg(pdf: ParcelFileDescriptor, index: Int, output: ParcelFileDescriptor, hash: String, size: Long) { execute(pdf, output, hash, size) { render(it, index, SecurityLimits.MAX_RENDER_DIMENSION, output, false) } }
    fun pixels(pdf: ParcelFileDescriptor, index: Int, output: ParcelFileDescriptor, hash: String, size: Long, width: Int) { execute(pdf, output, hash, size) { render(it, index, width, output, true) } }
    private class FrameCancelled : IllegalStateException("Frame cancelled")

    // Count and pixels use the same watchdog, sealed snapshot, version checks
    // and cancellation signal. Unsupported kernels still verify on every call.
    private fun withReader(
        owner: android.os.IBinder, pdf: ParcelFileDescriptor, hash: String, size: Long,
        cancellation: ParcelFileDescriptor, action: (PdfRenderer, () -> Unit) -> Unit
    ): Boolean {
        val lease = gate.acquire(SecurityLimits.RENDER_DEADLINE_MS) ?: error("BUSY")
        lease.use {
            // The host owns the only writer. HUP signals cancellation, including
            // cancellation before this transaction arrived. Never wait for pipe data.
            val fd = cancellation.fileDescriptor
            require(android.system.OsConstants.S_ISFIFO(android.system.Os.fstat(fd).st_mode))
            val poll = arrayOf(android.system.StructPollfd().also {
                it.fd = fd
                it.events = android.system.OsConstants.POLLIN.toShort()
            })
            val checkActive: () -> Unit = {
                if (android.system.Os.poll(poll, 0) != 0) throw FrameCancelled()
            }
            checkActive()
            var stopped = false
            val paint: (PdfRenderer) -> Unit = {
                try {
                    action(it, checkActive)
                } catch (_: FrameCancelled) {
                    // Allow the verified session to reschedule its idle timeout.
                    // Reject the incomplete transfer below before returning to the broker.
                    stopped = true
                }
            }
            val sealed = android.os.Build.VERSION.SDK_INT >= 30 &&
                reader?.render(owner, pdf, hash, size, checkActive, paint) == true
            if (!sealed) {
                StagedIdentity.verifyAndRewind(pdf, hash, size, checkActive)
                checkActive()
                PdfRenderer(pdf).use(paint)
            }
            if (stopped) throw FrameCancelled()
            checkActive()
            return sealed
        }
    }

    fun readerPageCount(
        owner: android.os.IBinder, pdf: ParcelFileDescriptor, hash: String, size: Long,
        cancellation: ParcelFileDescriptor
    ): Int {
        try {
            var count = 0
            withReader(owner, pdf, hash, size, cancellation) { renderer, _ ->
                count = renderer.pageCount
                require(count in 1..SecurityLimits.MAX_PAGE_COUNT)
            }
            return count
        } finally {
            runCatching { pdf.close() }
            runCatching { cancellation.close() }
        }
    }

    fun readerPixels(
        owner: android.os.IBinder, pdf: ParcelFileDescriptor, hash: String, size: Long,
        index: Int, width: Int, budgetBytes: Long, viewport: IntArray, legacyCrop: FloatArray,
        cancellation: ParcelFileDescriptor, output: ParcelFileDescriptor
    ): Boolean {
        try {
            require(width in 1..SecurityLimits.MAX_RENDER_DIMENSION)
            require(budgetBytes in 4L..(SecurityLimits.MAX_RENDER_PIXELS * 4))
            val region = if (viewport.isEmpty()) null else ReaderRegion.parse(viewport)
            val crop = if (legacyCrop.isEmpty()) null else {
                require(region != null && android.os.Build.VERSION.SDK_INT < 30)
                DisplayCrop.parse(legacyCrop)
            }
            return withReader(owner, pdf, hash, size, cancellation) { renderer, checkActive ->
                render(renderer, index, width, output, true, budgetBytes / 4, region, crop, checkActive)
            }
        } catch (failure: Exception) {
            runCatching { android.system.Os.ftruncate(output.fileDescriptor, 0) }
            throw failure
        } finally {
            runCatching { pdf.close() }
            runCatching { cancellation.close() }
            runCatching { output.close() }
        }
    }

    fun trimReader() {
        if (android.os.Build.VERSION.SDK_INT >= 30) reader?.trim()
    }

    fun releaseReader(owner: android.os.IBinder) {
        if (android.os.Build.VERSION.SDK_INT >= 30) reader?.release(owner)
    }

    override fun close() {
        if (android.os.Build.VERSION.SDK_INT >= 30) reader?.close()
        gate.close()
    }
}
