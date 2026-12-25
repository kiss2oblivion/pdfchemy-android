package com.pdfchemy.app.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.pdfchemy.app.logic.PdfEditor

internal data class EditablePdfPage(val count: Int, val bitmap: Bitmap?, val loading: Boolean)

@Composable
internal fun rememberEditablePdfPage(uri: Uri?, pageIndex: Int): EditablePdfPage {
    val context = LocalContext.current
    var count by remember(uri) { mutableIntStateOf(0) }
    var counting by remember(uri) { mutableStateOf(uri != null) }
    LaunchedEffect(uri) {
        if (uri == null) return@LaunchedEffect
        try {
            guardDocumentLoad(onFailure = { count = 0 }) {
                count = PdfEditor.getPageCount(context, uri)
            }
        } finally {
            counting = false
        }
    }

    var bitmap by remember(uri, pageIndex, count) { mutableStateOf<Bitmap?>(null) }
    var rendering by remember(uri, pageIndex, count) { mutableStateOf(pageIndex in 0 until count) }
    DisposableEffect(uri, pageIndex, count) {
        onDispose { bitmap?.recycle() }
    }
    LaunchedEffect(uri, pageIndex, count) {
        if (uri == null || pageIndex !in 0 until count) return@LaunchedEffect
        try {
            guardDocumentLoad(onFailure = { bitmap = null }) {
                bitmap = PdfEditor.renderPageBitmap(context, uri, pageIndex, targetWidth = 720)
            }
        } finally {
            rendering = false
        }
    }
    return EditablePdfPage(count, bitmap, counting || rendering)
}
