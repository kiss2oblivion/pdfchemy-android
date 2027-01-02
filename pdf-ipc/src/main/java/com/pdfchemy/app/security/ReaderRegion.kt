package com.pdfchemy.app.security

/** Coordinates are pixel edges in the rotated, displayed page. Never allocate its full zoomed size. */
data class ReaderRegion(
    val fullWidth: Int,
    val fullHeight: Int,
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int
) {
    init {
        require(fullWidth in 1..65536 && fullHeight in 1..65536)
        require(width in 1..1024 && height in 1..1024)
        require(x in 0..fullWidth - width && y in 0..fullHeight - height)
        SecurityLimits.requirePixels(width, height)
    }

    fun wire() = intArrayOf(fullWidth, fullHeight, x, y, width, height)

    companion object {
        fun parse(values: IntArray): ReaderRegion {
            require(values.size == 6)
            return ReaderRegion(values[0], values[1], values[2], values[3], values[4], values[5])
        }
    }
}
