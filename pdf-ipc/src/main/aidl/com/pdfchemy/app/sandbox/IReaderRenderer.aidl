package com.pdfchemy.app.sandbox;
import android.os.ParcelFileDescriptor;
import android.os.IBinder;

// This binding is available only to the host. It is never passed to a document worker.
interface IReaderRenderer {
    boolean render(IBinder owner, in ParcelFileDescriptor source, String sha256, long size,
        int page, int width, long budgetBytes, in int[] viewport, in float[] legacyCrop,
        in ParcelFileDescriptor cancellation, in ParcelFileDescriptor output);
    void release(IBinder owner);
    int pageCount(IBinder owner, in ParcelFileDescriptor source, String sha256, long size,
        in ParcelFileDescriptor cancellation);
}
