package com.pdfchemy.app.ui

import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.RotateRight
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.OrganizerPageItem
import com.pdfchemy.app.logic.OrganizerSession
import com.pdfchemy.app.logic.PageThumbnailState
import com.pdfchemy.app.logic.PdfPageOrganizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageOrganizerScreen(
    viewModel: MainViewModel,
    initialUri: Uri? = null,
    onBack: () -> Unit
) {
    SecureScreenContent()
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val coroutineScope = rememberCoroutineScope()

    val continuityUri by viewModel.continuityDocumentUri.collectAsState()
    var selectedPdfUri by remember { mutableStateOf<Uri?>(initialUri ?: continuityUri) }
    val session = remember { OrganizerSession() }
    var sessionTick by remember { mutableIntStateOf(0) }
    var isOrganizing by remember { mutableStateOf(false) }
    var savedActions by remember { mutableStateOf<List<com.pdfchemy.app.logic.PageAction>>(emptyList()) }
    var loadFailed by remember { mutableStateOf(false) }
    var showMoveDialog by remember { mutableStateOf(false) }
    var movePosition by remember { mutableStateOf("") }

    // The session is a plain model; observe its revision during composition so
    // thumbnail publication and history/page actions actually refresh the UI.
    val pageItems = remember(sessionTick) { session.pages }
    val selectedItemIndex = remember(sessionTick) { session.selectedIndex }

    if (showMoveDialog) {
        val targetPosition = movePosition.toIntOrNull()
        val validPosition = targetPosition != null && targetPosition in 1..pageItems.size
        AlertDialog(
            onDismissRequest = { showMoveDialog = false },
            title = { Text(stringResource(R.string.organizer_move_to)) },
            text = {
                OutlinedTextField(
                    value = movePosition,
                    onValueChange = { movePosition = it },
                    label = { Text(stringResource(R.string.organizer_position)) },
                    supportingText = { Text(stringResource(R.string.organizer_position_range, pageItems.size)) },
                    isError = movePosition.isNotEmpty() && !validPosition,
                    singleLine = true,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = androidx.compose.ui.text.input.KeyboardType.Number
                    )
                )
            },
            confirmButton = {
                TextButton(
                    enabled = validPosition && targetPosition != selectedItemIndex + 1,
                    onClick = {
                        if (session.moveSelectedTo(targetPosition!! - 1)) sessionTick++
                        showMoveDialog = false
                    }
                ) { Text(stringResource(R.string.organizer_move_to)) }
            },
            dismissButton = {
                TextButton(onClick = { showMoveDialog = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    DisposableEffect(Unit) {
        onDispose {
            session.pages.forEach { it.thumbnail?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() } }
        }
    }

    val latestLoad = remember { com.pdfchemy.app.logic.LatestRequest() }
    fun loadOrganizerDocument(uri: Uri) {
        val ticket = latestLoad.begin()
        selectedPdfUri = uri
        savedActions = emptyList()
        loadFailed = false
        coroutineScope.launch(Dispatchers.IO) {
            var pfd: ParcelFileDescriptor? = null
            try {
                // Clean up existing thumbnails
                withContext(Dispatchers.Main) {
                    if (!latestLoad.isCurrent(ticket)) return@withContext
                    session.pages.forEach { it.thumbnail?.let { bmp -> if (!bmp.isRecycled) bmp.recycle() } }
                    session.initialize(0)
                    sessionTick++
                }

                pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: error("File unavailable")
                val count = com.pdfchemy.app.sandbox.NativeRendererCoordinator.getPageCount(context, pfd) ?: error("Page count unavailable")
                check(count > 0)

                withContext(Dispatchers.Main) {
                    if (!latestLoad.isCurrent(ticket)) return@withContext
                    // UX-12: Initialize ALL pages with LOADING state immediately so source page identity is decoupled from preview
                    session.initialize(count)
                    savedActions = session.toPageActions()
                    sessionTick++
                }

            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { if (latestLoad.isCurrent(ticket)) loadFailed = true }
                com.pdfchemy.app.utils.AppLogger.e("Failed to load thumbnails for organizer: ${e.message}", e)
            } finally {
                try { pfd?.close() } catch (_: Throwable) {}
            }
        }
    }

    LaunchedEffect(initialUri) {
        if (initialUri != null) loadOrganizerDocument(initialUri)
    }

    LaunchedEffect(continuityUri) {
        if (initialUri == null && continuityUri != null && selectedPdfUri == continuityUri && session.pages.isEmpty()) {
            loadOrganizerDocument(continuityUri!!)
        }
    }

    val pdfPickerLauncher = rememberVanguardPdfPicker { uri -> loadOrganizerDocument(uri) }

    val draftExit = remember { DocumentDraftExit() }
    fun proceed(action: DraftExit) {
        when (action) {
            DraftExit.BACK -> onBack()
            DraftExit.OPEN_FILE -> pdfPickerLauncher.launch()
        }
    }
    fun requestExit(action: DraftExit) {
        if (!isOrganizing) draftExit.request(action, savedActions != session.toPageActions(), ::proceed)
    }
    androidx.activity.compose.BackHandler { requestExit(DraftExit.BACK) }

    val savePdfLauncher = rememberPreferredDocumentCreator("application/pdf") { destUri ->
        val uri = selectedPdfUri
        if (destUri == null || uri == null || pageItems.isEmpty()) {
            draftExit.finishSave(false)
        } else {
            val actions = session.toPageActions()
            isOrganizing = true
            coroutineScope.launch(Dispatchers.IO) {
                val success = PdfPageOrganizer.reorganizePages(context, uri, destUri, actions)
                withContext(Dispatchers.Main) {
                    isOrganizing = false
                    val unchanged = session.toPageActions() == actions
                    val next = draftExit.finishSave(success && unchanged)
                    if (success) {
                        savedActions = actions
                        viewModel.notifySuccess(
                            context.getString(R.string.title_organizer_success),
                            context.getString(R.string.desc_organizer_success),
                            destUri
                        )
                        if (unchanged) proceed(next ?: DraftExit.BACK)
                    } else {
                        viewModel.notifyError(context.getString(R.string.error_organizer_failed))
                    }
                }
            }
        }
    }

    draftExit.Confirm(
        onSave = { savePdfLauncher.launch(com.pdfchemy.app.logic.FileUtil.generateSuggestedName(context, selectedPdfUri, "organized")) },
        proceed = ::proceed
    )

    if (loadFailed) {
        AlertDialog(onDismissRequest = { loadFailed = false },
            title = { Text(stringResource(R.string.error)) },
            text = { Text(stringResource(R.string.document_load_recovery)) },
            confirmButton = { TextButton(onClick = { loadFailed = false; pdfPickerLauncher.launch() }) { Text(stringResource(R.string.select_pdf)) } })
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.menu_page_organizer), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = { requestExit(DraftExit.BACK) }, enabled = !isOrganizing) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                    }
                },
                actions = {
                    if (selectedPdfUri != null) {
                        IconButton(
                            onClick = { requestExit(DraftExit.OPEN_FILE) },
                            enabled = !isOrganizing
                        ) {
                            Icon(Icons.Rounded.FolderOpen, contentDescription = stringResource(R.string.select_pdf))
                        }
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
            if (selectedPdfUri == null) {
                // Empty State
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
                            Icon(Icons.Rounded.ViewModule, contentDescription = null, modifier = Modifier.size(46.dp), tint = MaterialTheme.colorScheme.primary)
                        }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(stringResource(R.string.organizer_headline), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.organizer_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp, start = 16.dp, end = 16.dp),
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(28.dp))
                        Button(
                            onClick = { requestExit(DraftExit.OPEN_FILE) },
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)
                        ) {
                            Icon(Icons.Rounded.Add, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.select_pdf_to_organize), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            } else if (pageItems.isEmpty()) {
                // Loading Initial Previews
                Box(modifier = Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                        shape = RoundedCornerShape(20.dp),
                        modifier = Modifier.padding(24.dp).fillMaxWidth().height(260.dp)
                    ) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 3.dp)
                            Spacer(modifier = Modifier.height(20.dp))
                            Text(
                                text = stringResource(R.string.generating_previews),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = selectedPdfUri?.lastPathSegment ?: "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            } else {
                // Global Quick Action Chips & UX-11 Incremental Undo/Redo
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = {
                            if (session.canUndo()) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                session.undo()
                                sessionTick++
                            }
                        },
                        enabled = session.canUndo()
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Undo,
                            contentDescription = stringResource(R.string.action_undo),
                            tint = if (session.canUndo()) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.5f)
                        )
                    }

                    IconButton(
                        onClick = {
                            if (session.canRedo()) {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                session.redo()
                                sessionTick++
                            }
                        },
                        enabled = session.canRedo()
                    ) {
                        Icon(
                            Icons.AutoMirrored.Rounded.Redo,
                            contentDescription = stringResource(R.string.action_redo),
                            tint = if (session.canRedo()) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.5f)
                        )
                    }

                    AssistChip(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            session.reverse()
                            sessionTick++
                        },
                        label = { Text(stringResource(R.string.action_reverse), fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(Icons.Rounded.SyncAlt, contentDescription = null, modifier = Modifier.size(14.dp))
                        }
                    )

                    AssistChip(
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            session.rotateAll()
                            sessionTick++
                        },
                        label = { Text(stringResource(R.string.action_rotate_all), fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(Icons.AutoMirrored.Rounded.RotateRight, contentDescription = null, modifier = Modifier.size(14.dp))
                        }
                    )

                    AssistChip(
                        onClick = {
                            if (session.canReset()) {
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                session.reset()
                                sessionTick++
                            }
                        },
                        enabled = session.canReset(),
                        label = { Text(stringResource(R.string.action_reset), fontSize = 11.sp) },
                        leadingIcon = {
                            Icon(Icons.Rounded.RestartAlt, contentDescription = null, modifier = Modifier.size(14.dp))
                        }
                    )

                    Spacer(modifier = Modifier.weight(1f))

                    Text(
                        text = "${pageItems.size} p.",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                // Grid of Reorderable Page Thumbnails
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = 100.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(pageItems, key = { _, item -> item.id }) { index, item ->
                        val isSelected = selectedItemIndex == index
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(0.72f)
                                .clip(RoundedCornerShape(10.dp))
                                .border(
                                    width = if (isSelected) 3.dp else 1.dp,
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Gray.copy(alpha = 0.25f),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    session.selectPage(index)
                                    sessionTick++
                                },
                            shape = RoundedCornerShape(10.dp),
                            colors = CardDefaults.cardColors(containerColor = Color.White)
                        ) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                if (item.isBlank) {
                                    // Blank Page indicator
                                    Box(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .background(Color(0xFFF0F0F0)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(stringResource(R.string.label_blank_page), fontSize = 11.sp, color = Color.Gray)
                                    }
                                } else {
                                    selectedPdfUri?.let { uri ->
                                        PdfPagePreview(uri, item.originalIndex!!, Modifier.fillMaxSize(), item.rotation)
                                    }
                                }

                                // Page Badge
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopStart)
                                        .padding(6.dp)
                                        .background(Color.Black.copy(alpha = 0.65f), CircleShape)
                                        .padding(horizontal = 7.dp, vertical = 2.dp)
                                ) {
                                    Text("${index + 1}", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }

                // Page Operation Action Bar
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.SpaceAround,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Move Left / Up
                        IconButton(
                            onClick = {
                                if (selectedItemIndex > 0) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    session.moveSelectedLeft()
                                    sessionTick++
                                }
                            },
                            enabled = selectedItemIndex > 0
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = stringResource(R.string.action_move_left))
                        }

                        // Rotate 90
                        IconButton(
                            onClick = {
                                if (selectedItemIndex in pageItems.indices) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    session.rotateSelected(90)
                                    sessionTick++
                                }
                            },
                            enabled = selectedItemIndex in pageItems.indices
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.RotateRight, contentDescription = stringResource(R.string.action_rotate_page))
                        }

                        // Duplicate
                        IconButton(
                            onClick = {
                                if (selectedItemIndex in pageItems.indices) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    session.duplicateSelected()
                                    sessionTick++
                                }
                            },
                            enabled = selectedItemIndex in pageItems.indices
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.action_duplicate_page))
                        }

                        // Insert Blank
                        IconButton(
                            onClick = {
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                session.insertBlank()
                                sessionTick++
                            }
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.NoteAdd, contentDescription = stringResource(R.string.action_insert_blank_page))
                        }

                        // Delete
                        IconButton(
                            onClick = {
                                if (selectedItemIndex in pageItems.indices && pageItems.size > 1) {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    session.deleteSelected()
                                    sessionTick++
                                }
                            },
                            enabled = selectedItemIndex in pageItems.indices && pageItems.size > 1
                        ) {
                            Icon(Icons.Rounded.Delete, contentDescription = stringResource(R.string.action_delete_page), tint = MaterialTheme.colorScheme.error)
                        }

                        // Move Right / Down
                        IconButton(
                            onClick = {
                                if (selectedItemIndex < pageItems.size - 1) {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    session.moveSelectedRight()
                                    sessionTick++
                                }
                            },
                            enabled = selectedItemIndex < pageItems.size - 1
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowForward, contentDescription = stringResource(R.string.action_move_right))
                        }
                    }
                }

                OutlinedButton(
                    onClick = {
                        movePosition = (selectedItemIndex + 1).toString()
                        showMoveDialog = true
                    },
                    enabled = selectedItemIndex in pageItems.indices && pageItems.size > 1 && !isOrganizing,
                    modifier = Modifier.fillMaxWidth()
                ) { Text(stringResource(R.string.organizer_move_to)) }

                // Save Reorganized PDF Button
                Button(
                    onClick = {
                        val suggestedName = com.pdfchemy.app.logic.FileUtil.generateSuggestedName(context, selectedPdfUri, "organized")
                        savePdfLauncher.launch(suggestedName)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .defaultMinSize(minHeight = 52.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    shape = RoundedCornerShape(14.dp),
                    enabled = pageItems.isNotEmpty() && !isOrganizing
                ) {
                    if (isOrganizing) {
                        CircularProgressIndicator(color = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(24.dp))
                    } else {
                        Icon(Icons.Rounded.CheckCircle, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            stringResource(R.string.action_save_organized_pdf, pageItems.size),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
