package com.pdfchemy.app.logic

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

data class ReaderPageKey(
    val uriString: String,
    val pageIndex: Int,
    val targetWidth: Int,
    val fitPage: Boolean = false,
    val region: com.pdfchemy.app.security.ReaderRegion? = null,
    val inverted: Boolean = false
)

data class ZoomTransformResult(
    val scale: Float,
    val offsetX: Float,
    val offsetY: Float,
    val verticalScrollDelta: Float = 0f,
    val horizontalScrollDelta: Float = 0f
)

/**
 * Bounded, reference-counted LRU bitmap cache for PDF Reader pages.
 * Prevents redundant IPC page re-rendering during continuous scrolling while
 * guaranteeing that bitmaps are never recycled while still bound to an active
 * Composable and are deterministically released on eviction or reader exit.
 */
class BoundedPageBitmapCache(
    private val maxEntries: Int = 6,
    private val maxBytes: Long = 32L * 1024L * 1024L
) {
    private data class CacheEntry(
        val key: ReaderPageKey,
        val bitmap: Bitmap,
        val byteCount: Long
    )

    private val entries = LinkedHashMap<ReaderPageKey, CacheEntry>(maxEntries + 2, 0.75f, true)
    private val refCounts = HashMap<Bitmap, Int>()
    private val pendingRecycle = HashSet<Bitmap>()
    private var reservedBytes = 0L
    val tilePixels: Long get() = minOf(maxBytes / 12, 3L * 1024 * 1024)

    /** Reserve capacity before the worker hands any pixels back. Visible or retired
     * frames stay charged until their last consumer releases them. */
    @Synchronized
    fun reserveFrame(requestBytes: Long): FrameReservation {
        require(requestBytes > 0)
        val wanted = minOf(requestBytes, maxBytes / 3)
        val it = entries.entries.iterator()
        while (it.hasNext() && totalBytes() + wanted > maxBytes) {
            val entry = it.next().value
            if ((refCounts[entry.bitmap] ?: 0) > 0) continue
            it.remove()
            evictionCount++
            retireBitmap(entry.bitmap)
        }
        val allowance = minOf(wanted, maxBytes - totalBytes())
        check(allowance >= 4) { "Reader has no free frame capacity" }
        reservedBytes += allowance
        return FrameReservation(allowance)
    }

    inner class FrameReservation internal constructor(val bytes: Long) : java.io.Closeable {
        private var done = false
        fun publish(key: ReaderPageKey, bitmap: Bitmap): Bitmap = synchronized(this@BoundedPageBitmapCache) {
            check(!done && !bitmap.isRecycled && bitmap.allocationByteCount <= bytes)
            close()
            putAndAcquire(key, bitmap)
        }
        override fun close() = synchronized(this@BoundedPageBitmapCache) {
            if (!done) {
                done = true
                reservedBytes -= bytes
            }
        }
    }

    var hitCount: Int = 0
        private set
    var missCount: Int = 0
        private set
    var evictionCount: Int = 0
        private set

    @Synchronized
    fun acquire(key: ReaderPageKey): Bitmap? {
        val entry = entries[key]
        if (entry == null || entry.bitmap.isRecycled) {
            if (entry != null) {
                entries.remove(key)
            }
            missCount++
            return null
        }
        hitCount++
        refCounts[entry.bitmap] = (refCounts[entry.bitmap] ?: 0) + 1
        return entry.bitmap
    }

    @Synchronized
    fun putAndAcquire(key: ReaderPageKey, bitmap: Bitmap): Bitmap {
        if (bitmap.isRecycled) return bitmap

        val existing = entries.remove(key)
        if (existing != null && existing.bitmap !== bitmap) {
            retireBitmap(existing.bitmap)
        }

        val byteCount = bitmap.allocationByteCount.toLong().coerceAtLeast(1L)
        val newEntry = CacheEntry(key, bitmap, byteCount)
        entries[key] = newEntry
        pendingRecycle.remove(bitmap)
        refCounts[bitmap] = (refCounts[bitmap] ?: 0) + 1

        trimToBudget(protectedKey = key)
        return bitmap
    }

    @Synchronized
    fun release(bitmap: Bitmap?) {
        if (bitmap == null) return
        val currentRefs = (refCounts[bitmap] ?: 0) - 1
        if (currentRefs <= 0) {
            refCounts.remove(bitmap)
            if (pendingRecycle.remove(bitmap)) {
                if (!bitmap.isRecycled) {
                    bitmap.recycle()
                }
            }
        } else {
            refCounts[bitmap] = currentRefs
        }
    }

    @Synchronized
    fun clear() {
        val allEntries = entries.values.toList()
        entries.clear()
        for (entry in allEntries) {
            retireBitmap(entry.bitmap)
        }
    }

    @Synchronized
    fun cachedEntryCount(): Int = entries.size

    @Synchronized
    fun totalBytes(): Long = entries.values.sumOf { it.byteCount } + reservedBytes +
        pendingRecycle.sumOf { if (it.isRecycled) 0L else it.allocationByteCount.toLong() }

    @Synchronized
    fun activeReferenceCount(bitmap: Bitmap): Int = refCounts[bitmap] ?: 0

    @Synchronized
    fun onTrimMemory(level: Int) {
        // These callbacks are still delivered on API 24-33. Keep their eviction semantics.
        @Suppress("DEPRECATION")
        val runningCritical = ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        @Suppress("DEPRECATION")
        val runningLow = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
        if (level >= runningCritical ||
            level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
        ) {
            clear()
            return
        }
        if (level >= runningLow) {
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val candidate = iterator.next()
                val refs = refCounts[candidate.value.bitmap] ?: 0
                if (refs <= 0) {
                    iterator.remove()
                    evictionCount++
                    retireBitmap(candidate.value.bitmap)
                }
            }
        }
    }

    private fun trimToBudget(protectedKey: ReaderPageKey? = null) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() && (entries.size > maxEntries || totalBytes() > maxBytes)) {
            val candidate = iterator.next()
            if (candidate.key == protectedKey && entries.size == 1) {
                break
            }
            iterator.remove()
            evictionCount++
            retireBitmap(candidate.value.bitmap)
        }
    }

    private fun retireBitmap(bitmap: Bitmap) {
        val refs = refCounts[bitmap] ?: 0
        if (refs <= 0) {
            refCounts.remove(bitmap)
            pendingRecycle.remove(bitmap)
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        } else {
            pendingRecycle.add(bitmap)
        }
    }

    companion object {
        fun computeAdaptiveBudget(maxMemoryBytes: Long, isLowRamDevice: Boolean): Pair<Int, Long> {
            return if (isLowRamDevice || maxMemoryBytes <= 128L * 1024L * 1024L) {
                3 to (12L * 1024L * 1024L)
            } else {
                6 to (32L * 1024L * 1024L)
            }
        }
    }
}

