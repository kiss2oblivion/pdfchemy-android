package com.pdfchemy.app.ui

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.net.Uri
import androidx.core.graphics.createBitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.pdfchemy.app.R

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

import com.pdfchemy.app.Screen

enum class ScanFilterMode {
    ORIGINAL,
    MAGIC_COLOR,
    BLACK_AND_WHITE,
    GRAYSCALE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScanPdfScreen(
    viewModel: MainViewModel,
    onNavigateToTool: (Screen) -> Unit,
    onBack: () -> Unit
) {
    SecureScreenContent()
    androidx.activity.compose.BackHandler { onBack() }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    var scannedBitmaps by remember { mutableStateOf<List<Bitmap>>(emptyList()) }
    var selectedIndex by remember { mutableIntStateOf(0) }
    var currentFilter by remember { mutableStateOf(ScanFilterMode.MAGIC_COLOR) }
    var isProcessing by remember { mutableStateOf(false) }
    var pendingNavigation by remember { mutableStateOf<Screen?>(null) }
    var pendingCameraFile by remember { mutableStateOf<File?>(null) }
    var showPageEditor by remember { mutableStateOf(false) }

    val selectedBitmap = scannedBitmaps.getOrNull(selectedIndex)
    var cropLeft by remember(selectedIndex, selectedBitmap) { mutableFloatStateOf(0f) }
    var cropTop by remember(selectedIndex, selectedBitmap) { mutableFloatStateOf(0f) }
    var cropRight by remember(selectedIndex, selectedBitmap) { mutableFloatStateOf(0f) }
    var cropBottom by remember(selectedIndex, selectedBitmap) { mutableFloatStateOf(0f) }
    var editRotation by remember(selectedIndex, selectedBitmap) { mutableIntStateOf(0) }

    val currentScannedBitmaps by rememberUpdatedState(scannedBitmaps)
    DisposableEffect(Unit) {
        onDispose {
            currentScannedBitmaps.forEach { bmp ->
                if (!bmp.isRecycled) bmp.recycle()
            }
        }
    }

    // GMS Document Scanner Launcher
    val scannerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(result.data)
            val pdfUri = scanResult?.pdf?.uri
            val pageUris = scanResult?.pages?.mapNotNull { it.imageUri } ?: emptyList()

            if (pageUris.isNotEmpty()) {
                if (pageUris.size > com.pdfchemy.app.security.SecurityLimits.MAX_BATCH_FDS) {
                    viewModel.notifyError(context.getString(R.string.error_scan_failed))
                    return@rememberLauncherForActivityResult
                }
                coroutineScope.launch(Dispatchers.IO) {
                    val bmps = pageUris.mapNotNull { uri ->
                        currentCoroutineContext().ensureActive()
                        decodeBoundedBitmap(context, uri)
                    }
                    withContext(Dispatchers.Main) {
                        if (bmps.isNotEmpty()) {
                            val oldBmps = scannedBitmaps
                            scannedBitmaps = bmps
                            selectedIndex = 0
                            oldBmps.forEach { if (!it.isRecycled) it.recycle() }
                        }
                    }
                }
            } else if (pdfUri != null) {
                // If GMS directly provided PDF, persist into protected app files/scans with size cap.
                coroutineScope.launch {
                    val scansDir = File(context.filesDir, "scans").apply { mkdirs() }
                    val destFile = File(scansDir, "scan_${System.currentTimeMillis()}.pdf")
                    try {
                        val copiedBytes = withContext(Dispatchers.IO) {
                            requireNotNull(context.contentResolver.openInputStream(pdfUri)) { "Cannot read scanned PDF" }.use { input ->
                                com.pdfchemy.app.security.BoundedOutputStream(
                                    destFile.outputStream(),
                                    com.pdfchemy.app.security.SecurityLimits.MAX_PDF_FILESIZE
                                ).use { output ->
                                    val buffer = ByteArray(64 * 1024)
                                    var total = 0L
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val count = input.read(buffer)
                                        if (count < 0) break
                                        output.write(buffer, 0, count)
                                        total += count
                                    }
                                    total
                                }
                            }
                        }
                        require(copiedBytes > 0L) { "Scanned PDF is empty" }
                        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", destFile)
                        if (pendingNavigation != null) {
                            viewModel.setContinuityUri(uri)
                            onNavigateToTool(if (pendingNavigation is Screen.PdfReader) Screen.PdfReader(uri) else pendingNavigation!!)
                        } else {
                            viewModel.notifySuccess(context.getString(R.string.title_scan_success), context.getString(R.string.desc_scan_success), uri)
                            onBack()
                        }
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        destFile.delete()
                        throw cancelled
                    } catch (error: Exception) {
                        destFile.delete()
                        viewModel.notifyError(context.getString(R.string.error_scan_failed))
                    }
                }
            }
        }
    }

    // Photo Gallery Fallback Launcher
    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) {
            if (uris.size > com.pdfchemy.app.security.SecurityLimits.MAX_BATCH_FDS) {
                viewModel.notifyError(context.getString(R.string.error_scan_failed))
                return@rememberLauncherForActivityResult
            }
            coroutineScope.launch(Dispatchers.IO) {
                val bmps = uris.mapNotNull { uri ->
                    currentCoroutineContext().ensureActive()
                    decodeBoundedBitmap(context, uri)
                }
                withContext(Dispatchers.Main) {
                    if (bmps.isNotEmpty()) {
                        val oldBmps = scannedBitmaps
                        scannedBitmaps = bmps
                        selectedIndex = 0
                        oldBmps.forEach { if (!it.isRecycled) it.recycle() }
                    }
                }
            }
        }
    }

    val localCameraLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.TakePicture()
    ) { success ->
        val capture = pendingCameraFile
        pendingCameraFile = null
        if (!success || capture == null) {
            capture?.delete()
            return@rememberLauncherForActivityResult
        }
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val bitmap = decodeBoundedBitmap(context, Uri.fromFile(capture))
                withContext(Dispatchers.Main) {
                    if (bitmap != null) {
                        scannedBitmaps = scannedBitmaps + bitmap
                        selectedIndex = scannedBitmaps.lastIndex
                    } else {
                        viewModel.notifyError(context.getString(R.string.error_scan_failed))
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { viewModel.notifyError(context.getString(R.string.error_scan_failed)) }
            } finally {
                capture.delete()
            }
        }
    }

    fun launchLocalCamera() {
        if (scannedBitmaps.size >= com.pdfchemy.app.security.SecurityLimits.MAX_BATCH_FDS || pendingCameraFile != null) {
            viewModel.notifyError(context.getString(R.string.error_scan_failed))
            return
        }
        try {
            val capture = File(context.cacheDir, "scans/scan_${System.currentTimeMillis()}_${System.nanoTime()}.jpg")
            capture.parentFile?.mkdirs()
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.scanprovider", capture)
            pendingCameraFile = capture
            localCameraLauncher.launch(uri)
        } catch (_: Exception) {
            pendingCameraFile?.delete()
            pendingCameraFile = null
            viewModel.notifyError(context.getString(R.string.error_scan_failed))
        }
    }

    // Export PDF Launcher
    val savePdfLauncher = rememberPreferredDocumentCreator("application/pdf") { destUri ->
        if (destUri != null && scannedBitmaps.isEmpty()) {
            coroutineScope.launch(Dispatchers.IO) {
                com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
            }
            return@rememberPreferredDocumentCreator
        }
        if (destUri != null && scannedBitmaps.isNotEmpty()) {
            isProcessing = true
            coroutineScope.launch(Dispatchers.IO) {
                val images = mutableListOf<java.io.File>()
                var published = false
                try {
                    require(scannedBitmaps.size <= com.pdfchemy.app.security.SecurityLimits.MAX_BATCH_FDS) { "Too many scanned pages" }
                    for (rawBmp in scannedBitmaps) {
                        currentCoroutineContext().ensureActive()
                        val filteredBmp = applyScanFilter(rawBmp, currentFilter)
                        try {
                            val image = java.io.File.createTempFile("scan_", ".png", context.cacheDir)
                            images.add(image)
                            com.pdfchemy.app.security.BoundedOutputStream(image.outputStream(), com.pdfchemy.app.security.SecurityLimits.MAX_PDF_FILESIZE).use { check(filteredBmp.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                        } finally {
                            if (filteredBmp != rawBmp && !filteredBmp.isRecycled) {
                                filteredBmp.recycle()
                            }
                        }
                    }

                    com.pdfchemy.app.logic.PdfGateway.executeEngineBatch(context, "IMAGES_TO_PDF", images.map(android.net.Uri::fromFile), listOf(destUri), "{}")
                    com.pdfchemy.app.logic.OutputPolicy.markPublished(destUri)
                    published = true

                    withContext(Dispatchers.Main) {
                        isProcessing = false
                        if (pendingNavigation != null) {
                            viewModel.setContinuityUri(destUri)
                            onNavigateToTool(if (pendingNavigation is Screen.PdfReader) Screen.PdfReader(destUri) else pendingNavigation!!)
                        } else {
                            viewModel.notifySuccess(
                                context.getString(R.string.title_scan_success),
                                context.getString(R.string.desc_scan_success),
                                destUri
                            )
                            onBack()
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        if (!published) com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
                    }
                    throw cancelled
                } catch (e: Exception) {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        if (!published) com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
                    }
                    withContext(Dispatchers.Main) {
                        isProcessing = false
                        viewModel.notifyError(context.getString(R.string.error_scan_failed))
                    }
                } finally {
                    images.forEach { it.delete() }
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.menu_scan_document), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (scannedBitmaps.isEmpty()) {
                // Empty state / Scanner launch options
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .size(88.dp)
                                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.DocumentScanner,
                                contentDescription = null,
                                modifier = Modifier.size(46.dp),
                                tint = MaterialTheme.colorScheme.primary
                            )
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        Text(
                            text = stringResource(R.string.scan_camera_headline),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )

                        Text(
                            text = stringResource(R.string.scan_camera_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                        )

                        Spacer(modifier = Modifier.height(20.dp))

                        Button(
                            onClick = {
                                val options = GmsDocumentScannerOptions.Builder()
                                    .setGalleryImportAllowed(true)
                                    .setPageLimit(100)
                                    .setResultFormats(
                                        GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                                        GmsDocumentScannerOptions.RESULT_FORMAT_PDF
                                    )
                                    .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
                                    .build()

                                val client = GmsDocumentScanning.getClient(options)
                                client.getStartScanIntent(context as Activity)
                                    .addOnSuccessListener { intentSender ->
                                        scannerLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
                                    }
                                    .addOnFailureListener {
                                        // Keep camera capture available without GMS; gallery import remains a separate explicit choice.
                                        launchLocalCamera()
                                    }
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 52.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.CameraAlt, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.action_start_camera_scan),
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        OutlinedButton(
                            onClick = { launchLocalCamera() },
                            modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.PhotoCamera, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.action_local_camera_scan), textAlign = TextAlign.Center)
                        }

                        Spacer(modifier = Modifier.height(8.dp))

                        OutlinedButton(
                            onClick = { imagePickerLauncher.launch("image/*") },
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                            shape = RoundedCornerShape(14.dp)
                        ) {
                            Icon(Icons.Rounded.PhotoLibrary, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.action_import_from_gallery),
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                // Scanned Pages Preview & Filter Controls
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black.copy(alpha = 0.05f)),
                    contentAlignment = Alignment.Center
                ) {
                    val currentBmp = scannedBitmaps.getOrNull(selectedIndex)
                    var previewFiltered by remember { mutableStateOf<Bitmap?>(null) }

                    LaunchedEffect(currentBmp, currentFilter) {
                        if (currentBmp != null) {
                            val oldPreview = previewFiltered
                            val filtered = kotlinx.coroutines.withContext(Dispatchers.Default) {
                                applyScanFilter(currentBmp, currentFilter)
                            }
                            previewFiltered = filtered
                            if (oldPreview != null && oldPreview != currentBmp && !oldPreview.isRecycled) {
                                oldPreview.recycle()
                            }
                        } else {
                            previewFiltered = null
                        }
                    }

                    DisposableEffect(Unit) {
                        onDispose {
                            val p = previewFiltered
                            if (p != null && !p.isRecycled && !scannedBitmaps.contains(p)) {
                                p.recycle()
                            }
                        }
                    }

                    val displayBmp = previewFiltered ?: currentBmp
                    if (displayBmp != null) {
                        Image(
                            bitmap = displayBmp.asImageBitmap(),
                            contentDescription = null,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                    }
                }

                // Page Management & Thumbnails Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.reader_page_indicator, selectedIndex + 1, scannedBitmaps.size),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (scannedBitmaps.size > 1) {
                            IconButton(
                                onClick = {
                                    if (selectedIndex > 0) {
                                        val list = scannedBitmaps.toMutableList()
                                        val tmp = list[selectedIndex]
                                        list[selectedIndex] = list[selectedIndex - 1]
                                        list[selectedIndex - 1] = tmp
                                        scannedBitmaps = list
                                        selectedIndex -= 1
                                    }
                                },
                                enabled = selectedIndex > 0,
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Rounded.ChevronLeft, contentDescription = stringResource(R.string.desc_move_page_left))
                            }
                            IconButton(
                                onClick = {
                                    if (selectedIndex < scannedBitmaps.size - 1) {
                                        val list = scannedBitmaps.toMutableList()
                                        val tmp = list[selectedIndex]
                                        list[selectedIndex] = list[selectedIndex + 1]
                                        list[selectedIndex + 1] = tmp
                                        scannedBitmaps = list
                                        selectedIndex += 1
                                    }
                                },
                                enabled = selectedIndex < scannedBitmaps.size - 1,
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(Icons.Rounded.ChevronRight, contentDescription = stringResource(R.string.desc_move_page_right))
                            }
                        }
                        IconButton(onClick = { launchLocalCamera() }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.AddAPhoto, contentDescription = stringResource(R.string.desc_add_camera_page))
                        }
                        IconButton(onClick = { showPageEditor = true }, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.Crop, contentDescription = stringResource(R.string.action_crop_rotate_scan))
                        }
                        IconButton(
                            onClick = {
                                val removed = scannedBitmaps.getOrNull(selectedIndex)
                                val remaining = scannedBitmaps.filterIndexed { i, _ -> i != selectedIndex }
                                scannedBitmaps = remaining
                                selectedIndex = selectedIndex.coerceIn(0, (remaining.size - 1).coerceAtLeast(0))
                                if (removed != null && !removed.isRecycled) removed.recycle()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.desc_delete_scanned_page), tint = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    itemsIndexed(scannedBitmaps, key = { idx, bmp -> bmp.hashCode() }) { idx, bmp ->
                        Box(
                            modifier = Modifier
                                .size(64.dp, 84.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .border(
                                    width = if (selectedIndex == idx) 3.dp else 1.dp,
                                    color = if (selectedIndex == idx) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.3f),
                                    shape = RoundedCornerShape(8.dp)
                                )
                                .clickable { selectedIndex = idx }
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                        }
                    }
                }

                // Filter Chips Row
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceAround
                ) {
                    ScanFilterMode.values().forEach { mode ->
                        FilterChip(
                            selected = currentFilter == mode,
                            onClick = { currentFilter = mode },
                            label = {
                                Text(
                                    when (mode) {
                                        ScanFilterMode.ORIGINAL -> stringResource(R.string.filter_original)
                                        ScanFilterMode.MAGIC_COLOR -> stringResource(R.string.filter_magic_color)
                                        ScanFilterMode.BLACK_AND_WHITE -> stringResource(R.string.filter_bw)
                                        ScanFilterMode.GRAYSCALE -> stringResource(R.string.filter_grayscale)
                                    },
                                    fontSize = 12.sp
                                )
                            }
                        )
                    }
                }

                // Post-Capture Continuity Options
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = {
                            pendingNavigation = Screen.PdfReader()
                            savePdfLauncher.launch("scanned_document_${System.currentTimeMillis()}.pdf")
                        },
                        modifier = Modifier.fillMaxWidth().defaultMinSize(minHeight = 52.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        shape = RoundedCornerShape(14.dp),
                        enabled = !isProcessing
                    ) {
                        if (isProcessing) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(24.dp))
                        } else {
                            Icon(Icons.AutoMirrored.Rounded.MenuBook, contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = stringResource(R.string.action_save_open_reader), fontWeight = FontWeight.Bold)
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                pendingNavigation = Screen.OcrPdf
                                savePdfLauncher.launch("scanned_document_${System.currentTimeMillis()}.pdf")
                            },
                            modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                            enabled = !isProcessing
                        ) {
                            Icon(Icons.Rounded.DocumentScanner, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = stringResource(R.string.action_save_ocr), fontSize = 13.sp)
                        }

                        OutlinedButton(
                            onClick = {
                                pendingNavigation = Screen.CompressPdf
                                savePdfLauncher.launch("scanned_document_${System.currentTimeMillis()}.pdf")
                            },
                            modifier = Modifier.weight(1f).defaultMinSize(minHeight = 48.dp),
                            shape = RoundedCornerShape(12.dp),
                            enabled = !isProcessing
                        ) {
                            Icon(Icons.Rounded.Compress, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = stringResource(R.string.action_save_compress), fontSize = 13.sp)
                        }
                    }
                }
            }
        }
    }

    if (showPageEditor && selectedBitmap != null) {
        val margins = ScanPageEditor.CropMargins(cropLeft, cropTop, cropRight, cropBottom)
        val editedPreview by produceState<Bitmap?>(
            initialValue = null,
            selectedBitmap,
            currentFilter,
            cropLeft,
            cropTop,
            cropRight,
            cropBottom,
            editRotation
        ) {
            var owned: Bitmap? = null
            try {
                owned = withContext(Dispatchers.Default) {
                    val filtered = applyScanFilter(selectedBitmap, currentFilter)
                    val transformed = try {
                        ScanPageEditor.transform(filtered, margins, editRotation)
                    } catch (error: Exception) {
                        if (filtered != selectedBitmap && !filtered.isRecycled) filtered.recycle()
                        throw error
                    }
                    if (filtered != selectedBitmap && filtered != transformed && !filtered.isRecycled) filtered.recycle()
                    transformed
                }
                value = owned
                kotlinx.coroutines.awaitCancellation()
            } finally {
                value = null
                if (owned != null && owned != selectedBitmap && !owned.isRecycled) owned.recycle()
            }
        }
        AlertDialog(
            onDismissRequest = { if (!isProcessing) showPageEditor = false },
            title = { Text(stringResource(R.string.action_crop_rotate_scan)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(modifier = Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) {
                        editedPreview?.let {
                            Image(it.asImageBitmap(), contentDescription = stringResource(R.string.desc_scan_edit_preview), contentScale = ContentScale.Fit)
                        } ?: CircularProgressIndicator()
                    }
                    Text(stringResource(R.string.scan_manual_edit_note), style = MaterialTheme.typography.bodySmall)
                    Text(stringResource(R.string.scan_crop_margin_left, (cropLeft * 100).toInt()), style = MaterialTheme.typography.labelSmall)
                    Slider(value = cropLeft, onValueChange = { cropLeft = it }, valueRange = 0f..0.4f)
                    Text(stringResource(R.string.scan_crop_margin_top, (cropTop * 100).toInt()), style = MaterialTheme.typography.labelSmall)
                    Slider(value = cropTop, onValueChange = { cropTop = it }, valueRange = 0f..0.4f)
                    Text(stringResource(R.string.scan_crop_margin_right, (cropRight * 100).toInt()), style = MaterialTheme.typography.labelSmall)
                    Slider(value = cropRight, onValueChange = { cropRight = it }, valueRange = 0f..0.4f)
                    Text(stringResource(R.string.scan_crop_margin_bottom, (cropBottom * 100).toInt()), style = MaterialTheme.typography.labelSmall)
                    Slider(value = cropBottom, onValueChange = { cropBottom = it }, valueRange = 0f..0.4f)
                }
            },
            confirmButton = {
                Button(
                    enabled = !isProcessing && (!margins.isIdentity || editRotation != 0),
                    onClick = {
                        isProcessing = true
                        coroutineScope.launch {
                            try {
                                val updated = withContext(Dispatchers.Default) {
                                    ScanPageEditor.transform(selectedBitmap, margins, editRotation)
                                }
                                scannedBitmaps = scannedBitmaps.toMutableList().also { it[selectedIndex] = updated }
                                if (updated != selectedBitmap && !selectedBitmap.isRecycled) selectedBitmap.recycle()
                                showPageEditor = false
                            } catch (_: Exception) {
                                viewModel.notifyError(context.getString(R.string.error_scan_failed))
                            } finally {
                                isProcessing = false
                            }
                        }
                    }
                ) { Text(stringResource(R.string.action_apply_scan_edit)) }
            },
            dismissButton = {
                Row {
                    TextButton(enabled = !isProcessing, onClick = { editRotation = (editRotation + 90) % 360 }) {
                        Text(stringResource(R.string.action_rotate_scan))
                    }
                    TextButton(enabled = !isProcessing, onClick = { showPageEditor = false }) {
                        Text(stringResource(R.string.cancel))
                    }
                }
            }
        )
    }
}

