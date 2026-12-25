package com.pdfchemy.app.ui

import android.content.Context
import android.graphics.Bitmap

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import com.pdfchemy.app.utils.FileUtils
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asAndroidPath
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.PlacedSignature
import com.pdfchemy.app.logic.SignatureEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignPdfScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    SecureScreenContent()
    androidx.activity.compose.BackHandler { onBack() }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val continuityUri by viewModel.continuityDocumentUri.collectAsState()
    var selectedPdfUri by remember { mutableStateOf<Uri?>(continuityUri) }
    var currentPageIndex by remember { mutableIntStateOf(0) }
    var totalPages by remember { mutableIntStateOf(0) }
    var currentPageBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var isRenderingPage by remember { mutableStateOf(false) }
    val latestRender = remember { com.pdfchemy.app.logic.LatestRequest() }
    var pageRenderFailed by remember { mutableStateOf(false) }

    var savedSignatures by remember { mutableStateOf<List<Pair<String, Bitmap>>>(emptyList()) }
    var showSignaturePad by remember { mutableStateOf(false) }

    // Placed signatures on the document
    val placementHistory = remember { com.pdfchemy.app.logic.SessionHistory<List<PlacedSignature>>(emptyList()) }
    var draggingPlacement by remember { mutableStateOf(false) }
    var placedSignatures by remember { mutableStateOf<List<PlacedSignature>>(emptyList()) }
    fun updatePlacements(value: List<PlacedSignature>) {
        if (!draggingPlacement) placementHistory.replace(value)
        placedSignatures = value
    }

    var selectedSignatureId by remember { mutableStateOf<String?>(null) }
    var includeDateStamp by remember { mutableStateOf(true) }
    var isSaving by remember { mutableStateOf(false) }

    val currentBitmap by rememberUpdatedState(currentPageBitmap)
    val currentSignatures by rememberUpdatedState(savedSignatures)
    DisposableEffect(Unit) {
        onDispose {
            latestRender.invalidate()
            currentBitmap?.recycle()
            currentSignatures.forEach { try { it.second.recycle() } catch (_: Throwable) {} }
        }
    }

    // PKI State
    var showPkiDialog by remember { mutableStateOf(false) }
    var pkiSignerName by remember { mutableStateOf("") }
    var pkiReason by remember { mutableStateOf(context.getString(R.string.sign_default_reason)) }
    var pkiLocation by remember { mutableStateOf(context.getString(R.string.sign_default_location)) }
    var pkiKeystoreUri by remember { mutableStateOf<Uri?>(null) }
    var pkiKeystoreFileName by remember { mutableStateOf<String?>(null) }
    var pkiKeystorePassword by remember { mutableStateOf("") }

    val p12PickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            pkiKeystoreUri = uri
            pkiKeystoreFileName = FileUtils.getFileName(context, uri) ?: "keystore.p12"
        }
    }


    val pkiSignLauncher = rememberPreferredDocumentCreator("application/pdf") { destUri ->
        val source = selectedPdfUri
        if (destUri != null && source != null && !isSaving) {
            val keyUri = pkiKeystoreUri
            val password = pkiKeystorePassword
            val name = pkiSignerName
            val reason = pkiReason
            val location = pkiLocation
            isSaving = true
            coroutineScope.launch {
                var imported: ByteArray? = null
                try {
                    imported = if (keyUri != null) withContext(Dispatchers.IO) {
                        val input = requireNotNull(context.contentResolver.openInputStream(keyUri)) {
                            "Unable to open imported keystore"
                        }
                        input.use { SignatureEngine.readImportedKeystore(it) }
                    } else null
                    val encoded = imported?.let {
                        android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP)
                    }
                    val success = SignatureEngine.applyDigitalSignature(
                        context, source, destUri, name, reason, location,
                        p12Base64 = encoded, password = if (keyUri != null) password else null
                    )
                    if (success) {
                        showPkiDialog = false
                        onBack()
                    } else {
                        viewModel.showErrorToast(context.getString(R.string.error_signing_failed),
                            context.getString(R.string.pki_signature_failed_desc))
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val desc = if (error is IllegalArgumentException && error.message?.contains("32 KiB", ignoreCase = true) == true) {
                        context.getString(R.string.pki_keystore_too_large)
                    } else {
                        context.getString(R.string.pki_signature_failed_desc)
                    }
                    viewModel.showErrorToast(context.getString(R.string.error_signing_failed), desc)
                } finally {
                    imported?.fill(0)
                    pkiKeystorePassword = ""
                    isSaving = false
                }
            }
        }
    }

    val postureInfo = com.pdfchemy.app.logic.rememberDevicePosture()
    var forceTabletopMode by remember { mutableStateOf(false) }
    val isTabletopMode = postureInfo.isTabletop || forceTabletopMode

    // Load saved signatures
    LaunchedEffect(Unit) {
        savedSignatures = SignatureEngine.loadSignatures(context)
    }

    // PDF Page Renderer
    fun renderPage(uri: Uri, index: Int) {
        val ticket = latestRender.begin()
        isRenderingPage = true
        pageRenderFailed = false
        currentPageBitmap?.recycle()
        currentPageBitmap = null
        coroutineScope.launch(Dispatchers.IO) {
            var rendered: Bitmap? = null
            try {
                context.contentResolver.openFileDescriptor(uri, "r").use { pfd ->
                    requireNotNull(pfd)
                    val count = com.pdfchemy.app.sandbox.NativeRendererCoordinator.getPageCount(context, pfd) ?: 0
                    if (index in 0 until count) {
                        rendered = com.pdfchemy.app.sandbox.NativeRendererCoordinator.renderPageToBitmap(context, pfd, index, 1080)
                    }
                    withContext(Dispatchers.Main) {
                        if (latestRender.isCurrent(ticket) && selectedPdfUri == uri && currentPageIndex == index) {
                            totalPages = count
                            currentPageBitmap = rendered
                            pageRenderFailed = rendered == null
                            rendered = null // Ownership transfers to the displayed page.
                            isRenderingPage = false
                        }
                    }
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                com.pdfchemy.app.utils.AppLogger.e("Failed to render PDF page", e)
                withContext(Dispatchers.Main) {
                    if (latestRender.isCurrent(ticket)) {
                        isRenderingPage = false
                        pageRenderFailed = true
                    }
                }
            } finally {
                rendered?.let { if (!it.isRecycled) it.recycle() }
            }
        }
    }

    // A Reader handoff already provides input; load it without another picker.
    LaunchedEffect(Unit) { selectedPdfUri?.let { renderPage(it, currentPageIndex) } }

    val pdfPickerLauncher = rememberVanguardPdfPicker { uri ->
        selectedPdfUri = uri
        currentPageIndex = 0
        placementHistory.reset(emptyList())
        placedSignatures = emptyList()
        renderPage(uri, 0)
    }

    val savePdfLauncher = rememberPreferredDocumentCreator("application/pdf") { destUri ->
        if (destUri != null && selectedPdfUri != null) {
            isSaving = true
            viewModel.applySignatures(context, selectedPdfUri!!, destUri, placedSignatures) { success ->
                isSaving = false
                if (success) {
                    onBack()
                } else {
                    viewModel.showErrorToast(
                        context.getString(R.string.error_signing_failed),
                        context.getString(R.string.pki_signature_failed_desc)
                    )
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.menu_sign_pdf), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                    }
                },
                actions = {
                    IconButton(enabled = placementHistory.canUndo && !draggingPlacement, onClick = { placementHistory.undo()?.let { placedSignatures = it } }) { Icon(Icons.AutoMirrored.Rounded.Undo, stringResource(R.string.desc_undo_placement)) }
                    IconButton(enabled = placementHistory.canRedo && !draggingPlacement, onClick = { placementHistory.redo()?.let { placedSignatures = it } }) { Icon(Icons.AutoMirrored.Rounded.Redo, stringResource(R.string.desc_redo_placement)) }
                    IconButton(onClick = { forceTabletopMode = !forceTabletopMode }) {
                        Icon(
                            imageVector = if (isTabletopMode) Icons.Rounded.LaptopMac else Icons.Rounded.PhoneAndroid,
                            contentDescription = stringResource(if (isTabletopMode) R.string.flip_fullscreen_mode else R.string.flip_tabletop_mode),
                            tint = if (isTabletopMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (selectedPdfUri == null) {
                // Empty PDF Picker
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
                            Icon(Icons.Rounded.Draw, contentDescription = null, modifier = Modifier.size(46.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(stringResource(R.string.sign_pdf_headline), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.sign_pdf_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                            modifier = Modifier.padding(12.dp)
                        )
                        Spacer(modifier = Modifier.height(16.dp))
                        Button(
                            onClick = { pdfPickerLauncher.launch(arrayOf("application/pdf")) },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier.fillMaxWidth(0.8f).height(50.dp)
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.select_pdf_to_sign), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            } else {
                // Interactive Sign Canvas & Toolbar
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                        .shadow(8.dp, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (isRenderingPage && currentPageBitmap == null) {
                        CircularProgressIndicator(modifier = Modifier.size(48.dp))
                    } else if (pageRenderFailed && currentPageBitmap == null) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.padding(16.dp)
                        ) {
                            Icon(
                                Icons.Rounded.BrokenImage,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(48.dp)
                            )
                            Text(
                                stringResource(R.string.page_render_failed),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error
                            )
                            Button(onClick = { selectedPdfUri?.let { renderPage(it, currentPageIndex) } }) {
                                Text(stringResource(R.string.retry))
                            }
                        }
                    } else if (currentPageBitmap != null) {
                        val bmp = currentPageBitmap!!
                        val pageAspect = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
                        var pagePixelSize by remember { mutableStateOf(IntSize.Zero) }
                        val density = LocalDensity.current

                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .aspectRatio(pageAspect)
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                                .onSizeChanged { pagePixelSize = it }
                                .pointerInput(pagePixelSize) {
                                    detectTapGestures {
                                        selectedSignatureId = null
                                    }
                                }
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize()
                            )

                            // Render Placed Signatures on Current Page
                            val pageSignatures = placedSignatures.filter { it.pageIndex == currentPageIndex }
                            for (sig in pageSignatures) {
                                key(sig.id) {
                                    var sigBmp by remember(sig.id, sig.bitmapBytes) { mutableStateOf<Bitmap?>(null) }
                                    val context = LocalContext.current
                                    LaunchedEffect(sig.id, sig.bitmapBytes) {
                                        val decoded = com.pdfchemy.app.logic.IsolatedImageDecoder.decode(context, sig.bitmapBytes)
                                        sigBmp?.takeIf { !it.isRecycled && it !== decoded }?.recycle()
                                        sigBmp = decoded
                                    }
                                    DisposableEffect(sig.id) {
                                        onDispose {
                                            sigBmp?.takeIf { !it.isRecycled }?.recycle()
                                            sigBmp = null
                                        }
                                    }
                                    val currentSigBmp = sigBmp
                                    if (currentSigBmp != null && !currentSigBmp.isRecycled && pagePixelSize.width > 0 && pagePixelSize.height > 0) {
                                    val isSelected = sig.id == selectedSignatureId

                                    val sigW = (sig.widthRatio * pagePixelSize.width).coerceAtLeast(40f)
                                    val sigH = (sig.heightRatio * pagePixelSize.height).coerceAtLeast(20f)
                                    val widthDp = with(density) { sigW.toDp() }
                                    val heightDp = with(density) { sigH.toDp() }

                                    val xPx = (sig.xRatio * pagePixelSize.width).roundToInt()
                                    val yPx = (sig.yRatio * pagePixelSize.height).roundToInt()

                                    Box(
                                        modifier = Modifier
                                            .offset { IntOffset(xPx, yPx) }
                                            .size(widthDp, heightDp)
                                            .border(
                                                width = if (isSelected) 2.dp else 1.dp,
                                                color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                                                shape = RoundedCornerShape(4.dp)
                                            )
                                            .background(
                                                if (isSelected) MaterialTheme.colorScheme.primary.copy(alpha = 0.08f) else Color.Transparent,
                                                RoundedCornerShape(4.dp)
                                            )
                                            .pointerInput(sig.id, pagePixelSize) {
                                                detectTapGestures {
                                                    selectedSignatureId = sig.id
                                                }
                                            }
                                            .pointerInput(sig.id, pagePixelSize) {
                                                detectDragGestures(
                                                    onDragStart = {
                                                        selectedSignatureId = sig.id
                                                        draggingPlacement = true
                                                    },
                                                    onDragEnd = { placementHistory.replace(placedSignatures); draggingPlacement = false },
                                                    onDragCancel = { placedSignatures = placementHistory.current; draggingPlacement = false },
                                                    onDrag = { change, dragAmount ->
                                                        change.consume()
                                                        if (pagePixelSize.width > 0 && pagePixelSize.height > 0) {
                                                            val dx = dragAmount.x / pagePixelSize.width.toFloat()
                                                            val dy = dragAmount.y / pagePixelSize.height.toFloat()
                                                            placedSignatures = placedSignatures.map { item ->
                                                                if (item.id == sig.id) {
                                                                    val newX = (item.xRatio + dx).coerceIn(0f, 1f - item.widthRatio)
                                                                    val newY = (item.yRatio + dy).coerceIn(0f, 1f - item.heightRatio)
                                                                    item.copy(xRatio = newX, yRatio = newY)
                                                                } else item
                                                            }
                                                        }
                                                    }
                                                )
                                            }
                                    ) {
                                        Column(modifier = Modifier.fillMaxSize()) {
                                            Image(
                                                bitmap = currentSigBmp.asImageBitmap(),
                                                contentDescription = null,
                                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                                contentScale = ContentScale.Fit
                                            )
                                            if (!sig.dateStamp.isNullOrBlank()) {
                                                Text(
                                                    text = stringResource(R.string.label_signed_date, sig.dateStamp),
                                                    fontSize = 9.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = Color.Black,
                                                    modifier = Modifier.padding(horizontal = 2.dp)
                                                )
                                            }
                                        }

                                        // Delete badge if selected
                                        if (isSelected) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .offset(x = 6.dp, y = (-6).dp)
                                                    .size(22.dp)
                                                    .background(MaterialTheme.colorScheme.error, CircleShape)
                                                    .clickable {
                                                        updatePlacements(placedSignatures.filter { it.id != sig.id })
                                                        if (selectedSignatureId == sig.id) {
                                                            selectedSignatureId = null
                                                        }
                                                    },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Icon(
                                                    imageVector = Icons.Rounded.Close,
                                                    contentDescription = stringResource(R.string.desc_remove_signature),
                                                    tint = MaterialTheme.colorScheme.onError,
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                                }
                            }
                        }
                    }
                }

                if (isTabletopMode) {
                    // Tabletop Hinge Divider
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.85f), RoundedCornerShape(8.dp))
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Box(modifier = Modifier.size(8.dp).background(MaterialTheme.colorScheme.primary, CircleShape))
                            Text(
                                text = stringResource(R.string.flip_tabletop_active_badge),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        Text(
                            text = "${currentPageIndex + 1} / $totalPages",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                // Page Navigation Bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            if (currentPageIndex > 0) {
                                currentPageIndex--
                                renderPage(selectedPdfUri!!, currentPageIndex)
                            }
                        },
                        enabled = currentPageIndex > 0
                    ) {
                        Icon(Icons.Rounded.ChevronLeft, contentDescription = stringResource(R.string.action_prev_page))
                    }

                    var showPageJumpDialog by remember { mutableStateOf(false) }
                    if (showPageJumpDialog && totalPages > 1) {
                        PageJumpDialog(
                            currentPageZeroBased = currentPageIndex,
                            totalPages = totalPages,
                            onDismiss = { showPageJumpDialog = false },
                            onJumpToPage = { targetZeroBased ->
                                val target = targetZeroBased.coerceIn(0, totalPages - 1)
                                if (target != currentPageIndex) {
                                    currentPageIndex = target
                                    renderPage(selectedPdfUri!!, currentPageIndex)
                                }
                                showPageJumpDialog = false
                            }
                        )
                    }
                    Text(
                        text = "${currentPageIndex + 1} / $totalPages",
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = totalPages > 1) { showPageJumpDialog = true }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )

                    IconButton(
                        onClick = {
                            if (currentPageIndex < totalPages - 1) {
                                currentPageIndex++
                                renderPage(selectedPdfUri!!, currentPageIndex)
                            }
                        },
                        enabled = currentPageIndex < totalPages - 1
                    ) {
                        Icon(Icons.Rounded.ChevronRight, contentDescription = stringResource(R.string.action_next_page))
                    }
                }

                // Quick Tools & Business Stamps Tray
                val encodeAndRecycleStamp = remember<(Bitmap) -> ByteArray> {
                    { bmp ->
                        try {
                            ByteArrayOutputStream().use { stream ->
                                bmp.compress(Bitmap.CompressFormat.PNG, 100, stream)
                                stream.toByteArray()
                            }
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    }
                }
                Text(stringResource(R.string.label_quick_tools_stamps), style = MaterialTheme.typography.labelLarge, modifier = Modifier.align(Alignment.Start))
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item {
                        FilterChip(
                            selected = false,
                            onClick = { showPkiDialog = true },
                            label = { Text("🔒 ${stringResource(R.string.sign_tool_pki_cert)}", fontWeight = FontWeight.Bold, color = Color(0xFF059669)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.45f,
                                    yRatio = 0.45f,
                                    widthRatio = 0.08f,
                                    heightRatio = 0.05f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createMarkBitmap("✓", "#16A34A"))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text("✓ ${stringResource(R.string.sign_tool_check)}", fontWeight = FontWeight.Bold, color = Color(0xFF16A34A)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.45f,
                                    yRatio = 0.45f,
                                    widthRatio = 0.08f,
                                    heightRatio = 0.05f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createMarkBitmap("✕", "#DC2626"))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text("✕ ${stringResource(R.string.sign_tool_cross)}", fontWeight = FontWeight.Bold, color = Color(0xFFDC2626)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val dateStr = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.35f,
                                    yRatio = 0.70f,
                                    widthRatio = 0.28f,
                                    heightRatio = 0.08f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createBusinessStampBitmap(dateStr, "DATE VERIFIED", "#1E3A8A", width = 280, height = 90))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text("📅 ${stringResource(R.string.sign_tool_date)}", fontWeight = FontWeight.Bold, color = Color(0xFF1E3A8A)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val stampText = context.getString(R.string.sign_stamp_conform)
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.35f,
                                    yRatio = 0.70f,
                                    widthRatio = 0.35f,
                                    heightRatio = 0.10f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createBusinessStampBitmap(stampText, "ORIGINAL VERIFIED", "#1E3A8A"))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text(stringResource(R.string.sign_stamp_conform), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF1E3A8A)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val stampText = context.getString(R.string.sign_stamp_approved)
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.35f,
                                    yRatio = 0.70f,
                                    widthRatio = 0.30f,
                                    heightRatio = 0.09f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createBusinessStampBitmap(stampText, "OFFICIAL APPROVAL", "#16A34A"))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text(stringResource(R.string.sign_stamp_approved), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF16A34A)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val stampText = context.getString(R.string.sign_stamp_confidential)
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.35f,
                                    yRatio = 0.70f,
                                    widthRatio = 0.32f,
                                    heightRatio = 0.09f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createBusinessStampBitmap(stampText, "INTERNAL USE ONLY", "#DC2626"))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text(stringResource(R.string.sign_stamp_confidential), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFDC2626)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val stampText = context.getString(R.string.sign_stamp_paid)
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.35f,
                                    yRatio = 0.70f,
                                    widthRatio = 0.26f,
                                    heightRatio = 0.08f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createBusinessStampBitmap(stampText, "PAYMENT SETTLED", "#7C3AED"))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text(stringResource(R.string.sign_stamp_paid), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFF7C3AED)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }

                    item {
                        FilterChip(
                            selected = false,
                            onClick = {
                                val stampText = context.getString(R.string.sign_stamp_draft)
                                val newSig = PlacedSignature(
                                    pageIndex = currentPageIndex,
                                    xRatio = 0.35f,
                                    yRatio = 0.70f,
                                    widthRatio = 0.26f,
                                    heightRatio = 0.08f,
                                    bitmapBytes = encodeAndRecycleStamp(SignatureEngine.createBusinessStampBitmap(stampText, "SUBJECT TO REVISION", "#D97706"))
                                )
                                updatePlacements(placedSignatures + newSig)
                                selectedSignatureId = newSig.id
                            },
                            label = { Text(stringResource(R.string.sign_stamp_draft), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color(0xFFD97706)) },
                            shape = RoundedCornerShape(8.dp)
                        )
                    }
                }

                // Saved Signatures Tray
                Text(stringResource(R.string.label_saved_signatures), style = MaterialTheme.typography.labelLarge, modifier = Modifier.align(Alignment.Start))
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item {
                        OutlinedButton(
                            onClick = { showSignaturePad = true },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null)
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(stringResource(R.string.action_new_signature))
                        }
                    }

                    items(savedSignatures, key = { it.first }, contentType = { "sigItem" }) { (name, bmp) ->
                        ElevatedCard(
                            modifier = Modifier
                                .size(100.dp, 56.dp)
                                .clickable {
                                    // Place signature in the center of the current page
                                    val stream = ByteArrayOutputStream()
                                    bmp.compress(Bitmap.CompressFormat.PNG, 100, stream)
                                    val dateStr = if (includeDateStamp) SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date()) else null
                                    val newSig = PlacedSignature(
                                        pageIndex = currentPageIndex,
                                        xRatio = 0.35f,
                                        yRatio = 0.70f,
                                        widthRatio = 0.30f,
                                        heightRatio = 0.12f,
                                        bitmapBytes = stream.toByteArray(),
                                        dateStamp = dateStr
                                    )
                                    updatePlacements(placedSignatures + newSig)
                                    selectedSignatureId = newSig.id
                                },
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Box(modifier = Modifier.fillMaxSize().padding(4.dp), contentAlignment = Alignment.Center) {
                                Image(bitmap = bmp.asImageBitmap(), contentDescription = name, contentScale = ContentScale.Fit)
                            }
                        }
                    }
                }

                // Save Action Button
                Button(
                    onClick = {
                        val suggestedName = com.pdfchemy.app.logic.FileUtil.generateSuggestedName(context, selectedPdfUri, "signed")
                        savePdfLauncher.launch(suggestedName)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 52.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    enabled = placedSignatures.isNotEmpty() && !isSaving
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(24.dp))
                    } else {
                        Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.action_save_signed_pdf, placedSignatures.size),
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
        }
    }

    // Signature Drawing Pad Bottom Sheet
    if (showSignaturePad) {
        ModalBottomSheet(onDismissRequest = { showSignaturePad = false }) {
            var signaturePaths by remember { mutableStateOf<List<Path>>(emptyList()) }
            var currentPath by remember { mutableStateOf<Path?>(null) }
            var strokePoints by remember { mutableStateOf<List<Offset>>(emptyList()) }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(stringResource(R.string.title_draw_signature), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFFF7F8FA))
                        .border(1.5.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    val p = Path().apply { moveTo(offset.x, offset.y) }
                                    currentPath = p
                                    strokePoints = listOf(offset)
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    strokePoints = strokePoints + change.position
                                    val p = Path()
                                    if (strokePoints.isNotEmpty()) {
                                        p.moveTo(strokePoints[0].x, strokePoints[0].y)
                                        for (i in 1 until strokePoints.size) {
                                            p.lineTo(strokePoints[i].x, strokePoints[i].y)
                                        }
                                    }
                                    currentPath = p
                                },
                                onDragEnd = {
                                    if (currentPath != null) {
                                        signaturePaths = signaturePaths + currentPath!!
                                    }
                                    currentPath = null
                                    strokePoints = emptyList()
                                }
                            )
                        }
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        for (path in signaturePaths) {
                            drawPath(path, color = Color.Black, style = Stroke(width = 5f))
                        }
                        currentPath?.let {
                            drawPath(it, color = Color.Black, style = Stroke(width = 5f))
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    TextButton(onClick = {
                        signaturePaths = emptyList()
                        currentPath = null
                    }) {
                        Text(stringResource(R.string.action_clear), color = MaterialTheme.colorScheme.error)
                    }

                    Button(
                        onClick = {
                            if (signaturePaths.isNotEmpty()) {
                                val bmp = createBitmap(600, 300)
                                val canvas = android.graphics.Canvas(bmp)
                                val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    color = android.graphics.Color.BLACK
                                    style = android.graphics.Paint.Style.STROKE
                                    strokeWidth = 6f
                                }
                                for (p in signaturePaths) {
                                    canvas.drawPath(p.asAndroidPath(), paint)
                                }

                                coroutineScope.launch {
                                    val sigName = "sig_${System.currentTimeMillis()}"
                                    SignatureEngine.saveSignature(context, sigName, bmp)
                                    savedSignatures = SignatureEngine.loadSignatures(context)
                                    showSignaturePad = false
                                }
                            }
                        },
                        enabled = signaturePaths.isNotEmpty()
                    ) {
                        Text(stringResource(R.string.action_save_signature))
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showPkiDialog) {
        AlertDialog(
            onDismissRequest = { showPkiDialog = false },
            title = { Text(stringResource(R.string.pki_dialog_title), fontWeight = FontWeight.Bold) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        stringResource(R.string.pki_dialog_desc),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        stringResource(R.string.pki_trust_boundary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // Keystore selector
                    if (pkiKeystoreUri == null) {
                        OutlinedButton(
                            onClick = { p12PickerLauncher.launch(arrayOf("application/x-pkcs12", "*/*")) },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Lock, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.pki_keystore_load))
                        }
                        Text(
                            stringResource(R.string.pki_ephemeral_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline
                        )
                    } else {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Rounded.Lock, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    stringResource(R.string.pki_keystore_loaded, pkiKeystoreFileName ?: "keystore.p12"),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = {
                                    pkiKeystoreUri = null
                                    pkiKeystoreFileName = null
                                    pkiKeystorePassword = ""
                                }) {
                                    Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.pki_keystore_remove))
                                }
                            }
                        }

                        OutlinedTextField(
                            value = pkiKeystorePassword,
                            onValueChange = { pkiKeystorePassword = it.take(1024) },
                            label = { Text(stringResource(R.string.pki_keystore_password)) },
                            singleLine = true,
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    OutlinedTextField(
                        value = pkiSignerName,
                        onValueChange = { pkiSignerName = it },
                        label = { Text(stringResource(R.string.pki_signer_name)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pkiReason,
                        onValueChange = { pkiReason = it },
                        label = { Text(stringResource(R.string.pki_reason)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = pkiLocation,
                        onValueChange = { pkiLocation = it },
                        label = { Text(stringResource(R.string.pki_location)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val suggestedName = com.pdfchemy.app.logic.FileUtil.generateSuggestedName(context, selectedPdfUri, "signed_pki")
                        pkiSignLauncher.launch(suggestedName)
                    },
                    enabled = (pkiKeystoreUri != null || pkiSignerName.isNotBlank()) && !isSaving
                ) {
                    if (isSaving) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), color = MaterialTheme.colorScheme.onPrimary)
                    } else {
                        Text(stringResource(R.string.pki_sign_and_save))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showPkiDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}
