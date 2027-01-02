package com.pdfchemy.app.security

import android.graphics.Matrix

/** Only a validated rotated crop crosses the boundary. Never accept a caller-provided matrix. */
data class DisplayCrop(
    val cropLeft: Float, val cropBottom: Float, val width: Float, val height: Float, val rotation: Int
) {
    init {
        require(cropLeft in -1e7f..1e7f && cropBottom in -1e7f..1e7f)
        require(width in 1f..1e7f && height in 1f..1e7f)
        require(rotation in 0..270 && rotation % 90 == 0)
    }

    fun wire() = floatArrayOf(cropLeft, cropBottom, width, height, rotation.toFloat())

    companion object {
        fun parse(values: FloatArray): DisplayCrop {
            require(values.size == 5 && values[4] == values[4].toInt().toFloat())
            return DisplayCrop(values[0], values[1], values[2], values[3], values[4].toInt())
        }
    }

    fun checkSize(widthPt: Int, heightPt: Int) {
        require(widthPt > 0 && heightPt > 0 &&
            kotlin.math.abs(widthPt - width) <= 1f && kotlin.math.abs(heightPt - height) <= 1f) {
            "Cannot align image with the displayed PDF page"
        }
    }

    fun correct(transform: Matrix, widthPt: Int, heightPt: Int) {
        checkSize(widthPt, heightPt)
        val l = cropLeft
        val b = cropBottom
        val w = width
        val h = height
        // Legacy input is (pdfX, reportedHeight - pdfY). Convert it to the
        // displayed crop, then apply the caller's scale and viewport translation.
        val y = heightPt - b
        val correction = Matrix().apply {
            setValues(when (rotation) {
                90 -> floatArrayOf(0f, -1f, y, 1f, 0f, -l, 0f, 0f, 1f)
                180 -> floatArrayOf(-1f, 0f, l + w, 0f, -1f, y, 0f, 0f, 1f)
                270 -> floatArrayOf(0f, 1f, w - y, -1f, 0f, l + h, 0f, 0f, 1f)
                else -> floatArrayOf(1f, 0f, -l, 0f, 1f, h - y, 0f, 0f, 1f)
            })
            postScale(widthPt / w, heightPt / h)
        }
        check(transform.preConcat(correction))
        val values = FloatArray(9)
        transform.getValues(values)
        require(values.all { it.isFinite() }) { "Invalid display transform" }
    }
}