/**
 * Coordinates render request tokens per page and tracks reader lifecycle closure
 * so stale/in-flight renders cannot overwrite current pages or survive navigation exit.
 */
class ReaderRenderGate {
    private val closed = AtomicBoolean(false)
    private val sequence = AtomicLong(0L)
    private val latestPageToken = HashMap<Int, Long>()

    @Synchronized
    fun beginRender(pageIndex: Int): Long {
        if (closed.get()) return -1L
        val token = sequence.incrementAndGet()
        latestPageToken[pageIndex] = token
        return token
    }

    @Synchronized
    fun isCurrent(pageIndex: Int, token: Long): Boolean {
        if (closed.get() || token <= 0L) return false
        return latestPageToken[pageIndex] == token
    }

    @Synchronized
    fun cancelPage(pageIndex: Int) {
        latestPageToken.remove(pageIndex)
    }

    @Synchronized
    fun close() {
        closed.set(true)
        latestPageToken.clear()
    }

    fun isClosed(): Boolean = closed.get()
}

/**
 * Pure zoom and pan state calculator for continuous PDF reading.
 */
object ReaderZoomCalculator {
    const val MIN_SCALE = 1f
    const val MAX_SCALE = 5f
    const val DOUBLE_TAP_SCALE = 2.5f
    private const val SNAP_EPSILON = 1.02f

