package com.pdfchemy.app.ui

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.ceil
import kotlin.math.floor

/** Bounded, normalized crop margins and clockwise quarter-turns for decoded scan pages. */
object ScanPageEditor {
    data class CropMargins(
        val left: Float = 0f,
        val top: Float = 0f,
        val right: Float = 0f,
        val bottom: Float = 0f
    ) {
        val isIdentity: Boolean get() = left == 0f && top == 0f && right == 0f && bottom == 0f
    }

    /** Keep slider previews small. Only Apply transforms the full resolution page. */
    fun preview(source: Bitmap, margins: CropMargins, clockwiseDegrees: Int): Bitmap {
        require(!source.isRecycled)
        val scale = minOf(1f, 768f / maxOf(source.width, source.height))
        val small = if (scale == 1f) source else Bitmap.createScaledBitmap(
            source, (source.width * scale).toInt().coerceAtLeast(1),
            (source.height * scale).toInt().coerceAtLeast(1), true
        )
        var shown: Bitmap? = null
        try {
            return transform(small, margins, clockwiseDegrees).also { shown = it }
        } finally {
            if (small !== source && small !== shown) small.recycle()
        }
    }

    fun transform(source: Bitmap, margins: CropMargins, clockwiseDegrees: Int = 0): Bitmap {
        require(!source.isRecycled) { "Cannot edit a recycled scan page" }
        val values = listOf(margins.left, margins.top, margins.right, margins.bottom)
        require(values.all { it.isFinite() && it in 0f..0.4f }) { "Crop margins must be between 0% and 40%" }
        require(margins.left + margins.right < 1f && margins.top + margins.bottom < 1f) {
            "Crop margins must leave a visible page"
        }
        require(clockwiseDegrees % 90 == 0) { "Only quarter-turn rotation is supported" }

        val left = floor(source.width * margins.left).toInt().coerceIn(0, source.width - 1)
        val top = floor(source.height * margins.top).toInt().coerceIn(0, source.height - 1)
        val right = ceil(source.width * (1f - margins.right)).toInt().coerceIn(left + 1, source.width)
        val bottom = ceil(source.height * (1f - margins.bottom)).toInt().coerceIn(top + 1, source.height)
        val cropped = if (left == 0 && top == 0 && right == source.width && bottom == source.height) {
            source
        } else {
            Bitmap.createBitmap(source, left, top, right - left, bottom - top)
        }
        val turns = ((clockwiseDegrees % 360) + 360) % 360
        if (turns == 0) return cropped
        return try {
            Bitmap.createBitmap(cropped, 0, 0, cropped.width, cropped.height, Matrix().apply { postRotate(turns.toFloat()) }, true)
        } finally {
            if (cropped !== source) cropped.recycle()
        }
    }
}
