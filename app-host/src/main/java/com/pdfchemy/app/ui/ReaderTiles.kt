package com.pdfchemy.app.ui

import android.graphics.Bitmap
import androidx.compose.runtime.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import com.pdfchemy.app.logic.BoundedPageBitmapCache
import com.pdfchemy.app.logic.ReaderImageBounds
import com.pdfchemy.app.logic.ReaderPageKey
import com.pdfchemy.app.sandbox.ReaderSession
import com.pdfchemy.app.security.ReaderRegion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal data class ReaderZoomView(val zoom: Float, val dx: Float, val dy: Float, val panning: Boolean = false)
internal data class ReaderTile(val region: ReaderRegion, val bitmap: Bitmap)
private class TileFrame(private val cache: BoundedPageBitmapCache) {
    val tiles = mutableStateListOf<ReaderTile>()

    fun releaseOutside(regions: List<ReaderRegion>) {
        for (i in tiles.indices.reversed()) {
            if (tiles[i].region !in regions) cache.release(tiles.removeAt(i).bitmap)
        }
    }

    fun reserve(bytes: Long, regions: List<ReaderRegion>): BoundedPageBitmapCache.FrameReservation {
        // Keep the overlap until its replacement arrives when the existing budget
        // has room. Otherwise give the old tiles back before the normal reservation.
        val slot = try { cache.reserveFrame(bytes) } catch (_: IllegalStateException) { null }
        if (slot != null && slot.bytes >= bytes) return slot
        slot?.close()
        releaseOutside(regions)
        return cache.reserveFrame(bytes)
    }
}

internal fun LayoutCoordinates.visibleLocalBounds(): Rect? {
    if (!isAttached) return null
    val clip = boundsInWindow()
    if (clip.isEmpty) return null
    val a = windowToLocal(clip.topLeft)
    val b = windowToLocal(clip.bottomRight)
    if (!a.x.isFinite() || !a.y.isFinite() || !b.x.isFinite() || !b.y.isFinite()) return null
    return Rect(a, b)
}

/** Translation cancels pending renders. Completed tiles remain valid in page coordinates
 * at the same scale until the settled viewport replaces them. */
@Composable
internal fun readerTiles(
    session: ReaderSession,
    key: ReaderPageKey,
    cache: BoundedPageBitmapCache,
    view: ReaderZoomView?,
    image: ReaderImageBounds?,
    visible: Rect?,
    inverted: Boolean
): List<ReaderTile> {
    if (view == null || visible == null || image == null) return emptyList()
    val frame = remember(session, key, cache, view.zoom, image, inverted) { TileFrame(cache) }
    DisposableEffect(frame) {
        onDispose { frame.tiles.forEach { cache.release(it.bitmap) } }
    }
    LaunchedEffect(frame, view, visible) {
        if (view.panning) return@LaunchedEffect
        delay(130)
        val regions = image.tiles(visible.left, visible.top, visible.right, visible.bottom, view.zoom, cache.tilePixels)
        for (region in regions) {
            currentCoroutineContext().ensureActive()
            if (frame.tiles.any { it.region == region }) continue
            val tileKey = key.copy(region = region, inverted = inverted)
            var held: Bitmap? = null
            try {
                held = cache.acquire(tileKey) ?: frame.reserve(region.width.toLong() * region.height * 4, regions).use { slot ->
                    if (slot.bytes < region.width.toLong() * region.height * 4) return@LaunchedEffect
                    val bitmap = session.render(key.pageIndex, key.targetWidth, budgetBytes = slot.bytes,
                        region = region) ?: return@LaunchedEffect
                    try {
                        currentCoroutineContext().ensureActive()
                        slot.publish(tileKey, bitmap)
                    } catch (failure: Throwable) {
                        bitmap.recycle()
                        throw failure
                    }
                }
                currentCoroutineContext().ensureActive()
                frame.releaseOutside(regions)
                frame.tiles.add(ReaderTile(region, requireNotNull(held)))
                held = null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // A failed high-resolution request leaves the validated preview in place.
                return@LaunchedEffect
            } finally { cache.release(held) }
        }
        frame.releaseOutside(regions)
    }
    return frame.tiles
}

internal fun DrawScope.drawReaderTiles(tiles: List<ReaderTile>, image: ReaderImageBounds, filter: ColorFilter?) {
    for ((region, bitmap) in tiles) {
        if (bitmap.isRecycled) continue
        val sx = image.width / region.fullWidth
        val sy = image.height / region.fullHeight
        withTransform({
            translate(image.x + region.x * sx, image.y + region.y * sy)
            scale(sx, sy, Offset.Zero)
        }) {
            drawImage(bitmap.asImageBitmap(), colorFilter = filter)
        }
    }
}
