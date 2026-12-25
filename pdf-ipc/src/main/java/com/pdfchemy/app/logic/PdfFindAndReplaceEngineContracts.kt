package com.pdfchemy.app.logic

import android.graphics.Bitmap
import android.graphics.RectF
import android.net.Uri

data class TextMatchOccurrence(
    val pageIndex: Int,
    val matchedText: String,
    val snippet: String,
    val bounds: RectF, // Legacy text-direction-adjusted bounds in PDF points
    val fontSize: Float,
    val displayBounds: RectF? = null // Normalized rendered crop, with a top-left origin
)

data class FindReplaceSummary(
    val totalMatches: Int,
    val pagesAffected: Int,
    val occurrences: List<TextMatchOccurrence>
)

