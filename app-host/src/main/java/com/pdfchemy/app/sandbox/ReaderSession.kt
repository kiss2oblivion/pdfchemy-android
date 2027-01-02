package com.pdfchemy.app.sandbox

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.security.SecurityLimits
import com.pdfchemy.app.utils.DocumentStager
import com.pdfchemy.app.utils.ResourceTransferOwner
import java.io.Closeable
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.withLock
import com.pdfchemy.app.logic.JailEngineBridge
import com.pdfchemy.app.logic.ReaderCropContract

/** One token per accepted staged identity. Only the renderer may retain a parser. */
internal class ReaderSession(context: Context, val uri: Uri) : Closeable {
    private val app = context.applicationContext ?: context
    private val document = requireNotNull(DocumentStager.stagedFor(uri))
    private val owner = Binder()
    private val closed = CompletableDeferred<Unit>()
    private var connection: Connection? = null // Serialized by NativeRendererAccess.
    private val cleanup = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile var isSealed = false
        private set

    private class Connection : ServiceConnection {
        val service = CompletableDeferred<IReaderRenderer>()
        @Volatile var dead = false
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder == null || dead) disconnect()
            else service.complete(IReaderRenderer.Stub.asInterface(binder))
        }
        private fun disconnect() {
            dead = true
            service.completeExceptionally(IllegalStateException("Reader renderer disconnected"))
        }
        override fun onBindingDied(name: ComponentName?) = disconnect()
        override fun onServiceDisconnected(name: ComponentName?) = disconnect()
        override fun onNullBinding(name: ComponentName?) = disconnect()
    }

    private fun unbind() {
        val current = connection ?: return
        connection = null
        isSealed = false
        runCatching { app.unbindService(current) }
    }

    private suspend fun renderer(): IReaderRenderer {
        val existing = connection
        if (existing != null && !existing.dead) {
            val service = existing.service.await()
            if (service.asBinder().isBinderAlive) return service
        }
        unbind()
        val intent = Intent(IReaderRenderer::class.java.name)
            .setClassName(app, "com.pdfchemy.app.sandbox.PdfNativeRendererService")
        val created = Connection()
        check(app.bindService(intent, created, Context.BIND_AUTO_CREATE))
        connection = created
        return try {
            withTimeout(10_000L) { created.service.await() }
        } catch (failure: Throwable) {
            unbind()
            throw failure
        }
    }

    // The full-page renderer handles intrinsic rotation itself. Only legacy matrix
    // calls need metadata. Fetch it before acquiring the renderer permit and keep
    // one page per immutable document so adjacent tiles share a single lookup.
    private val cropLock = kotlinx.coroutines.sync.Mutex()
    private var lastCrop: ReaderCropContract? = null
    private suspend fun tileCrop(pageIndex: Int): FloatArray = cropLock.withLock {
        val metadata = lastCrop?.takeIf { it.index == pageIndex } ?:
            JailEngineBridge.callTyped<ReaderCropContract>(
                app, "READER_CROP", uri, null, params = mapOf("index" to pageIndex)
            ).also {
                check(it.index == pageIndex && !closed.isCompleted && DocumentStager.stagedFor(uri) === document)
                lastCrop = it
            }
        if (metadata.correctRaw) metadata.crop.wire() else FloatArray(0)
    }

    // Cancel only the child that owns the frame, including time queued for a
    // renderer permit. Caller jobs and other clients of the permit stay alive.
    private suspend fun <T> whileOpen(block: suspend () -> T) = withContext(Dispatchers.IO) {
        val frame = coroutineContext.job
        val onClose = closed.invokeOnCompletion { frame.cancel() }
        try {
            ensureActive()
            block()
        } finally {
            onClose.dispose()
        }
    }

    // Called with both the document lease and the renderer permit held. Keep
    // them until Binder returns even if closing the pipe cancels the request.
    private suspend fun <T> request(
        call: (IReaderRenderer, ParcelFileDescriptor, ParcelFileDescriptor) -> T
    ): T {
        check(!closed.isCompleted && DocumentStager.stagedFor(uri) === document)
        currentCoroutineContext().ensureActive()
        val binder = renderer()
        try {
            val result = requireNotNull(app.contentResolver.openFileDescriptor(uri, "r")).use { source ->
                val pipe = ParcelFileDescriptor.createPipe()
                pipe[0].use { cancellation ->
                    pipe[1].use { signal ->
                        suspendCancellableCoroutine<T> { pending ->
                            pending.invokeOnCancellation { runCatching { signal.close() } }
                            if (pending.isActive) pending.resumeWith(runCatching { call(binder, source, cancellation) })
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            check(!closed.isCompleted && DocumentStager.stagedFor(uri) === document)
            return result
        } catch (failure: Throwable) {
            currentCoroutineContext().ensureActive()
            unbind()
            throw failure
        }
    }

    suspend fun pageCount(): Int = whileOpen {
        DocumentStager.retain(document).use {
            NativeRendererAccess.withPermit {
                request { binder, source, cancellation ->
                    binder.pageCount(owner, source, document.sha256, document.size, cancellation)
                        .also { require(it in 1..SecurityLimits.MAX_PAGE_COUNT) }
                }
            }
        }
    }

    suspend fun render(
        pageIndex: Int, width: Int,
        transfer: ResourceTransferOwner<Bitmap> = ResourceTransferOwner { it.recycle() },
        budgetBytes: Long = SecurityLimits.MAX_RENDER_PIXELS * 4,
        region: com.pdfchemy.app.security.ReaderRegion? = null
    ): Bitmap? {
        check(!closed.isCompleted)
        require(pageIndex in 0 until SecurityLimits.MAX_PAGE_COUNT && width > 0)
        try {
            whileOpen {
                DocumentStager.retain(document).use {
                    val crop = if (region != null && android.os.Build.VERSION.SDK_INT < 30) {
                        tileCrop(pageIndex)
                    } else FloatArray(0)
                    NativeRendererCoordinator.stageRenderedPixels(app, transfer, budgetBytes) { output ->
                        isSealed = request { binder, source, cancellation ->
                            binder.render(owner, source, document.sha256, document.size, pageIndex,
                                width.coerceAtMost(SecurityLimits.MAX_RENDER_DIMENSION), budgetBytes,
                                region?.wire() ?: IntArray(0), crop, cancellation, output)
                        }
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            check(!closed.isCompleted)
            val bitmap = transfer.commit()
            if (region != null && bitmap != null && (bitmap.width != region.width || bitmap.height != region.height)) {
                bitmap.recycle()
                error("Unexpected Reader tile dimensions")
            }
            return bitmap
        } catch (failure: Throwable) {
            transfer.discard()
            throw failure
        }
    }

    fun trim() {
        if (!closed.isCompleted) release(false)
    }

    private fun release(final: Boolean) {
        cleanup.launch {
            try {
                NativeRendererAccess.withPermit {
                    try {
                        val current = connection
                        if (current != null && !current.dead) current.service.await().release(owner)
                    } catch (_: Exception) {
                        // A dead service has already released its renderer.
                    } finally { unbind() }
                }
            } finally {
                if (final) cleanup.cancel()
            }
        }
    }

    override fun close() {
        if (closed.complete(Unit)) release(true)
    }
}
