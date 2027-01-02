package com.pdfchemy.app.jail.engines

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import com.pdfchemy.app.jail.JailMemory
import com.pdfchemy.app.jail.JailScratch
import com.pdfchemy.app.jail.boundedFileOutput
import com.pdfchemy.app.jail.capabilityInput
import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import java.io.ByteArrayOutputStream
import java.util.IdentityHashMap
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import kotlin.math.ceil
import kotlin.math.hypot
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

object JailCompressionWorker {
    private class Demand(val image: PDImageXObject) {
        val uses = mutableListOf<Pair<PDResources, COSName>>()
        var width = 0.0
        var height = 0.0

        fun include(corners: FloatArray, userUnit: Double, resources: PDResources, name: COSName) {
            fun side(i: Int, j: Int) = userUnit * hypot(
                corners[i].toDouble() - corners[j], corners[i + 1].toDouble() - corners[j + 1]
            )
            // Full transformed axes matter even for a cropped occurrence.
            width = maxOf(width, side(0, 2))
            height = maxOf(height, side(0, 6))
            require(width.isFinite() && height.isFinite() && width > 0 && height > 0)
            uses.add(resources to name)
        }
    }

    /** Rewrap encoded samples without interpreting color spaces, predictors, alpha or bit depth. */
    private fun recompress(stream: COSStream, check: () -> Unit) {
        val filter = stream.getDictionaryObject(COSName.FILTER)
        if (filter != null && filter != COSName.FLATE_DECODE) return
        if (stream.length !in 256L..(8L * 1024 * 1024) || stream.containsKey(COSName.F)) return
        if (filter == null && stream.containsKey(COSName.DECODE_PARMS)) return
        val candidate = ByteArrayOutputStream()
        val compressor = Deflater(Deflater.BEST_COMPRESSION)
        val inflater = Inflater()
        try {
            val raw = stream.createRawInputStream()
            val samples = if (filter == null) raw else InflaterInputStream(raw, inflater)
            samples.use { input ->
                DeflaterOutputStream(candidate, compressor).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var processed = 0L
                    while (true) {
                        check()
                        val size = input.read(buffer)
                        if (size < 0) break
                        processed += size
                        if (processed > SecurityLimits.MAX_PARSER_MEMORY_BYTES || candidate.size() >= stream.length) return
                        output.write(buffer, 0, size)
                    }
                }
                // Leave truncated, concatenated and trailing data untouched.
                if (filter != null && (!inflater.finished() || inflater.bytesRead != stream.length)) return
            }
        } finally {
            inflater.end()
            compressor.end()
        }
        if (candidate.size() + 32 >= stream.length) return
        stream.createRawOutputStream().use { candidate.writeTo(it) }
        stream.setItem(COSName.FILTER, COSName.FLATE_DECODE)
    }

    private fun hasTransparency(bitmap: Bitmap, check: () -> Unit): Boolean {
        if (!bitmap.hasAlpha()) return false
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height) {
            if (y % 128 == 0) check()
            bitmap.getPixels(row, 0, row.size, 0, y, row.size, 1)
            if (row.any { it ushr 24 != 255 }) return true
        }
        return false
    }

    private fun cost(image: PDImageXObject): Long {
        val original = image.cosObject
        var size = original.length
        for (key in listOf(COSName.MASK, COSName.SMASK)) {
            val mask = original.getDictionaryObject(key) as? COSStream ?: continue
            size += mask.length
        }
        return size
    }

    private fun convert(
        document: PDDocument, demand: Demand, dpi: Double, quality: Float,
        grayscale: Boolean, lossless: Boolean, check: () -> Unit
    ) {
        val source = demand.image
        val stream = source.cosObject
        if (lossless && !grayscale) {
            recompress(stream, check)
            return
        }
        // Never reinterpret a stencil, profile, palette, key mask or embedded alpha
        // channel as opaque RGB. Such streams keep their original samples.
        val color = stream.getCOSName(COSName.COLORSPACE)
        if (source.isStencil || source.bitsPerComponent != 8 || stream.containsKey(COSName.DECODE) ||
            stream.containsKey(COSName.MASK) || stream.containsKey(COSName.getPDFName("SMaskInData")) ||
            stream.getDictionaryObject(COSName.FILTER) == COSName.JPX_DECODE ||
            color !in setOf(COSName.DEVICERGB, COSName.DEVICEGRAY)) {
            require(!grayscale) { "Grayscale conversion cannot safely represent this image or its mask" }
            recompress(stream, check)
            return
        }
        val mask = stream.getDictionaryObject(COSName.SMASK)
        if (mask != null) {
            if (!grayscale) {
                // A soft mask can be shared or have different resolution and matte semantics.
                // Keep both streams intact instead of flattening them into an RGB bitmap.
                recompress(stream, check)
                return
            }
            require(mask is COSStream && !mask.containsKey(COSName.getPDFName("Matte")) &&
                mask.getCOSName(COSName.COLORSPACE) == COSName.DEVICEGRAY &&
                mask.getInt(COSName.BITS_PER_COMPONENT) == 8 &&
                mask.getInt(COSName.WIDTH) == source.width && mask.getInt(COSName.HEIGHT) == source.height) {
                "Grayscale conversion cannot safely represent this soft mask"
            }
        }
        val ratio = if (lossless || mask != null) 1.0 else maxOf(
            demand.width * dpi / 72.0 / source.width,
            demand.height * dpi / 72.0 / source.height
        ).coerceAtMost(1.0)
        val width = ceil(source.width * ratio).toInt().coerceIn(1, source.width)
        val height = ceil(source.height * ratio).toInt().coerceIn(1, source.height)
        if (!grayscale && width == source.width && height == source.height &&
            stream.getDictionaryObject(COSName.FILTER) == COSName.DCT_DECODE) return
        val bitmap = SafePdfImage.decode(source)
        var scaled: Bitmap? = null
        var gray: Bitmap? = null
        try {
            check()
            val resized = if (width < bitmap.width || height < bitmap.height) {
                bitmap.scale(width, height).also { scaled = it }
            } else bitmap
            val pixels = if (grayscale) {
                createBitmap(width, height).also {
                    gray = it
                    Canvas(it).drawBitmap(resized, 0f, 0f, Paint().apply {
                        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                    })
                }
            } else resized
            check()
            val preserveAlpha = stream.containsKey(COSName.SMASK) || hasTransparency(pixels, check)
            val candidate = if (lossless || preserveAlpha) LosslessFactory.createFromImage(document, pixels)
                else JPEGFactory.createFromImage(document, pixels, quality, dpi.toInt())
            if (grayscale || cost(candidate) < cost(source)) {
                if (mask != null) candidate.cosObject.setItem(COSName.SMASK, mask)
                if (stream.containsKey(COSName.INTERPOLATE)) candidate.cosObject.setBoolean(COSName.INTERPOLATE, source.interpolate)
                for ((resources, name) in demand.uses) resources.put(name, candidate)
            }
        } finally {
            gray?.recycle()
            if (scaled !== bitmap) scaled?.recycle()
            bitmap.recycle()
        }
    }

    suspend fun compress(source: ParcelFileDescriptor, target: ParcelFileDescriptor, params: JSONObject): String {
        val dpi = params.optDouble("targetDpi", 150.0)
        val quality = params.optDouble("quality", 0.5).toFloat()
        require(dpi.isFinite() && dpi in 36.0..300.0 && quality.isFinite() && quality in 0f..1f)
        val job = currentCoroutineContext()
        val check = { job.ensureActive() }
        return capabilityInput(source.fileDescriptor).use { input ->
            PDDocument.load(input, JailMemory.settings()).use { document ->
                require(document.numberOfPages in 1..SecurityLimits.MAX_PAGE_COUNT)
                val signed = PdfFlattenEngineWorker.fields(document).signed
                val demands = IdentityHashMap<COSStream, Demand>()
                VisibleRegions(source, check).use { regions ->
                    val collector = VisiblePageCollector(regions, check)
                    for ((index, page) in document.pages.withIndex()) {
                        val userUnit = com.tom_roush.pdfbox.pdmodel.PDPageTree
                            .getInheritableAttribute(page.cosObject, COSName.USER_UNIT)
                        val unit = if (userUnit == null) 1.0 else (userUnit as com.tom_roush.pdfbox.cos.COSNumber).doubleValue()
                        require(unit.isFinite() && unit > 0 && unit <= 75_000.0)
                        collector.visit(index, page, PaintedImageVisitor { resources, name, image, corners ->
                            demands.getOrPut(image.cosObject) { Demand(image) }.include(corners, unit, resources, name)
                        })
                    }
                }
                for (demand in demands.values) {
                    check()
                    convert(document, demand, dpi, quality, params.optBoolean("useGrayscale"),
                        params.optBoolean("useLossless"), check)
                }
                check()
                if (params.optBoolean("stripMetadata")) PdfPrivacyCleanup.saveWithoutMetadata(document, target)
                else boundedFileOutput(target.fileDescriptor).use { document.save(it) }
                JSONObject().put("size", JailScratch.outputSize(target.fileDescriptor))
                    .put("imagesProcessed", demands.size).put("hasSignatures", signed).toString()
            }
        }
    }
}