    fun isZoomed(scale: Float): Boolean = scale > SNAP_EPSILON

    fun isNativeScrollEnabled(scale: Float, activePointerCount: Int = 1): Boolean {
        return !isZoomed(scale) && activePointerCount <= 1
    }

    fun applyGesture(
        currentScale: Float,
        currentOffsetX: Float,
        currentOffsetY: Float,
        zoomChange: Float,
        panX: Float,
        panY: Float,
        viewportWidth: Float,
        viewportHeight: Float,
        focalX: Float = viewportWidth * .5f,
        focalY: Float = viewportHeight * .5f
    ): ZoomTransformResult {
        val rawScale = (currentScale * zoomChange).coerceIn(MIN_SCALE, MAX_SCALE)
        val effectiveScale = if (rawScale <= SNAP_EPSILON && zoomChange <= 1f) MIN_SCALE else rawScale

        if (effectiveScale == MIN_SCALE) {
            return ZoomTransformResult(
                scale = MIN_SCALE,
                offsetX = 0f,
                offsetY = 0f,
                verticalScrollDelta = if (abs(zoomChange - 1f) < 0.001f) -panY else 0f,
                horizontalScrollDelta = if (abs(zoomChange - 1f) < 0.001f) -panX else 0f
            )
        }

        val maxOffsetX = ((viewportWidth * effectiveScale) - viewportWidth).coerceAtLeast(0f) / 2f
        val maxOffsetY = ((viewportHeight * effectiveScale) - viewportHeight).coerceAtLeast(0f) / 2f

        // Keep the content beneath the previous pinch centroid under the moving fingers.
        val ratio = effectiveScale / currentScale
        val unclampedX = currentOffsetX * ratio + panX + (1f - ratio) * (focalX - viewportWidth * .5f)
        val unclampedY = currentOffsetY * ratio + panY + (1f - ratio) * (focalY - viewportHeight * .5f)
        val clampedX = unclampedX.coerceIn(-maxOffsetX, maxOffsetX)
        val clampedY = unclampedY.coerceIn(-maxOffsetY, maxOffsetY)

        // Only movement left over at the canvas edge belongs to the underlying list.
        // List coordinates are unscaled. The caller selects the axis and reading direction.
        fun scrollDelta(overflow: Float) = if (abs(overflow) > 0.5f) -overflow / effectiveScale else 0f

        return ZoomTransformResult(
            scale = effectiveScale,
            offsetX = clampedX,
            offsetY = clampedY,
            verticalScrollDelta = scrollDelta(unclampedY - clampedY),
            horizontalScrollDelta = scrollDelta(unclampedX - clampedX)
        )
    }

    fun toggleDoubleTapZoom(
        currentScale: Float,
        tapX: Float,
        tapY: Float,
        viewportWidth: Float,
        viewportHeight: Float
    ): ZoomTransformResult {
        if (isZoomed(currentScale)) {
            return ZoomTransformResult(scale = MIN_SCALE, offsetX = 0f, offsetY = 0f)
        }
        val targetScale = DOUBLE_TAP_SCALE
        val centerX = viewportWidth / 2f
        val centerY = viewportHeight / 2f
        val desiredOffsetX = (centerX - tapX) * (targetScale - 1f)
        val desiredOffsetY = (centerY - tapY) * (targetScale - 1f)
        val maxOffsetX = ((viewportWidth * targetScale) - viewportWidth).coerceAtLeast(0f) / 2f
        val maxOffsetY = ((viewportHeight * targetScale) - viewportHeight).coerceAtLeast(0f) / 2f
        return ZoomTransformResult(
            scale = targetScale,
            offsetX = desiredOffsetX.coerceIn(-maxOffsetX, maxOffsetX),
            offsetY = desiredOffsetY.coerceIn(-maxOffsetY, maxOffsetY)
        )
    }
}
