package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import com.pdfchemy.app.security.DisplayCrop
import com.pdfchemy.app.jail.CapabilityIo
import com.pdfchemy.app.jail.JailScratch
import com.pdfchemy.app.jail.boundedFileOutput
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle

/** Older Android renderers can report rotated dimensions yet apply the caller's
 * matrix to uncropped, unrotated coordinates. Measure the actual renderer once
 * using a tiny synthetic file. Never infer the convention from a user's artwork. */
internal object PageDisplayTransform {
    private val rawCoordinates by lazy { probe() }

    fun needsCorrection(page: OfficePageGeometry): Boolean =
        (page.rotation != 0 || page.cropLeft != 0f || page.cropBottom != 0f) &&
            android.os.Build.VERSION.SDK_INT < 30 && rawCoordinates

    fun crop(size: OfficePageGeometry) =
        DisplayCrop(size.cropLeft, size.cropBottom, size.width, size.height, size.rotation)

    fun correct(transform: Matrix, size: OfficePageGeometry, page: PdfRenderer.Page) {
        val box = crop(size)
        if (needsCorrection(size)) box.correct(transform, page.width, page.height) else box.checkSize(page.width, page.height)
    }

    private fun probe(): Boolean {
        val scratch = JailScratch.createTempFile("display_", ".pdf")
        try {
            PDDocument(com.pdfchemy.app.jail.JailMemory.settings()).use { document ->
                val page = PDPage(PDRectangle(80f, 96f)).apply {
                    cropBox = PDRectangle(13f, 21f, 40f, 65f)
                    rotation = 90
                }
                document.addPage(page)
                PDPageContentStream(document, page).use { stream ->
                    stream.addRect(16f, 26f, 6f, 6f)
                    stream.fill()
                }
                boundedFileOutput(scratch).use { document.save(it) }
            }
            return CapabilityIo.fd(scratch).use { fd ->
                PdfOcrEngineWorker.openRenderer(fd).use { renderer ->
                    renderer.openPage(0).use { page ->
                        require(page.width == 65 && page.height == 40)
                        val pixels = Bitmap.createBitmap(130, 80, Bitmap.Config.ARGB_8888)
                        try {
                            pixels.eraseColor(Color.WHITE)
                            page.render(pixels, null, Matrix().apply { setScale(2f, 2f) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val displayed = Color.red(pixels.getPixel(16, 12)) < 32
                            val raw = Color.red(pixels.getPixel(38, 22)) < 32
                            require(displayed != raw) { "Cannot establish renderer crop and rotation" }
                            raw
                        } finally { pixels.recycle() }
                    }
                }
            }
        } finally { scratch.delete() }
    }
}
