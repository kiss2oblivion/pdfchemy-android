package com.pdfchemy.app.ui

import android.graphics.Bitmap
import com.pdfchemy.app.logic.BoundedPageBitmapCache
import com.pdfchemy.app.logic.ReaderImageBounds
import com.pdfchemy.app.logic.ReaderPagePlacement
import com.pdfchemy.app.logic.ReaderPageKey
import com.pdfchemy.app.security.ReaderRegion
import com.pdfchemy.app.logic.ReaderRenderGate
import com.pdfchemy.app.logic.ReaderZoomCalculator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReaderViewportAndCacheTest {
    @Test
    fun rotationTracksPinchPointAcrossLetterboxingAndScroll() {
        val portrait = ReaderPagePlacement(2, 720, 1280, ReaderImageBounds(0f, -24f, 720f, 720f))
        val landscape = ReaderPagePlacement(2, 1280, 720, ReaderImageBounds(345f, 0f, 590f, 590f))
        val rotated = requireNotNull(landscape.resizeFrom(portrait, 5f, 288f, 832f))
        assertEquals(236f, rotated.offsetX, .01f)
        assertEquals(-54.6667f, rotated.offsetY, .01f)
        val interim = portrait.copy(image = ReaderImageBounds(65f, -24f, 590f, 590f))
        val first = requireNotNull(interim.resizeFrom(portrait, 5f, 288f, 832f))
        val result = requireNotNull(landscape.resizeFrom(interim, 5f, first.offsetX, first.offsetY))
        assertEquals(rotated.offsetX, result.offsetX, .01f)
        assertEquals(rotated.offsetY, result.offsetY, .01f)
        val scroll = interim.copy(image = interim.image.copy(y = -50f))
        assertNull(scroll.resizeFrom(interim, 5f, first.offsetX, first.offsetY))
        val restored = requireNotNull(portrait.resizeFrom(landscape, 5f, rotated.offsetX, rotated.offsetY))
        assertEquals(288f, restored.offsetX, .01f)
        assertEquals(832f, restored.offsetY, .01f)
        assertNull(landscape.copy(page = 3).resizeFrom(portrait, 5f, 288f, 832f))
        assertNull(landscape.copy(height = 0).resizeFrom(portrait, 5f, 288f, 832f))
        assertNull(landscape.resizeFrom(portrait, 1f, 0f, 0f))
        assertNull(portrait.resizeFrom(portrait, 5f, 288f, 832f))
    }

    @Test
    fun resizeClampsOffscreenAnchorAndScalesGutterPosition() {
        val old = ReaderPagePlacement(1, 600, 800, ReaderImageBounds(100f, 0f, 400f, 800f))
        val new = ReaderPagePlacement(1, 800, 600, ReaderImageBounds(0f, -500f, 800f, 1600f))
        val result = requireNotNull(new.resizeFrom(old, 2f, 270f, 300f))
        assertEquals(360f, result.offsetX, .01f)
        assertEquals(300f, result.offsetY, .01f)
    }

    @Test
    fun pinchMaintainsPagePointUnderMovingCentroid() {
        val zoom = ReaderZoomCalculator.applyGesture(2f, 50f, -70f, 2.5f, 12f, -10f,
            1000f, 1600f, focalX = 250f, focalY = 500f)
        // Page coordinates at the old centroid, relative to the viewport centre.
        assertEquals(262f, 500f + zoom.offsetX + (250f - 500f - 50f) / 2f * zoom.scale, .01f)
        assertEquals(490f, 800f + zoom.offsetY + (500f - 800f + 70f) / 2f * zoom.scale, .01f)
        assertEquals(0f, zoom.verticalScrollDelta, 0f)
    }

    @Test
    fun tilesClipLetterboxingAndRespectTheViewportBudget() {
        val portrait = ReaderImageBounds(100f, 0f, 600f, 1200f)
        assertTrue(portrait.tiles(0f, 0f, 95f, 200f, 5f, 1_000_000L).isEmpty())
        assertTrue(portrait.tiles(0f, 0f, 800f, 1200f, 1f, 1_000_000L).isEmpty())
        val tiles = portrait.tiles(50f, 150f, 400f, 450f, 5f, 3_000_000L)
        assertEquals(4, tiles.size)
        assertEquals(1500 * 1500, tiles.sumOf { it.width * it.height })
        assertTrue(tiles.all { it.fullWidth == 3000 && it.fullHeight == 6000 &&
            it.x in 0..1500 - it.width && it.y in 750..2250 - it.height && ReaderRegion.parse(it.wire()) == it })
        val low = portrait.tiles(50f, 150f, 400f, 450f, 5f, 400_000L)
        assertTrue(low.isNotEmpty())
        assertTrue(low.sumOf { it.width * it.height } <= 400_000)
        val key = ReaderPageKey("staged", 0, 800, true, tiles.first())
        assertFalse(key == key.copy(inverted = true))
        assertFalse(key == key.copy(region = tiles.last()))
        assertFalse(key == key.copy(uriString = "replacement"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ReaderRegion.parse(intArrayOf(800, 1200, Int.MAX_VALUE, 0, 4, 4))
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            ReaderRegion.parse(intArrayOf(800, 1200, 0, 0, 800, 1200))
        }
    }


    @Test
    fun boundedCacheReusesBitmapsOnScrollBackWithoutRecycling() {
        val cache = BoundedPageBitmapCache(maxEntries = 4, maxBytes = 16L * 1024L * 1024L)
        val key0 = ReaderPageKey("file:///staged/doc.pdf", pageIndex = 0, targetWidth = 1080)
        val key1 = ReaderPageKey("file:///staged/doc.pdf", pageIndex = 1, targetWidth = 1080)

        val bmp0 = Bitmap.createBitmap(100, 140, Bitmap.Config.ARGB_8888)
        val bmp1 = Bitmap.createBitmap(100, 140, Bitmap.Config.ARGB_8888)

        cache.putAndAcquire(key0, bmp0)
        cache.putAndAcquire(key1, bmp1)
        assertEquals(2, cache.cachedEntryCount())
        assertEquals(1, cache.activeReferenceCount(bmp0))

        // Simulate page 0 scrolling off-screen
        cache.release(bmp0)
        assertEquals(0, cache.activeReferenceCount(bmp0))
        assertFalse("Bitmap within LRU budget must not be recycled when scrolling slightly off-screen", bmp0.isRecycled)

        // Simulate scrolling back to page 0
        val reacquired = cache.acquire(key0)
        assertSame(bmp0, reacquired)
        assertEquals(1, cache.hitCount)
        assertEquals(1, cache.activeReferenceCount(bmp0))
    }

    @Test
    fun boundedCacheEvictsLruAndDefersRecyclingUntilActiveReferenceReleased() {
        val cache = BoundedPageBitmapCache(maxEntries = 2, maxBytes = 16L * 1024L * 1024L)
        val key0 = ReaderPageKey("file:///staged/doc.pdf", pageIndex = 0, targetWidth = 1080)
        val key1 = ReaderPageKey("file:///staged/doc.pdf", pageIndex = 1, targetWidth = 1080)
        val key2 = ReaderPageKey("file:///staged/doc.pdf", pageIndex = 2, targetWidth = 1080)

        val bmp0 = Bitmap.createBitmap(100, 140, Bitmap.Config.ARGB_8888)
        val bmp1 = Bitmap.createBitmap(100, 140, Bitmap.Config.ARGB_8888)
        val bmp2 = Bitmap.createBitmap(100, 140, Bitmap.Config.ARGB_8888)

        // Page 0 stays actively referenced; page 1 is released before page 2 arrives
        cache.putAndAcquire(key0, bmp0)
        cache.putAndAcquire(key1, bmp1)
        cache.release(bmp1)

        // Inserting page 2 exceeds maxEntries=2; key0 is oldest in LRU order
        cache.putAndAcquire(key2, bmp2)
        assertEquals(2, cache.cachedEntryCount())
        assertEquals(1, cache.evictionCount)

        // Because bmp0 still had activeReferenceCount == 1, it must NOT be recycled until released
        assertFalse("Evicted bitmap must not be recycled while still bound to an active Composable", bmp0.isRecycled)
        cache.release(bmp0)
        assertTrue("Evicted bitmap must be recycled immediately once its active reference is released", bmp0.isRecycled)

        // Clearing cache recycles unreferenced bmp1 and marks referenced bmp2 for recycle on release
        cache.clear()
        assertTrue(bmp1.isRecycled)
        assertFalse(bmp2.isRecycled)
        cache.release(bmp2)
        assertTrue(bmp2.isRecycled)
    }

    @Test
    fun horizontalZoomScrollUsesOnlyMovementBeyondTheEdgeInListPixels() {
        fun pan(x: Float, dx: Float) = ReaderZoomCalculator.applyGesture(
            currentScale = 2.5f, currentOffsetX = x, currentOffsetY = 0f,
            zoomChange = 1f, panX = dx, panY = 0f, viewportWidth = 1000f, viewportHeight = 1600f
        )
        assertEquals(0f, pan(0f, -300f).horizontalScrollDelta, 0f)
        val forward = pan(-700f, -150f)
        assertEquals(-750f, forward.offsetX, 0f)
        assertEquals(40f, forward.horizontalScrollDelta, .001f)
        assertEquals(0f, forward.verticalScrollDelta, 0f)
        assertEquals(-40f, pan(750f, 100f).horizontalScrollDelta, .001f)
        assertEquals(0f, pan(750f, -100f).horizontalScrollDelta, 0f)
    }

    @Test
    fun activeRetiredAndReservedFramesRemainChargedUntilRelease() {
        val bitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        val bytes = bitmap.allocationByteCount.toLong()
        val cache = BoundedPageBitmapCache(2, bytes * 3)
        val key = ReaderPageKey("document", 0, 100)
        cache.reserveFrame(bytes).use { it.publish(key, bitmap) }
        cache.clear()
        assertEquals(bytes, cache.totalBytes())
        cache.reserveFrame(bytes).use {
            assertEquals(2 * bytes, cache.totalBytes())
            cache.reserveFrame(bytes).use {
                assertEquals(3 * bytes, cache.totalBytes())
                org.junit.Assert.assertThrows(IllegalStateException::class.java) { cache.reserveFrame(4) }
            }
        }
        assertEquals(bytes, cache.totalBytes())
        cache.release(bitmap)
        assertTrue(bitmap.isRecycled)
        assertEquals(0L, cache.totalBytes())
    }

    @Test
    fun renderGateRejectsStaleTokensAndCancelsOnReaderExit() {
        val gate = ReaderRenderGate()
        val firstToken = gate.beginRender(pageIndex = 3)
        assertTrue(gate.isCurrent(pageIndex = 3, token = firstToken))

        // Rapid re-request for page 3 supersedes firstToken
        val secondToken = gate.beginRender(pageIndex = 3)
        assertFalse(gate.isCurrent(pageIndex = 3, token = firstToken))
        assertTrue(gate.isCurrent(pageIndex = 3, token = secondToken))

        // Navigating away from Reader closes the gate
        gate.close()
        assertTrue(gate.isClosed())
        assertFalse(gate.isCurrent(pageIndex = 3, token = secondToken))
        assertEquals(-1L, gate.beginRender(pageIndex = 4))
    }

    @Test
    fun zoomCalculatorEnablesNativeInertialScrollAt1xAndClampsZoomPanAndOverflow() {
        assertTrue(ReaderZoomCalculator.isNativeScrollEnabled(scale = 1.0f, activePointerCount = 1))
        assertFalse(ReaderZoomCalculator.isNativeScrollEnabled(scale = 1.0f, activePointerCount = 2))
        assertFalse(ReaderZoomCalculator.isNativeScrollEnabled(scale = 2.0f, activePointerCount = 1))

        // Double-tap zooms in toward tap focal point, second double-tap resets to 1x
        val zoomedIn = ReaderZoomCalculator.toggleDoubleTapZoom(
            currentScale = 1f,
            tapX = 200f,
            tapY = 300f,
            viewportWidth = 1000f,
            viewportHeight = 1600f
        )
        assertEquals(ReaderZoomCalculator.DOUBLE_TAP_SCALE, zoomedIn.scale, 0.001f)
        assertTrue(zoomedIn.offsetX > 0f)
        assertTrue(zoomedIn.offsetY > 0f)

        val resetZoom = ReaderZoomCalculator.toggleDoubleTapZoom(
            currentScale = zoomedIn.scale,
            tapX = 200f,
            tapY = 300f,
            viewportWidth = 1000f,
            viewportHeight = 1600f
        )
        assertEquals(1f, resetZoom.scale, 0.001f)
        assertEquals(0f, resetZoom.offsetX, 0.001f)
        assertEquals(0f, resetZoom.offsetY, 0.001f)

        // Vertical pan overflow beyond zoomed viewport edge produces verticalScrollDelta for continuous page scrolling
        val panAtBoundary = ReaderZoomCalculator.applyGesture(
            currentScale = 2f,
            currentOffsetX = 0f,
            currentOffsetY = -800f, // already at bottom edge for 1600px viewport at 2x
            zoomChange = 1f,
            panX = 0f,
            panY = -120f, // dragging upward to scroll down to next page
            viewportWidth = 1000f,
            viewportHeight = 1600f
        )
        assertEquals(-800f, panAtBoundary.offsetY, 0.001f)
        assertEquals(60f, panAtBoundary.verticalScrollDelta, 0.001f)
    }
}
