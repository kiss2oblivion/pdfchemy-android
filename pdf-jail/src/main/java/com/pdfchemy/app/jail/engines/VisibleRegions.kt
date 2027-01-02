package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.security.SecurityLimits
import java.io.Closeable

/** A displayed image instance, separate from the media part used to encode it. */
internal class ImageOccurrence(
    val page: Int,
    val invocation: Int,
    val corners: FloatArray,
    val clip: Path,
    val bounds: RectF,
    val geometry: OfficePageGeometry,
    val sampleWidth: Int,
    val sampleHeight: Int,
    val fullRectangle: Boolean
)

/**
 * Never return pixels from an XObject decoder. The final display accounts for
 * later paints, transparency, masks and clipping. A region can include another
 * visible mark, but it cannot restore pixels underneath an opaque cover.
 */
internal class VisibleRegions(
    private val source: ParcelFileDescriptor,
    private val checkActive: () -> Unit
) : Closeable {
    private var renderer: PdfRenderer? = null
    private var renderedPixels = 0L

    fun <T> read(image: ImageOccurrence, block: (Bitmap) -> T): T {
        checkActive()
        val document = renderer ?: PdfOcrEngineWorker.openRenderer(source).also { renderer = it }
        val box = image.bounds
        val (w, h) = if (image.fullRectangle) {
            SecurityLimits.safeRenderSize(image.sampleWidth.toDouble(), image.sampleHeight.toDouble(),
                maxOf(1.0, 128.0 / maxOf(image.sampleWidth, image.sampleHeight)))
        } else {
            SecurityLimits.safeRenderSize(box.width().toDouble(), box.height().toDouble())
        }
        SecurityLimits.requirePixels(w, h)
        renderedPixels += w.toLong() * h
        require(renderedPixels <= 128L * 1024 * 1024) { "Image region rendering limit exceeded" }
        val pixels = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            pixels.eraseColor(Color.WHITE)
            document.openPage(image.page).use { page ->
                val sx = w / box.width()
                val sy = h / box.height()
                val transform = Matrix().apply {
                    setValues(floatArrayOf(
                        sx * image.geometry.width / page.width, 0f, -sx * box.left,
                        0f, sy * image.geometry.height / page.height, -sy * box.top,
                        0f, 0f, 1f
                    ).also { values -> require(values.all { it.isFinite() }) })
                }
                val size = image.geometry
                val whole = box.left == 0f && box.top == 0f && box.right == size.width && box.bottom == size.height
                if (whole) PageDisplayTransform.crop(size).checkSize(page.width, page.height)
                else PageDisplayTransform.correct(transform, size, page)
                page.render(pixels, null, if (whole) null else transform, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            }
            checkActive()
            if (image.fullRectangle) return block(pixels)
            val clipped = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            try {
                val mask = Path()
                val transform = Matrix().apply {
                    setRectToRect(box, RectF(0f, 0f, w.toFloat(), h.toFloat()), Matrix.ScaleToFit.FILL)
                }
                image.clip.transform(transform, mask)
                val target = Canvas(clipped)
                require(target.clipPath(mask)) { "Empty image region" }
                target.drawBitmap(pixels, 0f, 0f, null)
                return block(clipped)
            } finally { clipped.recycle() }
        } finally { pixels.recycle() }
    }

    override fun close() {
        renderer?.close()
        renderer = null
    }
}
