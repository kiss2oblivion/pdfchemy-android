package com.pdfchemy.app.ui

import androidx.compose.material.icons.automirrored.rounded.ArrowForward

import com.pdfchemy.app.utils.DocumentStager
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.EditorSession
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import com.pdfchemy.app.logic.DrawingPath
import com.pdfchemy.app.logic.DrawingPoint
import com.pdfchemy.app.logic.EditorTool
import com.pdfchemy.app.logic.FileUtil
import com.pdfchemy.app.logic.PageModification
import com.pdfchemy.app.logic.PdfEditor
import com.pdfchemy.app.logic.ShareUtil
import com.pdfchemy.app.logic.StampAnnotation
import com.pdfchemy.app.logic.StampType
import com.pdfchemy.app.logic.TextAnnotation
import com.pdfchemy.app.utils.FileUtils
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive

internal class ReadyEditor(
    val entry: Uri?, val source: Uri, val snapshot: DocumentStager.StagedLease,
    val title: String?, val id: String, val pages: Int
) {
    val uri get() = snapshot.document.uri
    val session = com.pdfchemy.app.logic.EditorSession()
    var page = 0
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfEditorScreen(
    viewModel: MainViewModel,
    initialPdfUri: Uri? = null,
    initialPageIndex: Int? = null,
    onBack: () -> Unit
) {
    SecureScreenContent()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val session = viewModel.editorSession
    var sessionTick by remember { mutableIntStateOf(0) }

    val continuityUri by viewModel.continuityDocumentUri.collectAsState()
    val effectiveInitialPdfUri = initialPdfUri ?: continuityUri
    var requestedUri by remember(effectiveInitialPdfUri) {
        mutableStateOf(if (viewModel.editorSourceUri == effectiveInitialPdfUri) {
            viewModel.editorUri ?: effectiveInitialPdfUri
        } else effectiveInitialPdfUri)
    }
    var entryPage by androidx.compose.runtime.saveable.rememberSaveable(effectiveInitialPdfUri, initialPageIndex) {
        mutableStateOf(initialPageIndex)
    }
    var reloadTrigger by remember { mutableIntStateOf(0) }
    // Only reattach a live document from this entry. An explicit open, including
    // opening the same URI again, must stage and validate a fresh candidate.
    val retained = remember(effectiveInitialPdfUri, requestedUri, reloadTrigger) {
        viewModel.editorDocument?.takeIf {
            reloadTrigger == 0 && it.entry == effectiveInitialPdfUri && it.source == requestedUri
        }
    }
    var ready by remember(requestedUri, reloadTrigger) { mutableStateOf<ReadyEditor?>(null) }
    val selectedPdfUri = ready?.uri
    val documentId = ready?.id.orEmpty()
    val totalPages = ready?.pages ?: 0
    val pageModifications = remember(ready, sessionTick) {
        if (ready != null) session.getModifications() else emptyMap()
    }
    val rememberPosition by viewModel.isRememberPositionEnabled.collectAsState()
    var currentPageIndex by remember(requestedUri, reloadTrigger) {
        mutableIntStateOf(retained?.page ?: 0)
    }
    var rendered by remember(requestedUri, reloadTrigger) { mutableStateOf<Pair<Int, Boolean>?>(null) }
    var currentPageBitmap by remember(requestedUri, reloadTrigger) { mutableStateOf<Bitmap?>(null) }
    var secondaryPageBitmap by remember(requestedUri, reloadTrigger) { mutableStateOf<Bitmap?>(null) }
    var isRenderingPage by remember(requestedUri, reloadTrigger) { mutableStateOf(requestedUri != null) }
    var documentLoading by remember(requestedUri, reloadTrigger) { mutableStateOf(requestedUri != null) }
    var loadFailed by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }

    var pendingInput by remember(requestedUri, reloadTrigger) { mutableStateOf<Uri?>(null) }
    var pendingTextPage by remember { mutableIntStateOf(0) }
    SideEffect { ready?.page = currentPageIndex }
    fun changeInput(uri: Uri) {
        viewModel.closeEditor(ready)
        ready = null
        requestedUri = uri
        reloadTrigger++
    }
    var showUnsavedDialog by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }
    var leaveAfterSave by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }
    var saving by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }

    fun handleBack() {
        if (saving) return
        if (ready != null && session.isDirty) {
            leaveAfterSave = true
            showUnsavedDialog = true
        } else {
            onBack()
        }
    }

    BackHandler { handleBack() }

    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val isWideScreen = configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE || configuration.screenWidthDp >= 600
    var isDualPageMode by remember(isWideScreen) { mutableStateOf(isWideScreen) }

    val postureInfo = com.pdfchemy.app.logic.rememberDevicePosture()
    var forceTabletopMode by remember { mutableStateOf(false) }
    val isTabletopMode = postureInfo.isTabletop || forceTabletopMode

    DisposableEffect(requestedUri, reloadTrigger) {
        onDispose {
            currentPageBitmap?.let { if (!it.isRecycled) it.recycle() }
            secondaryPageBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    // Active Editor Tool & Tool Settings
    var activeTool by remember { mutableStateOf(EditorTool.VIEW) }
    var selectedColor by remember { mutableStateOf(Color(0xFFD32F2F)) } // Red default
    var strokeWidth by remember { mutableFloatStateOf(6f) }
    var selectedStampType by remember { mutableStateOf(StampType.APPROVED) }
    var selectedShapeType by remember { mutableStateOf(com.pdfchemy.app.logic.ShapeType.RECTANGLE) }
    var customStampText by remember { mutableStateOf("") }
    var showShapePicker by remember { mutableStateOf(false) }

    // Active In-Progress Stroke & Redaction
    var currentStrokePoints by remember { mutableStateOf<List<DrawingPoint>>(emptyList()) }
    var redactDragStart by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    var redactDragCurrent by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }

    // Dialogs & Sheets
    var showTextDialog by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }
    var pendingTextPosition by remember(requestedUri, reloadTrigger) { mutableStateOf<Offset?>(null) }
    var textInputContent by remember { mutableStateOf("") }
    var textFontSize by remember { mutableFloatStateOf(16f) }
    var textColorOption by remember { mutableStateOf(Color.Black) }

    var showStampPicker by remember { mutableStateOf(false) }
    var showColorPicker by remember { mutableStateOf(false) }
    var showPageJumpDialog by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }

    val isVanguardEnabled by viewModel.isVanguardEnabled.collectAsState()
    var showVanguardBlockedDialog by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }
    var showVanguardDamagedDialog by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }
    var showVanguardEncryptedDialog by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }
    var isVanguardScanning by remember(requestedUri, reloadTrigger) { mutableStateOf(false) }
    var vanguardScanningFileName by remember(requestedUri, reloadTrigger) { mutableStateOf<String?>(null) }

    if (showVanguardBlockedDialog) {
        AlertDialog(
            onDismissRequest = {
                showVanguardBlockedDialog = false
                if (initialPdfUri != null) onBack()
            },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.WarningAmber,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.vanguard_blocked_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.error
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.vanguard_blocked_message),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showVanguardBlockedDialog = false
                        if (initialPdfUri != null) onBack()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.ok))
                }
            }
        )
    }

    if (showVanguardDamagedDialog) {
        AlertDialog(
            onDismissRequest = {
                showVanguardDamagedDialog = false
                if (initialPdfUri != null) onBack()
            },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.BrokenImage,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.vanguard_damaged_title),
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.error
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.vanguard_damaged_message),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showVanguardDamagedDialog = false
                        if (initialPdfUri != null) onBack()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text(stringResource(R.string.ok))
                }
            }
        )
    }

    if (showVanguardEncryptedDialog) {
        AlertDialog(
            onDismissRequest = {
                showVanguardEncryptedDialog = false
                if (initialPdfUri != null) onBack()
            },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.Lock,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(36.dp)
                )
            },
            title = {
                Text(
                    text = stringResource(R.string.vanguard_encrypted_title),
                    style = MaterialTheme.typography.titleLarge
                )
            },
            text = {
                Text(
                    text = stringResource(R.string.vanguard_encrypted_message),
                    style = MaterialTheme.typography.bodyMedium
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showVanguardEncryptedDialog = false
                        if (initialPdfUri != null) onBack()
                    }
                ) {
                    Text(stringResource(R.string.ok))
                }
            }
        )
    }

    VanguardScanningOverlay(
        visible = isVanguardScanning,
        fileName = vanguardScanningFileName
    )

    LaunchedEffect(requestedUri, reloadTrigger) {
        val originalUri = requestedUri ?: return@LaunchedEffect
        val requestVersion = reloadTrigger
        documentLoading = true
        guardDocumentLoad(onFailure = {
            if (isActive && requestVersion == reloadTrigger) {
                loadFailed = true
                documentLoading = false
                isRenderingPage = false
            }
        }) {
            val snapshot = retained?.snapshot ?: DocumentStager.stageDocumentCancellationSafe(context, originalUri)
            var accepted = false
            val uri = snapshot.document.uri
            try {
                ensureActive()
                if (isVanguardEnabled) {
                    isVanguardScanning = true
                    vanguardScanningFileName = com.pdfchemy.app.utils.FileUtils.getFileName(context, uri)
                    val threat = try {
                        com.pdfchemy.app.logic.PdfSanitizerEngine.checkVanguardThreat(context, uri)
                    } finally {
                        isVanguardScanning = false
                        vanguardScanningFileName = null
                    }
                    if (requestVersion != reloadTrigger) return@guardDocumentLoad
                    when (threat) {
                        is com.pdfchemy.app.logic.VanguardThreatResult.Clean -> Unit
                        is com.pdfchemy.app.logic.VanguardThreatResult.EncryptedCannotVerify -> showVanguardEncryptedDialog = true
                        is com.pdfchemy.app.logic.VanguardThreatResult.ExecutableThreat -> showVanguardBlockedDialog = true
                        is com.pdfchemy.app.logic.VanguardThreatResult.ParseFailed -> showVanguardDamagedDialog = true
                    }
                    if (threat !is com.pdfchemy.app.logic.VanguardThreatResult.Clean) {
                        documentLoading = false
                        isRenderingPage = false
                        return@guardDocumentLoad
                    }
                }
                val count = PdfEditor.getPageCount(context, uri)
                require(count > 0)
                val id = retained?.id ?: kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.pdfchemy.app.utils.DocumentIdentity.getOrMigrateDocumentId(context, originalUri, snapshot.document)
                }
                if (requestVersion != reloadTrigger) return@guardDocumentLoad
                val requestedPage = entryPage
                entryPage = null
                val page = if (retained != null) {
                    check(retained.pages == count) { "Editor snapshot page count changed" }
                    retained.page
                } else if (requestedPage != null) {
                    requestedPage
                } else if (rememberPosition) {
                    com.pdfchemy.app.utils.DocumentIdentity.getSavedEditorPage(context, id, currentPageIndex)
                } else currentPageIndex
                val target = page.coerceIn(0, count - 1)
                val dual = isDualPageMode && target + 1 < count
                val first = if (dual) PdfEditor.renderDualPageBitmaps(context, uri, target, target + 1)
                    else com.pdfchemy.app.logic.DualPageBitmaps(PdfEditor.renderPageBitmap(context, uri, target), null)
                if (!isActive || requestVersion != reloadTrigger || first.leftPage == null || dual && first.rightPage == null) {
                    first.leftPage?.recycle()
                    first.rightPage?.recycle()
                    ensureActive()
                    if (requestVersion != reloadTrigger) return@guardDocumentLoad
                    error("Editor preview unavailable")
                }
                val document = retained ?: ReadyEditor(
                    effectiveInitialPdfUri, originalUri, snapshot, DocumentStager.displayName(uri), id, count
                )
                viewModel.acceptEditor(document)
                accepted = true
                currentPageIndex = target
                currentPageBitmap = first.leftPage
                secondaryPageBitmap = first.rightPage
                rendered = target to dual
                isRenderingPage = false
                ready = document
                documentLoading = false
            } finally {
                if (!accepted) {
                    if (retained == null) snapshot.discard(originalUri)
                    else if (isActive) viewModel.closeEditor(retained)
                }
            }
        }
    }

    LaunchedEffect(currentPageIndex, documentLoading, rememberPosition) {
        if (!documentLoading && totalPages > 0 && rememberPosition && documentId.isNotEmpty()) {
            com.pdfchemy.app.utils.DocumentIdentity.saveEditorPage(context, documentId, currentPageIndex)
        }
    }
    // Render current page(s) with immediate recycling
    LaunchedEffect(selectedPdfUri, currentPageIndex, totalPages, isDualPageMode) {
        val target = currentPageIndex to (isDualPageMode && currentPageIndex + 1 < totalPages)
        if (target == rendered) {
            isRenderingPage = false
            return@LaunchedEffect
        }
        guardDocumentLoad(onFailure = {
            if (!isActive) return@guardDocumentLoad
            viewModel.closeEditor(ready)
            ready = null
            loadFailed = true
            isRenderingPage = false
            showVanguardDamagedDialog = true
        }) {
            selectedPdfUri?.let { uri ->
                if (totalPages > 0 && currentPageIndex in 0 until totalPages) {
                    isRenderingPage = true
                    if (isDualPageMode && currentPageIndex + 1 < totalPages) {
                        val dual = PdfEditor.renderDualPageBitmaps(context, uri, currentPageIndex, currentPageIndex + 1, targetWidth = 720)
                        if (!isActive || dual.leftPage == null || dual.rightPage == null) {
                            dual.leftPage?.recycle()
                            dual.rightPage?.recycle()
                            ensureActive()
                            error("Editor spread unavailable")
                        }
                        val oldLeft = currentPageBitmap
                        val oldRight = secondaryPageBitmap
                        currentPageBitmap = dual.leftPage
                        secondaryPageBitmap = dual.rightPage
                        if (oldLeft != null && oldLeft != dual.leftPage && !oldLeft.isRecycled) oldLeft.recycle()
                        if (oldRight != null && oldRight != dual.rightPage && !oldRight.isRecycled) oldRight.recycle()
                    } else {
                        val newBmp = requireNotNull(PdfEditor.renderPageBitmap(context, uri, currentPageIndex, targetWidth = 1080))
                        if (!isActive) {
                            newBmp.recycle()
                            return@guardDocumentLoad
                        }
                        val oldLeft = currentPageBitmap
                        val oldRight = secondaryPageBitmap
                        currentPageBitmap = newBmp
                        secondaryPageBitmap = null
                        if (oldLeft != null && oldLeft != newBmp && !oldLeft.isRecycled) oldLeft.recycle()
                        if (oldRight != null && !oldRight.isRecycled) oldRight.recycle()
                    }
                    rendered = target
                    isRenderingPage = false
                }
            }
        }

    }

    val currentMod = remember(ready, sessionTick, currentPageIndex) { session.getModification(currentPageIndex) }

    // PDF File Picker
    val pdfPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            if (ready != null && session.isDirty) { pendingInput = uri; leaveAfterSave = false; showUnsavedDialog = true }
            else changeInput(uri)
        }
    }

    DisposableEffect(requestedUri, reloadTrigger) {
        if (retained == null) viewModel.closeEditor(viewModel.editorDocument)
        onDispose {
            if (context.findActivity()?.isChangingConfigurations != true) {
                viewModel.closeEditor(ready ?: retained)
            }
            ready = null
        }
    }

    // Save Modified PDF Launcher
    var chooser by remember { mutableStateOf<ReadyEditor?>(null) }
    val savePdfLauncher = rememberPreferredDocumentCreator("application/pdf") { destUri ->
        val owner = chooser
        chooser = null
        val next = pendingInput
        val exit = leaveAfterSave
        pendingInput = null
        leaveAfterSave = false
        if (destUri == null || owner == null || owner !== ready || saving) {
            if (destUri != null) com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
        } else {
            val captured = session.getModifications()
            saving = true
            viewModel.exportEditedPdf(
                context = context.applicationContext,
                sourceUri = owner.uri,
                destUri = destUri,
                modifications = captured,
                onCancelled = { saving = false }
            ) { success ->
                if (!saving || owner !== ready) return@exportEditedPdf
                saving = false
                if (success) {
                    val unchanged = session.getModifications() == captured
                    if (unchanged) {
                        session.markSaved()
                        sessionTick++
                    }
                    viewModel.notifySuccess(
                        context.getString(R.string.editor_export_success_title),
                        context.getString(R.string.editor_export_success_desc),
                        destUri
                    )
                    if (unchanged) {
                        if (next != null) changeInput(next) else if (exit) onBack()
                    }
                }
            }
        }
    }

    fun saveCopy() {
        val owner = ready ?: return
        if (saving || chooser != null) return
        chooser = owner
        savePdfLauncher.launch(FileUtil.generateSuggestedName(context, owner.uri, "edited", "Document", "pdf"))
    }

    @Composable
    fun EditorPageCanvas(bitmap: Bitmap, pageIndex: Int) {
        val modification = pageModifications[pageIndex] ?: PageModification(pageIndex)
        AnnotationPageCanvas(bitmap, modification, activeTool, selectedColor, strokeWidth,
            onDrawing = { session.addDrawing(pageIndex, it); sessionTick++ },
            onText = { pendingTextPage = pageIndex; pendingTextPosition = it; showTextDialog = true },
            onStamp = { session.addStamp(pageIndex, StampAnnotation(type = selectedStampType, xRatio = it.x, yRatio = it.y, customText = customStampText.ifBlank { null })); sessionTick++ },
            onRedaction = { session.addRedaction(pageIndex, it); sessionTick++ },
            shapeType = selectedShapeType,
            onShape = { session.addShape(pageIndex, it); sessionTick++ })
    }

    val splitActions = configuration.screenWidthDp < 600
    @Composable
    fun EditingActions() {
        // Chronological Undo
        IconButton(
            onClick = {
                session.undo()?.let { affectedPage ->
                    if (affectedPage in 0 until totalPages && affectedPage != currentPageIndex) {
                        currentPageIndex = affectedPage
                    }
                }
                sessionTick++
            },
            enabled = session.canUndo
        ) {
            Icon(Icons.AutoMirrored.Rounded.Undo, contentDescription = stringResource(R.string.action_undo))
        }

        // Chronological Redo
        IconButton(
            onClick = {
                session.redo()?.let { affectedPage ->
                    if (affectedPage in 0 until totalPages && affectedPage != currentPageIndex) {
                        currentPageIndex = affectedPage
                    }
                }
                sessionTick++
            },
            enabled = session.canRedo
        ) {
            Icon(Icons.AutoMirrored.Rounded.Redo, contentDescription = stringResource(R.string.action_redo))
        }

        // Rotate Current Page (tracked chronologically)
        IconButton(
            onClick = {
                session.rotatePage(currentPageIndex, 90)
                sessionTick++
            }
        ) {
            Icon(Icons.AutoMirrored.Rounded.RotateRight, contentDescription = stringResource(R.string.action_rotate))
        }

        // Dual Page Spread Toggle (Fold & Tablet)
        if (totalPages > 1 && isWideScreen) {
            IconButton(onClick = { isDualPageMode = !isDualPageMode }) {
                Icon(
                    imageVector = if (isDualPageMode) Icons.AutoMirrored.Rounded.MenuBook else Icons.Rounded.AutoStories,
                    contentDescription = stringResource(if (isDualPageMode) R.string.reader_single_page else R.string.reader_dual_page_spread),
                    tint = if (isDualPageMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Flip Model Tabletop / Desk Mode Toggle
        IconButton(onClick = { forceTabletopMode = !forceTabletopMode }) {
            Icon(
                imageVector = if (isTabletopMode) Icons.Rounded.LaptopMac else Icons.Rounded.PhoneAndroid,
                contentDescription = stringResource(if (isTabletopMode) R.string.flip_fullscreen_mode else R.string.flip_tabletop_mode),
                tint = if (isTabletopMode) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = ready?.title ?: stringResource(R.string.menu_edit_pdf),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (totalPages > 0) {
                                Text(
                                    text = stringResource(R.string.editor_page_indicator, currentPageIndex + 1, totalPages),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = { handleBack() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                        }
                    },
                    actions = {
                        if (selectedPdfUri != null && totalPages > 0) {
                            if (!splitActions) EditingActions()
                            // Save Modified PDF
                            FilledTonalButton(
                                enabled = !saving && chooser == null && !isRenderingPage,
                                onClick = ::saveCopy,
                                modifier = Modifier.widthIn(max = 144.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(stringResource(R.string.save), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            }
                        }
                    }
                )
                if (splitActions && selectedPdfUri != null && totalPages > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) { EditingActions() }
                }
            }
        },
        bottomBar = {
            if (selectedPdfUri != null && totalPages > 0 && !isTabletopMode) {
                val pageLabel = if (isDualPageMode && secondaryPageBitmap != null) {
                    "${currentPageIndex + 1}-${currentPageIndex + 2} / $totalPages"
                } else {
                    "${currentPageIndex + 1} / $totalPages"
                }
                EditorBottomBar(
                    activeTool = activeTool,
                    onToolSelect = { tool ->
                        activeTool = tool
                        if (tool == EditorTool.STAMP) showStampPicker = true
                        if (tool == EditorTool.SHAPE) showShapePicker = true
                    },
                    selectedColor = selectedColor,
                    onColorClick = { showColorPicker = true },
                    currentPage = currentPageIndex,
                    totalPages = totalPages,
                    pageLabel = pageLabel,
                    onPageLabelClick = { if (totalPages > 1) showPageJumpDialog = true },
                    onPrevPage = {
                        if (isDualPageMode) {
                            currentPageIndex = (currentPageIndex - 2).coerceAtLeast(0)
                        } else {
                            if (currentPageIndex > 0) currentPageIndex--
                        }
                    },
                    onNextPage = {
                        if (isDualPageMode) {
                            if (currentPageIndex + 2 < totalPages) {
                                currentPageIndex += 2
                            } else if (currentPageIndex + 1 < totalPages) {
                                currentPageIndex++
                            }
                        } else {
                            if (currentPageIndex < totalPages - 1) currentPageIndex++
                        }
                    }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentAlignment = Alignment.Center
        ) {
            if (documentLoading) {
                CircularProgressIndicator()
            } else if (loadFailed) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.editor_load_failed_msg))
                    TextButton(onClick = { loadFailed = false; reloadTrigger++; documentLoading = true }) { Text(stringResource(R.string.action_retry)) }
                    TextButton(onClick = { pdfPickerLauncher.launch(arrayOf("application/pdf")) }) { Text(stringResource(R.string.select_pdf)) }
                }
            } else if (selectedPdfUri == null) {
                // Empty Picker View
                EmptyPdfPickerView(
                    onPickClick = { pdfPickerLauncher.launch(arrayOf("application/pdf")) }
                )
            } else if (totalPages == 0 && !isRenderingPage) {
                // File Cannot Be Opened / Access Expired
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(24.dp)
                ) {
                    Icon(
                        Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(48.dp)
                    )
                    Text(
                        text = stringResource(R.string.error_file_inaccessible),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = stringResource(R.string.desc_file_inaccessible),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = { pdfPickerLauncher.launch(arrayOf("application/pdf")) }) {
                        Icon(Icons.Rounded.FolderOpen, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.btn_select_file))
                    }
                }
            } else if (isRenderingPage || currentPageBitmap == null) {
                // Loading Page Spinner
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
                    Text(
                        text = stringResource(R.string.editor_rendering_page, currentPageIndex + 1),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (isTabletopMode && currentPageBitmap != null) {
                // Tabletop / Flex Mode (Flip Clamshell resting at 90 degrees on desk)
                Column(
                    modifier = Modifier.fillMaxSize()
                ) {
                    // Top Half: Document Preview at eye level above the horizontal hinge
                    Box(
                        modifier = Modifier
                            .weight(1.1f)
                            .fillMaxWidth()
                            .padding(12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(currentPageBitmap!!.width.toFloat() / currentPageBitmap!!.height.toFloat())
                                .shadow(8.dp, RoundedCornerShape(8.dp))
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color.White)
                        ) {
                            EditorPageCanvas(currentPageBitmap!!, currentPageIndex)
                        }
                    }

                    // Horizontal Hinge Divider & Posture Indicator
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.9f))
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                            )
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
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable(enabled = totalPages > 1) { showPageJumpDialog = true }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }

                    // Bottom Half: Desk Controller Station Flat on Table
                    Box(
                        modifier = Modifier
                            .weight(0.9f)
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.surface)
                            .padding(8.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        EditorBottomBar(
                            activeTool = activeTool,
                            onToolSelect = { tool ->
                                activeTool = tool
                                if (tool == EditorTool.STAMP) showStampPicker = true
                        if (tool == EditorTool.SHAPE) showShapePicker = true
                            },
                            selectedColor = selectedColor,
                            onColorClick = { showColorPicker = true },
                            currentPage = currentPageIndex,
                            totalPages = totalPages,
                            onPageLabelClick = { if (totalPages > 1) showPageJumpDialog = true },
                            onPrevPage = { if (currentPageIndex > 0) currentPageIndex-- },
                            onNextPage = { if (currentPageIndex < totalPages - 1) currentPageIndex++ }
                        )
                    }
                }
            } else if (isDualPageMode && secondaryPageBitmap != null) {
                // Two-Page Book Spread (Fold & Tablet)
                Row(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Left Page (Page N)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .shadow(8.dp, RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp))
                            .clip(RoundedCornerShape(topStart = 8.dp, bottomStart = 8.dp))
                            .background(Color.White),
                        contentAlignment = Alignment.Center
                    ) {
                        EditorPageCanvas(currentPageBitmap!!, currentPageIndex)
                    }

                    // Center Book Spine / Crease Gutter
                    Box(
                        modifier = Modifier
                            .width(6.dp)
                            .fillMaxHeight()
                            .background(
                                Brush.horizontalGradient(
                                    listOf(
                                        Color.Black.copy(alpha = 0.25f),
                                        Color.Black.copy(alpha = 0.04f),
                                        Color.Black.copy(alpha = 0.25f)
                                    )
                                )
                            )
                    )

                    // Right Page (Page N + 1)
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .shadow(8.dp, RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp))
                            .clip(RoundedCornerShape(topEnd = 8.dp, bottomEnd = 8.dp))
                            .background(Color.White),
                        contentAlignment = Alignment.Center
                    ) {
                        EditorPageCanvas(secondaryPageBitmap!!, currentPageIndex + 1)
                    }
                }
            } else {
                EditorPageCanvas(currentPageBitmap!!, currentPageIndex)
            }
        }
    }

    // --- ADD TEXT ANNOTATION DIALOG ---
    if (showTextDialog) {
        AlertDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text(stringResource(R.string.dialog_add_text_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = textInputContent,
                        onValueChange = { textInputContent = it },
                        placeholder = { Text(stringResource(R.string.dialog_add_text_placeholder)) },
                        singleLine = false,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )
                    Text(
                        text = "${textFontSize.toInt()} pt",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(12f, 16f, 22f, 30f).forEach { preset ->
                            FilterChip(
                                selected = kotlin.math.abs(textFontSize - preset) < 0.5f,
                                onClick = { textFontSize = preset },
                                label = { Text("${preset.toInt()}pt") },
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                    Slider(
                        value = textFontSize,
                        onValueChange = { textFontSize = it },
                        valueRange = 8f..40f,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (textInputContent.isNotBlank() && pendingTextPosition != null) {
                            val xRatio = pendingTextPosition!!.x.coerceIn(0.02f, 0.95f)
                            val yRatio = pendingTextPosition!!.y.coerceIn(0.02f, 0.95f)
                            val newTextAnn = TextAnnotation(
                                text = textInputContent.trim(),
                                xRatio = xRatio,
                                yRatio = yRatio,
                                fontSize = textFontSize,
                                textColor = selectedColor.toArgb()
                            )
                            session.addTextAnnotation(pendingTextPage, newTextAnn)
                            sessionTick++
                        }
                        textInputContent = ""
                        showTextDialog = false
                    }
                ) {
                    Text(stringResource(R.string.action_add))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTextDialog = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    // --- STAMP PICKER SHEET ---
    if (showStampPicker) {
        ModalBottomSheet(onDismissRequest = { showStampPicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = stringResource(R.string.stamps_picker_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.stamps_picker_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(StampType.values()) { stamp ->
                        OutlinedButton(
                            onClick = {
                                selectedStampType = stamp
                                customStampText = ""
                                showStampPicker = false
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selectedStampType == stamp && customStampText.isBlank()) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                            ),
                            border = ButtonDefaults.outlinedButtonBorder.copy(brush = androidx.compose.ui.graphics.SolidColor(Color(stamp.colorHex)))
                        ) {
                            Text(
                                text = stamp.text,
                                color = Color(stamp.colorHex),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                HorizontalDivider()

                Text(
                    text = stringResource(R.string.custom_stamp_label),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = customStampText,
                        onValueChange = { customStampText = it.take(80) },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.custom_stamp_placeholder)) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp)
                    )
                    Button(
                        onClick = {
                            if (customStampText.isNotBlank()) {
                                showStampPicker = false
                            }
                        },
                        enabled = customStampText.isNotBlank(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(stringResource(R.string.btn_apply_custom_stamp))
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // --- SHAPE PICKER SHEET ---
    if (showShapePicker) {
        ModalBottomSheet(onDismissRequest = { showShapePicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = stringResource(R.string.tool_shape),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = stringResource(R.string.shape_picker_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val shapes = listOf(
                        Triple(com.pdfchemy.app.logic.ShapeType.RECTANGLE, Icons.Rounded.CropSquare, stringResource(R.string.shape_rect)),
                        Triple(com.pdfchemy.app.logic.ShapeType.CIRCLE, Icons.Rounded.Circle, stringResource(R.string.shape_circle)),
                        Triple(com.pdfchemy.app.logic.ShapeType.LINE, Icons.Rounded.HorizontalRule, stringResource(R.string.shape_line)),
                        Triple(com.pdfchemy.app.logic.ShapeType.ARROW, Icons.AutoMirrored.Rounded.ArrowForward, stringResource(R.string.shape_arrow))
                    )
                    shapes.forEach { (type, icon, label) ->
                        OutlinedButton(
                            onClick = {
                                selectedShapeType = type
                                showShapePicker = false
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = if (selectedShapeType == type) MaterialTheme.colorScheme.primaryContainer else Color.Transparent
                            )
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(icon, contentDescription = label, modifier = Modifier.size(24.dp))
                                Text(label, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    // --- COLOR PICKER SHEET ---
    if (showColorPicker) {
        ModalBottomSheet(onDismissRequest = { showColorPicker = false }) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text(
                    text = stringResource(R.string.color_picker_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                val colors = listOf(
                    Color(0xFFD32F2F), // Red
                    Color(0xFF1976D2), // Blue
                    Color(0xFF388E3C), // Green
                    Color(0xFFFBC02D), // Yellow / Neon
                    Color(0xFFE91E63), // Pink
                    Color(0xFF7B1FA2), // Purple
                    Color(0xFF000000)  // Black
                )

                val colorNames = listOf(R.string.annotation_red, R.string.annotation_blue,
                    R.string.annotation_green, R.string.annotation_yellow, R.string.annotation_pink,
                    R.string.annotation_purple, R.string.annotation_black)
                Row(
                    modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    colors.forEachIndexed { index, c ->
                        val label = stringResource(colorNames[index])
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(c)
                                .semantics { contentDescription = label }
                                .selectable(selected = selectedColor == c, role = Role.RadioButton) {
                                    selectedColor = c
                                    showColorPicker = false
                                }
                                .border(
                                    width = if (selectedColor == c) 3.dp else 1.dp,
                                    color = if (selectedColor == c) MaterialTheme.colorScheme.primary else Color.LightGray,
                                    shape = CircleShape
                                )
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    listOf(3f to "3pt", 6f to "6pt", 12f to "12pt", 20f to "20pt").forEach { (presetWidth, label) ->
                        ElevatedFilterChip(
                            selected = kotlin.math.abs(strokeWidth - presetWidth) < 0.5f,
                            onClick = { strokeWidth = presetWidth },
                            label = { Text(label) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Slider(
                    value = strokeWidth,
                    onValueChange = { strokeWidth = it },
                    valueRange = 2f..28f,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(16.dp))
            }
        }
    }

    if (showPageJumpDialog && totalPages > 1) {
        PageJumpDialog(
            currentPageZeroBased = currentPageIndex,
            totalPages = totalPages,
            onDismiss = { showPageJumpDialog = false },
            onJumpToPage = { targetZeroBased ->
                showPageJumpDialog = false
                currentPageIndex = targetZeroBased.coerceIn(0, totalPages - 1)
            }
        )
    }

    if (showUnsavedDialog && ready != null) {
        AlertDialog(
            onDismissRequest = { showUnsavedDialog = false; pendingInput = null; leaveAfterSave = false },
            title = { Text(stringResource(R.string.dialog_unsaved_title)) },
            text = { Text(stringResource(R.string.dialog_unsaved_message)) },
            confirmButton = {
                Button(
                    onClick = {
                        showUnsavedDialog = false
                        saveCopy()
                    }
                ) {
                    Text(stringResource(R.string.dialog_unsaved_save))
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(
                        onClick = {
                            showUnsavedDialog = false
                            session.clear(); sessionTick++
                            val next = pendingInput; pendingInput = null
                            if (next != null) changeInput(next) else onBack()
                        }
                    ) {
                        Text(stringResource(R.string.dialog_unsaved_discard), color = MaterialTheme.colorScheme.error)
                    }
                    TextButton(onClick = { showUnsavedDialog = false; pendingInput = null; leaveAfterSave = false }) {
                        Text(stringResource(R.string.dialog_unsaved_continue))
                    }
                }
            }
        )
    }
}

private fun DrawScope.drawPathStroke(drawing: DrawingPath, canvasWidth: Float, canvasHeight: Float) {
    if (drawing.points.size < 2) return
    val stroke = androidx.compose.ui.graphics.drawscope.Stroke(
        width = drawing.strokeWidth,
        cap = androidx.compose.ui.graphics.StrokeCap.Round,
        join = androidx.compose.ui.graphics.StrokeJoin.Round
    )

    val path = androidx.compose.ui.graphics.Path()
    val p0 = drawing.points[0]
    path.moveTo(p0.x * canvasWidth, p0.y * canvasHeight)
    for (i in 1 until drawing.points.size) {
        val p = drawing.points[i]
        path.lineTo(p.x * canvasWidth, p.y * canvasHeight)
    }
    drawPath(path = path, color = Color(drawing.color), style = stroke)
}

@Composable
fun EmptyPdfPickerView(onPickClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Box(
            modifier = Modifier
                .size(84.dp)
                .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f), CircleShape),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Rounded.Draw,
                contentDescription = null,
                modifier = Modifier.size(44.dp),
                tint = MaterialTheme.colorScheme.primary
            )
        }

        Text(
            text = stringResource(R.string.editor_select_pdf_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center
        )

        Text(
            text = stringResource(R.string.editor_select_pdf_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center
        )

        Spacer(modifier = Modifier.height(8.dp))

        Button(
            onClick = onPickClick,
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 50.dp),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Icon(Icons.Rounded.FolderOpen, contentDescription = null, modifier = Modifier.size(20.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = stringResource(R.string.editor_open_pdf_btn),
                fontWeight = FontWeight.Bold,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
fun EditorBottomBar(
    activeTool: EditorTool,
    onToolSelect: (EditorTool) -> Unit,
    selectedColor: Color,
    onColorClick: () -> Unit,
    currentPage: Int,
    totalPages: Int,
    pageLabel: String = "${currentPage + 1} / $totalPages",
    onPageLabelClick: () -> Unit = {},
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.95f),
        shadowElevation = 8.dp
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            // Tools Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                EditorToolButton(
                    icon = Icons.Rounded.PanTool,
                    label = stringResource(R.string.tool_view),
                    selected = activeTool == EditorTool.VIEW,
                    onClick = { onToolSelect(EditorTool.VIEW) }
                )
                EditorToolButton(
                    icon = Icons.Rounded.Draw,
                    label = stringResource(R.string.tool_pen),
                    selected = activeTool == EditorTool.PEN,
                    onClick = { onToolSelect(EditorTool.PEN) }
                )
                EditorToolButton(
                    icon = Icons.Rounded.Highlight,
                    label = stringResource(R.string.tool_highlight),
                    selected = activeTool == EditorTool.HIGHLIGHTER,
                    onClick = { onToolSelect(EditorTool.HIGHLIGHTER) }
                )
                EditorToolButton(
                    icon = Icons.Rounded.TextFields,
                    label = stringResource(R.string.tool_text),
                    selected = activeTool == EditorTool.TEXT,
                    onClick = { onToolSelect(EditorTool.TEXT) }
                )
                EditorToolButton(
                    icon = Icons.Rounded.Approval,
                    label = stringResource(R.string.tool_stamp),
                    selected = activeTool == EditorTool.STAMP,
                    onClick = { onToolSelect(EditorTool.STAMP) }
                )
                EditorToolButton(
                    icon = Icons.Rounded.Category,
                    label = stringResource(R.string.tool_shape),
                    selected = activeTool == EditorTool.SHAPE,
                    onClick = { onToolSelect(EditorTool.SHAPE) }
                )
                EditorToolButton(
                    icon = Icons.Rounded.Security,
                    label = stringResource(R.string.tool_redact),
                    selected = activeTool == EditorTool.REDACT,
                    onClick = { onToolSelect(EditorTool.REDACT) }
                )

                // Color Picker Quick Dot
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(selectedColor)
                        .clickable(onClick = onColorClick)
                        .border(2.dp, MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f), CircleShape)
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))

            // Page Navigation Controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onPrevPage, enabled = currentPage > 0) {
                    Icon(Icons.Rounded.ChevronLeft, contentDescription = stringResource(R.string.action_prev_page))
                }

                Text(
                    text = pageLabel,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = totalPages > 1, onClick = onPageLabelClick)
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                )

                IconButton(onClick = onNextPage, enabled = currentPage < totalPages - 1) {
                    Icon(Icons.Rounded.ChevronRight, contentDescription = stringResource(R.string.action_next_page))
                }
            }
        }
    }
}

@Composable
fun EditorToolButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        colors = IconButtonDefaults.iconButtonColors(
            containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            contentColor = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
        )
    ) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(22.dp))
    }
}
