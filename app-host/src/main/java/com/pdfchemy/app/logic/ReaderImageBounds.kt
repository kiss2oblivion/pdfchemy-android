package com.pdfchemy.app.logic

import com.pdfchemy.app.security.ReaderRegion
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Page rectangle in the list's untransformed coordinates, including scroll and Fit Page margins. */
internal data class ReaderPagePlacement(
    val page: Int,
    val width: Int,
    val height: Int,
    val image: ReaderImageBounds
) {
    fun resizeFrom(old: ReaderPagePlacement, scale: Float, x: Float, y: Float): ZoomTransformResult? {
        // Rotation can resize the window and the fitted image in separate measures.
        // An origin-only change is normal list scrolling and must not move the zoom.
        val unchanged = width == old.width && height == old.height &&
            image.width == old.image.width && image.height == old.image.height
        if (page != old.page || unchanged ||
            !ReaderZoomCalculator.isZoomed(scale) || minOf(width, height, old.width, old.height) <= 0 ||
            minOf(image.width, image.height, old.image.width, old.image.height) <= 0f) return null

        // Solve for the fixed point of the old scale + translation, then locate the same
        // point on the resized page. In the gutter, preserve the relative viewport position.
        fun axis(offset: Float, before: Int, after: Int, start: Float, size: Float, newStart: Float, newSize: Float): Float {
            val anchor = before * .5f - offset / (scale - 1f)
            val fraction = (anchor - start) / size
            val mapped = if (fraction in 0f..1f) newStart + fraction * newSize else anchor * after / before
            return (after * .5f - mapped.coerceIn(0f, after.toFloat())) * (scale - 1f)
        }
        return ZoomTransformResult(
            scale,
            axis(x, old.width, width, old.image.x, old.image.width, image.x, image.width),
            axis(y, old.height, height, old.image.y, old.image.height, image.y, image.height)
        )
    }
}

/** Extents in image-local preview pixels, accounting for letterboxing in Fit Page. */
internal data class ReaderImageBounds(val x: Float, val y: Float, val width: Float, val height: Float) {
    fun tiles(left: Float, top: Float, right: Float, bottom: Float, zoom: Float, maxPixels: Long): List<ReaderRegion> {
        if (!ReaderZoomCalculator.isZoomed(zoom) || maxPixels <= 0L || width <= 0 || height <= 0) return emptyList()
        val x0 = (left - x).coerceIn(0f, width)
        val y0 = (top - y).coerceIn(0f, height)
        val x1 = (right - x).coerceIn(0f, width)
        val y1 = (bottom - y).coerceIn(0f, height)
        if (x1 <= x0 || y1 <= y0) return emptyList()
        val fit = sqrt(maxPixels.toDouble() / (x1 - x0) / (y1 - y0)).toFloat()
        val scale = min(zoom, min(fit * .995f, 65536f / maxOf(width, height)))
        if (!scale.isFinite() || scale <= 1f) return emptyList()
        val fullW = (width * scale).roundToInt().coerceIn(1, 65536)
        val fullH = (height * scale).roundToInt().coerceIn(1, 65536)
        val l = floor(x0 * fullW / width).toInt().coerceIn(0, fullW)
        val t = floor(y0 * fullH / height).toInt().coerceIn(0, fullH)
        val r = ceil(x1 * fullW / width).toInt().coerceIn(l, fullW)
        val b = ceil(y1 * fullH / height).toInt().coerceIn(t, fullH)
        if ((r - l).toLong() * (b - t) > maxPixels) return emptyList()
        val regions = mutableListOf<ReaderRegion>()
        for (row in t until b step 960) {
            for (col in l until r step 960) {
                if (regions.size == 8) return emptyList()
                regions.add(ReaderRegion(fullW, fullH, col, row, min(r - col, 960), min(b - row, 960)))
            }
        }
        return regions.sortedBy {
            val dx = (it.x * 2 + it.width - (l + r)).toLong()
            val dy = (it.y * 2 + it.height - (t + b)).toLong()
            dx * dx + dy * dy
        }
    }
}
