package com.pdfchemy.app.jail.engines

import android.graphics.pdf.PdfRenderer
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import com.pdfchemy.app.security.SecurityLimits
import com.pdfchemy.app.security.StagedIdentity
import java.io.Closeable
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Access is serialized by the native worker gate. The host never receives the snapshot. */
@RequiresApi(30)
internal class SealedReader : Closeable {
    private companion object {
        // Linux UAPI linux/memfd.h and linux/fcntl.h. These constants aren't in OsConstants.
        const val ALLOW_SEALING = 2
        const val ADD_SEALS = 1024 + 9
        const val GET_SEALS = 1024 + 10
        const val READ_ONLY = 1 or 2 or 4 or 8 // SEAL, SHRINK, GROW, WRITE
        const val IDLE_MS = 60_000L
        const val LIFETIME_MS = 5 * 60_000L
    }

    private data class FileVersion(
        val device: Long, val inode: Long, val length: Long,
        val changeSeconds: Long, val changeNanos: Long,
        val writeSeconds: Long, val writeNanos: Long
    )

    private fun version(pfd: ParcelFileDescriptor): FileVersion {
        val stat = Os.fstat(pfd.fileDescriptor)
        require(OsConstants.S_ISREG(stat.st_mode))
        val flags = Os.fcntlInt(pfd.fileDescriptor, OsConstants.F_GETFL, 0)
        require(flags and OsConstants.O_ACCMODE == OsConstants.O_RDONLY)
        return FileVersion(stat.st_dev, stat.st_ino, stat.st_size, stat.st_ctim.tv_sec,
            stat.st_ctim.tv_nsec, stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec)
    }

    private class Entry(
        val owner: IBinder, val version: FileVersion, val hash: String,
        val renderer: PdfRenderer, val death: IBinder.DeathRecipient
    ) {
        val created = SystemClock.elapsedRealtime()
        var lastUse = created
        var timer: ScheduledFuture<*>? = null
    }

    private val clock = ScheduledThreadPoolExecutor(1).apply { removeOnCancelPolicy = true }
    private var active: Entry? = null
    private var closed = false

    /** No mapping and no path reopen. Seal against writes and size changes before hashing.
     * A device without memfd or seal support falls back to one-shot verification. */
    private fun freeze(source: ParcelFileDescriptor, size: Long, checkActive: () -> Unit): ParcelFileDescriptor? {
        val raw = try {
            Os.memfd_create("reader", OsConstants.MFD_CLOEXEC or ALLOW_SEALING)
        } catch (_: ErrnoException) {
            return null
        }
        try {
            val bytes = ByteArray(64 * 1024)
            var remaining = size
            Os.lseek(source.fileDescriptor, 0, OsConstants.SEEK_SET)
            while (remaining > 0) {
                checkActive()
                val n = Os.read(source.fileDescriptor, bytes, 0, minOf(remaining, bytes.size.toLong()).toInt())
                require(n > 0) { "Snapshot truncated" }
                var offset = 0
                while (offset < n) {
                    val written = Os.write(raw, bytes, offset, n - offset)
                    check(written > 0)
                    offset += written
                }
                remaining -= n
            }
            try {
                Os.fcntlInt(raw, ADD_SEALS, READ_ONLY)
                if (Os.fcntlInt(raw, GET_SEALS, 0) and READ_ONLY != READ_ONLY) return null
            } catch (_: ErrnoException) {
                return null
            }
            return ParcelFileDescriptor.dup(raw)
        } finally { Os.close(raw) }
    }

    @Synchronized
    fun render(
        owner: IBinder, source: ParcelFileDescriptor, hash: String, size: Long,
        checkActive: () -> Unit, paint: (PdfRenderer) -> Unit
    ): Boolean {
        check(!closed && owner.isBinderAlive)
        SecurityLimits.requireIdentity(hash, size)
        val stamp = version(source)
        require(stamp.length == size)
        val start = SystemClock.elapsedRealtimeNanos()
        val now = SystemClock.elapsedRealtime()
        val old = active
        if (old != null && (owner != old.owner || now - old.created >= LIFETIME_MS || now - old.lastUse >= IDLE_MS)) {
            retire()
        }
        var verified = start
        var opened = start
        try {
            val entry = active ?: run {
                val snapshot = freeze(source, size, checkActive) ?: return false
                val renderer = try {
                    StagedIdentity.verifyAndRewind(snapshot, hash, size, checkActive)
                    checkActive()
                    require(version(source) == stamp) { "Staged document changed" }
                    verified = SystemClock.elapsedRealtimeNanos()
                    PdfRenderer(snapshot)
                } catch (failure: Throwable) {
                    snapshot.close()
                    throw failure
                }
                opened = SystemClock.elapsedRealtimeNanos()
                val death = IBinder.DeathRecipient { release(owner) }
                val next = Entry(owner, stamp, hash, renderer, death)
                active = next
                owner.linkToDeath(death, 0)
                require(renderer.pageCount in 1..SecurityLimits.MAX_PAGE_COUNT)
                next
            }
            require(entry.hash == hash && entry.version == stamp && entry.owner == owner) {
                "Staged document does not match the Reader session"
            }
            paint(entry.renderer)
            require(version(source) == stamp && owner.isBinderAlive)
            if (com.pdfchemy.nativerenderer.BuildConfig.DEBUG &&
                android.util.Log.isLoggable("ReaderTiming", android.util.Log.DEBUG)) {
                val end = SystemClock.elapsedRealtimeNanos()
                android.util.Log.d("ReaderTiming", "verifyUs=${(verified-start)/1000} openUs=${(opened-verified)/1000} frameUs=${(end-opened)/1000}")
            }
            entry.lastUse = SystemClock.elapsedRealtime()
            entry.timer?.cancel(false)
            val untilExpiry = minOf(IDLE_MS, LIFETIME_MS - (entry.lastUse - entry.created))
            entry.timer = clock.schedule({ expire(entry) }, untilExpiry, TimeUnit.MILLISECONDS)
            return true
        } catch (failure: Throwable) {
            retire()
            throw failure
        }
    }

    @Synchronized
    private fun expire(entry: Entry) {
        val now = SystemClock.elapsedRealtime()
        if (active === entry && (now - entry.lastUse >= IDLE_MS || now - entry.created >= LIFETIME_MS)) retire()
    }

    private fun retire() {
        val entry = active ?: return
        active = null
        entry.timer?.cancel(false)
        runCatching { entry.owner.unlinkToDeath(entry.death, 0) }
        entry.renderer.close()
    }

    @Synchronized
    fun release(owner: IBinder) {
        if (active?.owner == owner) retire()
    }

    fun trim() {
        // Do not block a service lifecycle callback on a running native render.
        if (!clock.isShutdown) clock.execute { synchronized(this) { retire() } }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            retire()
            clock.shutdownNow()
        }
    }
}
