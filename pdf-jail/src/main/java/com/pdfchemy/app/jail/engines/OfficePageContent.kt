package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageTree

/** Positions are relative to the displayed crop. Apply unit once, at the format boundary. */
internal data class OfficePageGeometry(
    val cropLeft: Float, val cropBottom: Float, val width: Float, val height: Float,
    val rotation: Int, val unit: Float
) {
    companion object {
        fun read(page: PDPage): OfficePageGeometry {
            val box = page.cropBox
            val rotation = Math.floorMod(page.rotation, 360)
            val rotated = rotation == 90 || rotation == 270
            val unit = when (val value = PDPageTree.getInheritableAttribute(page.cosObject, COSName.USER_UNIT)) {
                null -> 1f
                is COSNumber -> value.floatValue()
                else -> error("Invalid page unit")
            }
            require(rotation % 90 == 0 && unit.isFinite() && unit in 1f..75000f &&
                box.lowerLeftX.isFinite() && box.lowerLeftY.isFinite() &&
                box.width.isFinite() && box.height.isFinite() && box.width > 0 && box.height > 0 &&
                (box.width * unit).isFinite() && (box.height * unit).isFinite()) {
                "Invalid Office page geometry"
            }
            return OfficePageGeometry(box.lowerLeftX, box.lowerLeftY, if (rotated) box.height else box.width,
                if (rotated) box.width else box.height, rotation, unit)
        }
    }
}

/** A page image contains final displayed pixels only. Never include a duplicate text layer. */
internal data class OfficePageContent(
    val index: Int,
    val geometry: OfficePageGeometry,
    val text: PdfOfficeText.Page,
    val graphics: WordGraphics,
    val source: Source
) {
    enum class Source { NATIVE, OCR, DISPLAY }
    init {
        require(index in 0 until SecurityLimits.MAX_OUTPUT_FILES)
        require(geometry.width == text.width && geometry.height == text.height)
        if (source == Source.DISPLAY) {
            require(text.lines.isEmpty() && graphics.frames.isEmpty() && graphics.images.size == 1)
        }
    }
}
