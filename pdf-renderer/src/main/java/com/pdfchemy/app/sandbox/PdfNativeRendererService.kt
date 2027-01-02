package com.pdfchemy.app.sandbox
import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import com.pdfchemy.app.jail.engines.NativeRenderWorker
import com.pdfchemy.nativerenderer.BuildConfig

class PdfNativeRendererService : Service() {
    private val worker = NativeRenderWorker()
    private fun isAuthorizedDebugHost(): Boolean =
        BuildConfig.DEBUG && Binder.getCallingUid() == applicationInfo.uid

    private val binder = object : IPdfNativeRendererService.Stub() {
        override fun getWorkerPid() = Process.myPid()
        override fun getWorkerUid() = Process.myUid()
        override fun debugBlock(pdfPfd: ParcelFileDescriptor, sha256: String, size: Long) {
            if (!isAuthorizedDebugHost()) {
                pdfPfd.close()
                throw SecurityException("Debug renderer blocking is restricted to debug host callers")
            }
            worker.debugBlock(pdfPfd, sha256, size)
        }
        override fun abortWorker() {
            if (!isAuthorizedDebugHost()) return
            Process.killProcess(Process.myPid())
        }
        override fun getPageCount(pdfPfd: ParcelFileDescriptor, sha256: String, size: Long): Int = worker.getPageCount(pdfPfd, sha256, size)
        override fun renderPageToJpeg(pdfPfd: ParcelFileDescriptor, pageIndex: Int, outputJpegPfd: ParcelFileDescriptor, sha256: String, size: Long) = worker.jpeg(pdfPfd, pageIndex, outputJpegPfd, sha256, size)
        override fun renderPageToPixels(pdfPfd: ParcelFileDescriptor, pageIndex: Int, outputPfd: ParcelFileDescriptor, sha256: String, size: Long, maxWidth: Int) = worker.pixels(pdfPfd, pageIndex, outputPfd, sha256, size, maxWidth)
    }
    private val reader = object : IReaderRenderer.Stub() {
        override fun render(owner: IBinder, source: ParcelFileDescriptor, sha256: String, size: Long,
                            page: Int, width: Int, budgetBytes: Long, viewport: IntArray, legacyCrop: FloatArray,
                            cancellation: ParcelFileDescriptor, output: ParcelFileDescriptor): Boolean {
            if (Binder.getCallingUid() != applicationInfo.uid) {
                source.close()
                cancellation.close()
                output.close()
                throw SecurityException("Reader binding requires the host")
            }
            return worker.readerPixels(owner, source, sha256, size, page, width, budgetBytes, viewport, legacyCrop, cancellation, output)
        }

        override fun pageCount(owner: IBinder, source: ParcelFileDescriptor, sha256: String, size: Long,
                               cancellation: ParcelFileDescriptor): Int {
            if (Binder.getCallingUid() != applicationInfo.uid) {
                source.close()
                cancellation.close()
                throw SecurityException("Reader binding requires the host")
            }
            return worker.readerPageCount(owner, source, sha256, size, cancellation)
        }

        override fun release(owner: IBinder) {
            if (Binder.getCallingUid() == applicationInfo.uid) worker.releaseReader(owner)
        }
    }

    override fun onBind(intent: Intent?): IBinder =
        if (intent?.action == IReaderRenderer::class.java.name) reader else binder
    override fun onTrimMemory(level: Int) {
        worker.trimReader()
        super.onTrimMemory(level)
    }

    override fun onDestroy() { worker.close(); super.onDestroy() }
}
