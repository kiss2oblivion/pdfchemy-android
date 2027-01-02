package com.pdfchemy.app.ui

import android.content.Context
import android.graphics.Color as AndroidColor
import android.net.Uri

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pdfchemy.app.R
import com.pdfchemy.app.utils.DocumentStager
import kotlinx.coroutines.isActive
import com.pdfchemy.app.logic.EditorSession
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import com.pdfchemy.app.logic.DrawingPath
import com.pdfchemy.app.logic.DrawingPoint
import com.pdfchemy.app.logic.FileUtil
import com.pdfchemy.app.logic.PageModification
import com.pdfchemy.app.logic.PdfEditor
import com.pdfchemy.app.logic.TextAnnotation
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class QuickFillTool {
    TEXT,
    CHECKMARK,
    CROSS,
    DATE,
    SIGNATURE
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QuickFillSignScreen(
    viewModel: MainViewModel,
    initialPdfUri: Uri? = null,
    onBack: () -> Unit
) {
    SecureScreenContent()
    val context = LocalContext.current
    val compact = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp < 480
    val continuityUri by viewModel.continuityDocumentUri.collectAsState()

    val entry = initialPdfUri ?: continuityUri
    val draft = remember(entry) {
        viewModel.quickFillDraft?.takeIf { it.entry == entry } ?: QuickFillDraft(entry)
    }
    DisposableEffect(draft) {
        if (viewModel.quickFillDraft !== draft) viewModel.quickFillDraft?.close()
        viewModel.quickFillDraft = draft
        onDispose {
            if (context.findActivity()?.isChangingConfigurations != true && viewModel.quickFillDraft === draft) {
                viewModel.quickFillDraft = null
                draft.close()
            }
        }
    }

    val ready = draft.ready
    val selectedPdfUri = ready?.uri
    var currentPageIndex by draft::page
    val isSaving = draft.save != null || draft.pendingExit != null
    var selectedTool by remember(ready) { mutableStateOf(QuickFillTool.TEXT) }
    var textToPlace by remember(ready) { mutableStateOf("John Doe") }
    var showTextDialog by remember(ready) { mutableStateOf(false) }
    var showSignDialog by remember(ready) { mutableStateOf(false) }
    var savedSignaturePoints by remember(ready) { mutableStateOf<List<DrawingPoint>?>(null) }

    val session = ready?.session ?: remember { EditorSession() }
    var sessionTick by remember(ready) { mutableIntStateOf(0) }
    val pageModifications = remember(ready, sessionTick) { session.getModifications() }
    var canvasSize by remember { mutableStateOf(IntSize.Zero) }
    val totalPages = ready?.pages ?: 0
    var requested by remember(draft) { mutableStateOf(entry.takeIf { ready == null }) }
    var requestFailed by remember(draft) { mutableStateOf(false) }
    var preview by remember(draft) { mutableStateOf<Pair<Int, android.graphics.Bitmap>?>(null) }
    val currentPageBitmap = preview?.takeIf { it.first == currentPageIndex }?.second
    val isRenderingPage = requested != null || (currentPageBitmap == null && !requestFailed)
    DisposableEffect(preview) {
        val image = preview?.second
        onDispose { image?.recycle() }
    }

    LaunchedEffect(draft, requested, currentPageIndex) {
        val source = requested
        requestFailed = false
        guardDocumentLoad(onFailure = {
            requestFailed = true
            requested = null
            Toast.makeText(context, context.getString(R.string.document_load_recovery), Toast.LENGTH_LONG).show()
        }) {
            if (source != null) {
                val lease = DocumentStager.stageDocumentCancellationSafe(context, source)
                val borrowed = source.takeIf { it == entry }
                var accepted = false
                try {
                    val uri = lease.document.uri
                    val count = PdfEditor.getPageCount(context, uri)
                    require(count > 0)
                    val bitmap = requireNotNull(PdfEditor.renderPageBitmap(context, uri, 0, targetWidth = 720))
                    if (!isActive || source != requested || draft.save != null) {
                        bitmap.recycle()
                        return@guardDocumentLoad
                    }
                    draft.replace(QuickFillDraft.Ready(lease, borrowed, count))
                    preview = 0 to bitmap
                    accepted = true
                    requested = null
                } finally {
                    if (!accepted) lease.discard(borrowed)
                }
            } else if (ready != null && currentPageBitmap == null) {
                val page = currentPageIndex
                val bitmap = requireNotNull(PdfEditor.renderPageBitmap(context, ready.uri, page, targetWidth = 720))
                if (isActive && page == draft.page && ready === draft.ready) preview = page to bitmap
                else bitmap.recycle()
            }
        }
    }

    val filePickerLauncher = rememberVanguardPdfPicker { uri ->
        if (draft.save == null && viewModel.quickFillDraft === draft) requested = uri
        else DocumentStager.release(uri)
    }

    val draftExit = draft.exit
    fun proceed(action: DraftExit) {
        when (action) {
            DraftExit.BACK -> onBack()
            DraftExit.OPEN_FILE -> filePickerLauncher.launch(arrayOf("application/pdf"))
        }
    }

    fun acceptDestination(operation: QuickFillDraft.Save, destUri: Uri?) {
        if (destUri == null) {
            if (operation.destination == null) draft.finish(operation, false)
        } else if (draft.save !== operation || operation.destination != null || operation.document !== draft.ready) {
            if (operation.destination != destUri) {
                com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
            }
        } else {
            val owner = operation.document
            val modifications = owner.session.getModifications()
            operation.destination = destUri
            viewModel.exportEditedPdf(
                context.applicationContext, owner.uri, destUri, modifications,
                onCancelled = { draft.finish(operation, false) }
            ) { success ->
                if (draft.save !== operation) return@exportEditedPdf
                val savedCurrentDraft = success && owner.session.getModifications() == modifications
                if (savedCurrentDraft) owner.session.markSaved()
                draft.pendingExit = draft.finish(operation, savedCurrentDraft)
                val message = if (success) R.string.quick_fill_success else R.string.error
                Toast.makeText(context.applicationContext, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    // Tie the picker to this request only. Recreating the Activity cancels an
    // unconfirmed dialog, but a handed-off export is owned by the ViewModel.
    val picking = draft.save
    if (picking != null && picking.destination == null) key(picking) {
        val launcher = rememberPreferredDocumentCreator("application/pdf") { acceptDestination(picking, it) }
        DisposableEffect(picking) {
            onDispose {
                if (picking.destination == null) draft.finish(picking, false)
            }
        }
        LaunchedEffect(picking) {
            if (draft.save === picking && picking.destination == null) {
                launcher.launch(FileUtil.generateSuggestedName(context, picking.document.uri, "filled"))
            }
        }
    }

    LaunchedEffect(draft, draft.pendingExit) {
        val action = draft.pendingExit ?: return@LaunchedEffect
        draft.pendingExit = null
        proceed(action)
    }

    fun requestExit(action: DraftExit) {
        if (draft.save == null && draft.pendingExit == null) draftExit.request(action, session.isDirty, ::proceed)
    }
    BackHandler { requestExit(DraftExit.BACK) }
    // A local function reference can compare equal across replacements despite
    // capturing the previous document. Give the button and prompt one owner.
    val saveCopy: () -> Unit = remember(draft, ready) {
        {
            if (ready != null && ready === draft.ready && draft.save == null && draft.pendingExit == null) {
                if (requested == null) draft.save = QuickFillDraft.Save(ready)
                else draftExit.finishSave(false)
            }
        }
    }
    draftExit.Confirm(onSave = saveCopy, proceed = ::proceed)

    fun addAnnotationAt(xRatio: Float, yRatio: Float) {
        if (selectedTool == QuickFillTool.SIGNATURE) {
            val sigPoints = savedSignaturePoints
            if (sigPoints.isNullOrEmpty()) {
                showSignDialog = true
            } else {
                val localizedPoints = scaleSignatureToPage(sigPoints, xRatio, yRatio)
                val drawing = DrawingPath(
                    points = localizedPoints,
                    color = AndroidColor.BLACK,
                    strokeWidth = 3f
                )
                session.addDrawing(currentPageIndex, drawing)
                sessionTick++
            }
            return
        }

        val textItem = when (selectedTool) {
            QuickFillTool.TEXT -> TextAnnotation(
                text = textToPlace,
                xRatio = xRatio.coerceIn(0f, 0.95f),
                yRatio = yRatio.coerceIn(0f, 0.95f),
                fontSize = 15f,
                textColor = AndroidColor.BLACK
            )
            QuickFillTool.CHECKMARK -> TextAnnotation(
                text = "✓",
                xRatio = xRatio.coerceIn(0f, 0.95f),
                yRatio = yRatio.coerceIn(0f, 0.95f),
                fontSize = 20f,
                textColor = AndroidColor.rgb(0, 51, 153) // Navy Blue
            )
            QuickFillTool.CROSS -> TextAnnotation(
                text = "✗",
                xRatio = xRatio.coerceIn(0f, 0.95f),
                yRatio = yRatio.coerceIn(0f, 0.95f),
                fontSize = 20f,
                textColor = AndroidColor.rgb(180, 0, 0) // Dark Red
            )
            QuickFillTool.DATE -> TextAnnotation(
                text = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date()),
                xRatio = xRatio.coerceIn(0f, 0.95f),
                yRatio = yRatio.coerceIn(0f, 0.95f),
                fontSize = 14f,
                textColor = AndroidColor.BLACK
            )
            QuickFillTool.SIGNATURE -> null
        }

        if (textItem != null) {
            session.addTextAnnotation(currentPageIndex, textItem)
            sessionTick++
        }
    }

    // Text Input Dialog
    if (showTextDialog) {
        var tempText by remember { mutableStateOf(textToPlace) }
        AlertDialog(
            onDismissRequest = { showTextDialog = false },
            title = { Text(stringResource(R.string.quick_fill_dialog_text_title)) },
            text = {
                OutlinedTextField(
                    value = tempText,
                    onValueChange = { tempText = it },
                    label = { Text(stringResource(R.string.quick_fill_dialog_text_hint)) },
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    textToPlace = tempText
                    showTextDialog = false
                }) {
                    Text(stringResource(R.string.ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { showTextDialog = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    // Quick Signature Drawing Dialog
    if (showSignDialog) {
        var signaturePoints by remember { mutableStateOf<List<DrawingPoint>>(emptyList()) }
        AlertDialog(
            onDismissRequest = { showSignDialog = false },
            title = { Text(stringResource(R.string.quick_fill_dialog_sign_title)) },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(180.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.White)
                        .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { offset ->
                                    signaturePoints = signaturePoints + DrawingPoint(offset.x / size.width, offset.y / size.height)
                                },
                                onDrag = { change, _ ->
                                    change.consume()
                                    signaturePoints = signaturePoints + DrawingPoint(change.position.x / size.width, change.position.y / size.height)
                                }
                            )
                        }
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        if (signaturePoints.size >= 2) {
                            for (i in 1 until signaturePoints.size) {
                                val p1 = signaturePoints[i - 1]
                                val p2 = signaturePoints[i]
                                drawLine(
                                    color = Color.Black,
                                    start = Offset(p1.x * size.width, p1.y * size.height),
                                    end = Offset(p2.x * size.width, p2.y * size.height),
                                    strokeWidth = 4f
                                )
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (signaturePoints.isNotEmpty()) {
                            savedSignaturePoints = signaturePoints
                            val localizedPoints = scaleSignatureToPage(signaturePoints, 0.5f, 0.7f)
                            val drawing = DrawingPath(
                                points = localizedPoints,
                                color = AndroidColor.BLACK,
                                strokeWidth = 3f
                            )
                            session.addDrawing(currentPageIndex, drawing)
                            sessionTick++
                        }
                        showSignDialog = false
                    }
                ) {
                    Text(stringResource(R.string.quick_fill_btn_place_signature))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignDialog = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    Scaffold(
        containerColor = Color.Transparent,
        topBar = {
            TopAppBar(
                title = {
                    Text(stringResource(R.string.quick_fill_title), maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent),
                navigationIcon = {
                    IconButton(onClick = { requestExit(DraftExit.BACK) }, enabled = !isSaving) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                    }
                },
                actions = {
                    if (selectedPdfUri != null) {
                        IconButton(onClick = { requestExit(DraftExit.OPEN_FILE) }, enabled = !isSaving && requested == null) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.select_pdf))
                        }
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
                        if (compact) {
                            IconButton(onClick = saveCopy, enabled = !isSaving) {
                                if (isSaving) CircularProgressIndicator(modifier = Modifier.size(16.dp))
                                else Icon(Icons.Rounded.Save, contentDescription = stringResource(R.string.quick_fill_action_save))
                            }
                        } else Button(onClick = saveCopy, enabled = !isSaving, modifier = Modifier.widthIn(max = 180.dp)) {
                            if (isSaving) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), color = MaterialTheme.colorScheme.onPrimary)
                            } else {
                                Icon(Icons.Rounded.Save, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(stringResource(R.string.quick_fill_action_save))
                            }
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (selectedPdfUri == null && requested != null) {
                CircularProgressIndicator()
            } else if (selectedPdfUri == null) {
                Box(modifier = Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Button(
                        onClick = { filePickerLauncher.launch(arrayOf("application/pdf")) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Rounded.UploadFile, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.select_pdf))
                    }
                }
            } else {
                // Tool Selector Toolbar
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(6.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FilterChip(
                            selected = selectedTool == QuickFillTool.TEXT,
                            onClick = {
                                selectedTool = QuickFillTool.TEXT
                                showTextDialog = true
                            },
                            label = { Text("T ${stringResource(R.string.quick_fill_text_tool)}") },
                            leadingIcon = { Icon(Icons.Rounded.TextFields, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        )
                        FilterChip(
                            selected = selectedTool == QuickFillTool.CHECKMARK,
                            onClick = { selectedTool = QuickFillTool.CHECKMARK },
                            label = { Text("✓") }
                        )
                        FilterChip(
                            selected = selectedTool == QuickFillTool.CROSS,
                            onClick = { selectedTool = QuickFillTool.CROSS },
                            label = { Text("✗") }
                        )
                        FilterChip(
                            selected = selectedTool == QuickFillTool.DATE,
                            onClick = { selectedTool = QuickFillTool.DATE },
                            label = { Text("📅") }
                        )
                        FilterChip(
                            selected = selectedTool == QuickFillTool.SIGNATURE,
                            onClick = {
                                selectedTool = QuickFillTool.SIGNATURE
                                showSignDialog = true
                            },
                            label = { Text("✍️ ${stringResource(R.string.quick_fill_sign_tool)}") }
                        )
                    }
                }

                Text(
                    text = stringResource(R.string.quick_fill_tap_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
                )

                // Interactive Document Canvas
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = currentPageBitmap
                    if (isRenderingPage) {
                        CircularProgressIndicator()
                    } else if (bmp == null) {
                        Text(stringResource(R.string.document_load_recovery))
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .aspectRatio(bmp.width.toFloat() / bmp.height.toFloat())
                                .clip(RoundedCornerShape(8.dp))
                                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
                                .background(Color.White)
                                .onSizeChanged { canvasSize = it }
                                .pointerInput(ready, currentPageIndex, selectedTool, textToPlace) {
                                    detectTapGestures { offset ->
                                        if (size.width > 0 && size.height > 0) {
                                            val xRatio = offset.x / size.width
                                            val yRatio = offset.y / size.height
                                            addAnnotationAt(xRatio, yRatio)
                                        }
                                    }
                                }
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = stringResource(R.string.reader_page_content_desc, currentPageIndex + 1),
                                modifier = Modifier.fillMaxSize()
                            )

                            // Render Placed Text Items & Drawings
                            val currentMod = pageModifications[currentPageIndex]
                            if (currentMod != null && canvasSize.width > 0 && canvasSize.height > 0) {
                                Canvas(modifier = Modifier.fillMaxSize()) {
                                    // Drawings
                                    for (drawing in currentMod.drawings) {
                                        if (drawing.points.size >= 2) {
                                            for (i in 1 until drawing.points.size) {
                                                val p1 = drawing.points[i - 1]
                                                val p2 = drawing.points[i]
                                                drawLine(
                                                    color = Color.Black,
                                                    start = Offset(p1.x * size.width, p1.y * size.height),
                                                    end = Offset(p2.x * size.width, p2.y * size.height),
                                                    strokeWidth = drawing.strokeWidth
                                                )
                                            }
                                        }
                                    }
                                }

                                // Overlay Text Items as interactive chips
                                for (annot in currentMod.textAnnotations) {
                                    Surface(
                                        modifier = Modifier
                                            .offset {
                                                IntOffset(
                                                    (annot.xRatio * canvasSize.width).roundToInt(),
                                                    (annot.yRatio * canvasSize.height).roundToInt()
                                                )
                                            }
                                            .clickable {
                                                // Remove on tap
                                                session.removeTextAnnotation(currentPageIndex, annot.id)
                                                sessionTick++
                                            },
                                        shape = RoundedCornerShape(4.dp),
                                        color = Color(annot.textColor).copy(alpha = 0.1f),
                                        border = androidx.compose.foundation.BorderStroke(1.dp, Color(annot.textColor).copy(alpha = 0.5f))
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = annot.text,
                                                fontSize = annot.fontSize.sp,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(annot.textColor)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.desc_delete), modifier = Modifier.size(12.dp), tint = Color.Red)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Page Navigation Bar
                var showPageJumpDialog by remember { mutableStateOf(false) }
                if (showPageJumpDialog && totalPages > 1) {
                    PageJumpDialog(
                        currentPageZeroBased = currentPageIndex,
                        totalPages = totalPages,
                        onDismiss = { showPageJumpDialog = false },
                        onJumpToPage = { targetZeroBased ->
                            currentPageIndex = targetZeroBased.coerceIn(0, totalPages - 1)
                            showPageJumpDialog = false
                        }
                    )
                }
                if (totalPages > 1) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = { if (currentPageIndex > 0) currentPageIndex-- },
                            enabled = currentPageIndex > 0
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_prev_page))
                        }

                        Text(
                            text = stringResource(R.string.reader_page_indicator, currentPageIndex + 1, totalPages),
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showPageJumpDialog = true }
                                .padding(horizontal = 12.dp, vertical = 6.dp)
                        )

                        IconButton(
                            onClick = { if (currentPageIndex < totalPages - 1) currentPageIndex++ },
                            enabled = currentPageIndex < totalPages - 1
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = stringResource(R.string.action_next_page))
                        }
                    }
                }
            }
        }
    }


}

private fun scaleSignatureToPage(
    points: List<DrawingPoint>,
    centerX: Float,
    centerY: Float,
    widthRatio: Float = 0.25f,
    heightRatio: Float = 0.08f
): List<DrawingPoint> {
    if (points.isEmpty()) return emptyList()
    val minX = points.minOf { it.x }
    val maxX = points.maxOf { it.x }
    val minY = points.minOf { it.y }
    val maxY = points.maxOf { it.y }
    val spanX = (maxX - minX).coerceAtLeast(0.001f)
    val spanY = (maxY - minY).coerceAtLeast(0.001f)

    val left = (centerX - widthRatio / 2f).coerceIn(0f, 1f - widthRatio)
    val top = (centerY - heightRatio / 2f).coerceIn(0f, 1f - heightRatio)

    return points.map { p ->
        val normX = (p.x - minX) / spanX
        val normY = (p.y - minY) / spanY
        DrawingPoint(
            x = left + normX * widthRatio,
            y = top + normY * heightRatio
        )
    }
}