fun applyScanFilter(src: Bitmap, filter: ScanFilterMode): Bitmap {
    return when (filter) {
        ScanFilterMode.ORIGINAL -> src
        ScanFilterMode.GRAYSCALE -> {
            val bmp = createBitmap(src.width, src.height)
            val canvas = android.graphics.Canvas(bmp)
            val paint = Paint()
            val cm = ColorMatrix().apply { setSaturation(0f) }
            paint.colorFilter = ColorMatrixColorFilter(cm)
            canvas.drawBitmap(src, 0f, 0f, paint)
            bmp
        }
        ScanFilterMode.MAGIC_COLOR -> {
            val bmp = createBitmap(src.width, src.height)
            val canvas = android.graphics.Canvas(bmp)
            val paint = Paint()
            val cm = ColorMatrix(
                floatArrayOf(
                    1.2f, 0f, 0f, 0f, -10f,
                    0f, 1.2f, 0f, 0f, -10f,
                    0f, 0f, 1.2f, 0f, -10f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            paint.colorFilter = ColorMatrixColorFilter(cm)
            canvas.drawBitmap(src, 0f, 0f, paint)
            bmp
        }
        ScanFilterMode.BLACK_AND_WHITE -> {
            val bmp = createBitmap(src.width, src.height)
            val canvas = android.graphics.Canvas(bmp)
            val paint = Paint()
            val cm = ColorMatrix(
                floatArrayOf(
                    1.5f, 1.5f, 1.5f, 0f, -160f,
                    1.5f, 1.5f, 1.5f, 0f, -160f,
                    1.5f, 1.5f, 1.5f, 0f, -160f,
                    0f, 0f, 0f, 1f, 0f
                )
            )
            paint.colorFilter = ColorMatrixColorFilter(cm)
            canvas.drawBitmap(src, 0f, 0f, paint)
            bmp
        }
    }
}

private suspend fun decodeBoundedBitmap(context: Context, uri: Uri, maxDim: Int = 2048): Bitmap? =
    com.pdfchemy.app.logic.IsolatedImageDecoder.decode(context, uri)
