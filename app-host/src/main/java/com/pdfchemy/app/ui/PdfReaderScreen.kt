package com.pdfchemy.app.ui

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.pdfchemy.app.R
import com.pdfchemy.app.Screen
import com.pdfchemy.app.logic.BoundedPageBitmapCache
import com.pdfchemy.app.logic.ReaderAccessibilityLayout
import com.pdfchemy.app.logic.ReaderBackAction
import com.pdfchemy.app.logic.ReaderCommandAction
import com.pdfchemy.app.logic.ReaderCommandCentreCatalog
import com.pdfchemy.app.logic.ReaderControlsUiState
import com.pdfchemy.app.logic.ReaderImageBounds
import com.pdfchemy.app.logic.ReaderPagePlacement
import com.pdfchemy.app.logic.ReaderPageKey
import com.pdfchemy.app.logic.ReaderRenderGate
import com.pdfchemy.app.logic.ReaderZoomCalculator
import com.pdfchemy.app.logic.TextMatchOccurrence
import com.pdfchemy.app.logic.VanguardThreatResult
import com.pdfchemy.app.sandbox.ReaderSession
import com.pdfchemy.app.utils.DocumentIdentity
import com.pdfchemy.app.utils.DocumentStager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfReaderScreen(
    viewModel: MainViewModel,
    initialUri: Uri?,
    onBack: () -> Unit,
    onNavigateToTool: (Screen) -> Unit
) {
    val sanitizedInitial = initialUri?.takeIf { it != Uri.EMPTY } ?: viewModel.continuityDocumentUri.collectAsState().value?.takeIf { it != Uri.EMPTY }
    var documentUri by remember(sanitizedInitial) { mutableStateOf(sanitizedInitial) }
    val picker = rememberVanguardPdfPicker(
        onNavigateToUnlock = { onNavigateToTool(Screen.UnlockPdf(it)) },
        onPdfSelected = { pickedUri ->
            documentUri = pickedUri
        }
    )
    val activeUri = documentUri?.takeIf { it != Uri.EMPTY }
    if (activeUri != null) {
        key(activeUri) {
            PdfReaderDocument(
                viewModel = viewModel,
                initialUri = activeUri,
                onBack = onBack,
                onNavigateToTool = onNavigateToTool
            )
        }
    } else {
        BackHandler { onBack() }
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(R.string.select_pdf_for_reading)) },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                        }
                    }
                )
            }
        ) { padding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentAlignment = Alignment.Center
            ) {
                Button(onClick = { picker.launch() }) {
                    Icon(Icons.Rounded.PictureAsPdf, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.select_pdf_for_reading))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun PdfReaderDocument(
    viewModel: MainViewModel,
    initialUri: Uri,
    onBack: () -> Unit,
    onNavigateToTool: (Screen) -> Unit
) {
    SecureScreenContent()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val keyboardController = LocalSoftwareKeyboardController.current
    val readerPrefs = remember(context) {
        context.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
    }

    var selectedPdfUri by remember(initialUri) { mutableStateOf<Uri?>(initialUri) }
    var activeSessionLease by remember { mutableStateOf<java.io.Closeable?>(null) }
    val stagingTransferOwner = remember {
        com.pdfchemy.app.utils.ResourceTransferOwner<DocumentStager.StagedLease> {
            it.discard(initialUri)
        }
    }
    var documentId by remember { mutableStateOf("") }
    var totalPages by remember { mutableIntStateOf(0) }
    var fileName by remember { mutableStateOf("") }

    // Zoom, Pan, and Bounded Bitmap Cache state
    var scale by remember { mutableFloatStateOf(1f) }
    var offsetX by remember { mutableFloatStateOf(0f) }
    var offsetY by remember { mutableFloatStateOf(0f) }
    val zoomLayout = remember(initialUri) { ReaderZoomLayout() }
    var fitPage by rememberSaveable { mutableStateOf(readerPrefs.getBoolean("pdf_reader_fit_page", false)) }
    var pauseTiles by remember { mutableStateOf(false) }
    var activePointerCount by remember { mutableIntStateOf(0) }
    val listState = rememberLazyListState()
    var selectedPage by remember { mutableStateOf<Int?>(null) }
    val currentPage by remember(listState) {
        derivedStateOf {
            selectedPage?.takeIf { page -> listState.layoutInfo.visibleItemsInfo.any { it.index == page } }
                ?: listState.firstVisibleItemIndex
        }
    }
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect {
            if (it is DragInteraction.Start) selectedPage = null
        }
    }
    val jumpFeedback = remember { SnackbarHostState() }
    var jumpFeedbackJob by remember { mutableStateOf<Job?>(null) }
    var showTapHint by remember { mutableStateOf(false) }
    var keepScreenAwake by remember { mutableStateOf(readerPrefs.getBoolean("pdf_reader_keep_awake", false)) }
    val bitmapCache = remember(initialUri, context) {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val (maxEntries, maxBytes) = BoundedPageBitmapCache.computeAdaptiveBudget(
            maxMemoryBytes = Runtime.getRuntime().maxMemory(),
            isLowRamDevice = am?.isLowRamDevice == true
        )
        BoundedPageBitmapCache(maxEntries = maxEntries, maxBytes = maxBytes)
    }
    val renderGate = remember(initialUri) { ReaderRenderGate() }

    var session by remember(initialUri) { mutableStateOf<ReaderSession?>(null) }
    DisposableEffect(context, bitmapCache) {
        val callbacks = object : ComponentCallbacks2 {
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            override fun onLowMemory() {
                pauseTiles = true
                session?.trim()
                bitmapCache.clear()
            }
            override fun onTrimMemory(level: Int) {
                pauseTiles = true
                session?.trim()
                bitmapCache.onTrimMemory(level)
            }
        }
        context.registerComponentCallbacks(callbacks)
        onDispose {
            context.unregisterComponentCallbacks(callbacks)
        }
    }

    val restoredSearch = remember(initialUri) {
        viewModel.readerSearchSession?.takeIf { it.uri == initialUri }
    }

    // Saveable Tap-to-Reveal & Overlay Controls state
    var showControls by rememberSaveable { mutableStateOf(restoredSearch != null) }
    var isSearchMode by rememberSaveable { mutableStateOf(restoredSearch != null) }
    var showTocSheet by rememberSaveable { mutableStateOf(false) }
    var showCommandCentreSheet by rememberSaveable { mutableStateOf(false) }
    var showPageJumpDialog by rememberSaveable { mutableStateOf(false) }
    var showThumbnails by rememberSaveable { mutableStateOf(false) }
    var showSearchResults by remember { mutableStateOf(false) }
    var savedPages by remember(documentId, totalPages) {
        mutableStateOf(
            if (documentId.isNotEmpty() && totalPages > 0) {
                DocumentIdentity.getSavedBookmarks(context, documentId).filter { it in 0 until totalPages }.toSet()
            } else emptySet()
        )
    }

    fun applyControlsState(next: ReaderControlsUiState) {
        showControls = next.showControls
        isSearchMode = next.isSearchMode
        showTocSheet = next.showTocSheet
        showCommandCentreSheet = next.showCommandCentreSheet
    }

    fun currentControlsState(): ReaderControlsUiState = ReaderControlsUiState(
        showControls = showControls,
        isSearchMode = isSearchMode,
        showTocSheet = showTocSheet,
        showCommandCentreSheet = showCommandCentreSheet
    )

    // Search and TOC state
    var bookmarks by remember { mutableStateOf<List<com.pdfchemy.app.logic.OutlineBookmark>>(emptyList()) }
    var pageLabels by remember(initialUri) { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var searchQuery by rememberSaveable { mutableStateOf(restoredSearch?.query.orEmpty()) }
    var searchMatches by remember { mutableStateOf<List<TextMatchOccurrence>>(emptyList()) }
    var currentMatchIndex by rememberSaveable { mutableIntStateOf(restoredSearch?.matchIndex ?: 0) }
    var revealedMatch by remember { mutableStateOf<TextMatchOccurrence?>(null) }
    var matchRevealGeneration by remember { mutableIntStateOf(0) }
    var isSearching by remember { mutableStateOf(false) }
    var hasExecutedSearch by remember { mutableStateOf(false) }
    var hasSubmittedSearch by rememberSaveable { mutableStateOf(restoredSearch?.submitted == true) }
    var searchFailed by remember { mutableStateOf(false) }
    val searchCoordinator = remember {
        com.pdfchemy.app.logic.ReaderSearchCoordinator().also { it.onQueryChanged(searchQuery) }
    }
    DisposableEffect(searchCoordinator) {
        searchCoordinator.onStateChanged = {
            val completed = isSearching && !searchCoordinator.isSearching
            searchQuery = searchCoordinator.query
            searchMatches = searchCoordinator.matches
            if (!searchCoordinator.isSearching || searchMatches.isNotEmpty()) {
                currentMatchIndex = searchCoordinator.currentMatchIndex
            }
            isSearching = searchCoordinator.isSearching
            if (completed && searchQuery.isNotBlank() && !searchFailed) hasExecutedSearch = true
        }
        onDispose {
            searchCoordinator.onStateChanged = null
            searchCoordinator.dispose()
        }
    }

    // Display Preferences
    var isHorizontalMode by rememberSaveable {
        mutableStateOf(readerPrefs.getBoolean("pdf_reader_horizontal_scroll", false))
    }
    var isInvertColors by remember { mutableStateOf(false) }

    // Vanguard & Document Access state
    val isVanguardEnabled by viewModel.isVanguardEnabled.collectAsState()
    var showVanguardBlockedDialog by remember { mutableStateOf(false) }
    var showVanguardEncryptedDialog by remember { mutableStateOf(false) }
    var showVanguardDamagedDialog by remember { mutableStateOf(false) }
    var showAccessErrorDialog by remember { mutableStateOf(false) }
    var isVanguardScanning by remember { mutableStateOf(false) }
    var isDocumentLoading by remember(initialUri) { mutableStateOf(true) }
    var isRestoringPosition by remember(initialUri) { mutableStateOf(false) }
    val actionsEnabled = ReaderControlsUiState.canExecuteDocumentAction(
        isDocumentLoading = isDocumentLoading || isRestoringPosition,
        isVanguardScanning = isVanguardScanning,
        totalPages = totalPages
    )

    suspend fun jumpToPage(targetPage: Int, match: TextMatchOccurrence? = null) {
        if (targetPage !in 0 until totalPages) return
        val previousPage = currentPage
        val previousAnchor = listState.firstVisibleItemIndex
        val previousOffset = listState.firstVisibleItemScrollOffset
        if (targetPage == previousPage && match?.displayBounds == null) return
        jumpFeedbackJob?.cancel()
        if (targetPage != previousPage) listState.scrollToItem(targetPage)
        selectedPage = targetPage
        revealedMatch = match
        if (match != null) matchRevealGeneration++
        jumpFeedbackJob = coroutineScope.launch {
            val result = jumpFeedback.showSnackbar(
                message = context.getString(R.string.reader_jumped_to_page, targetPage + 1),
                actionLabel = context.getString(R.string.reader_back_to_page, previousPage + 1),
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) {
                revealedMatch = null
                listState.scrollToItem(previousAnchor, previousOffset)
                selectedPage = previousPage
            }
        }
    }

    fun clearSearch() {
        searchCoordinator.clear()
        hasSubmittedSearch = false
        hasExecutedSearch = false
        searchFailed = false
    }

    fun submitSearch(initialMatch: Int = 0) {
        val source = selectedPdfUri ?: return
        val query = searchQuery
        if (query.isBlank() || !actionsEnabled) return
        keyboardController?.hide()
        hasSubmittedSearch = true
        hasExecutedSearch = false
        searchFailed = false
        searchCoordinator.submitSearch(
            scope = coroutineScope,
            searchQuery = query,
            initialMatchIndex = initialMatch,
            searcher = {
                com.pdfchemy.app.logic.PdfFindAndReplaceEngine.findOccurrences(context, source, query).occurrences
            },
            onScrollToMatch = { jumpToPage(it, searchCoordinator.currentMatch) },
            onError = {
                searchFailed = true
                viewModel.notifyError(context.getString(R.string.error_search_failed_retry))
            }
        )
    }

    LaunchedEffect(actionsEnabled) {
        if (actionsEnabled && isSearchMode && hasSubmittedSearch && !isSearching && !hasExecutedSearch) {
            submitSearch(currentMatchIndex)
        }
    }

    fun launchCommandAction(action: ReaderCommandAction) {
        if (!ReaderControlsUiState.canExecuteDocumentAction(isDocumentLoading || isRestoringPosition, isVanguardScanning, totalPages)) return
        applyControlsState(currentControlsState().onDismissCommandCentre())
        val source = selectedPdfUri
        viewModel.readerSearchSession = if (isSearchMode && source != null) {
            MainViewModel.ReaderSearchSession(source, searchQuery, hasSubmittedSearch, currentMatchIndex)
        } else null
        viewModel.setContinuityUri(source)
        onNavigateToTool(ReaderCommandCentreCatalog.resolveScreen(action, source, currentPage))
    }

    BackHandler {
        val (action, nextState) = currentControlsState().resolveBackAction(ReaderZoomCalculator.isZoomed(scale))
        applyControlsState(nextState)
        when (action) {
            ReaderBackAction.CLOSE_COMMAND_CENTRE,
            ReaderBackAction.CLOSE_TOC -> Unit
            ReaderBackAction.CLOSE_SEARCH -> clearSearch()
            ReaderBackAction.RESET_ZOOM -> {
                scale = 1f
                offsetX = 0f
                offsetY = 0f
            }
            ReaderBackAction.EXIT_READER -> onBack()
        }
    }

    val isRememberPositionEnabled by viewModel.isRememberPositionEnabled.collectAsState()

    DisposableEffect(initialUri) {
        onDispose {
            renderGate.close()
            session?.close()
            bitmapCache.clear()
            stagingTransferOwner.close()
            searchCoordinator.dispose()
            activeSessionLease?.close()
            activeSessionLease = null
            selectedPdfUri?.let { uri ->
                if (viewModel.continuityDocumentUri.value != uri && viewModel.readerNavigation.readerReturnUri != uri) {
                    DocumentStager.release(uri)
                }
            }
        }
    }

    LaunchedEffect(initialUri) {
        isDocumentLoading = true
        guardDocumentLoadWithCause(onFailure = { err ->
            isVanguardScanning = false
            isDocumentLoading = false
            val failureKind = com.pdfchemy.app.utils.DocumentIdentity.classifyLoadException(err)
            if (failureKind == com.pdfchemy.app.utils.DocumentLoadFailureKind.REVOKED_OR_INACCESSIBLE) {
                viewModel.removeHistoryItem(initialUri.toString())
                showAccessErrorDialog = true
            } else {
                showVanguardDamagedDialog = true
            }
        }) {
            try {
                val stagedLease = DocumentStager.stageDocumentCancellationSafe(context, initialUri, stagingTransferOwner)
                val staged = stagedLease.document
                val stagedUri = staged.uri
                // This keyed composition owns the candidate until disposal, including
                // the encrypted/damaged handoff. Tools only see an accepted snapshot.
                activeSessionLease = stagedLease.lease
                selectedPdfUri = stagedUri
                val candidateId = withContext(Dispatchers.IO) {
                    com.pdfchemy.app.utils.DocumentIdentity.getOrMigrateDocumentId(context, initialUri, staged)
                }
                val candidateName = DocumentStager.displayName(stagedUri)?.takeIf { it.isNotBlank() }
                    ?: "Document.pdf"
                var recordHistory = false

                // Finish the single-flight startup before publishing pages or enabling tools.
                // Own the candidate before its first suspension. The renderer is
                // only bound if the independent page-count check is reached.
                val candidate = ReaderSession(context, stagedUri)
                session = candidate
                val startupResult = com.pdfchemy.app.logic.ReaderStartupCoordinator.prepare(
                    context = context,
                    uri = stagedUri,
                    isVanguardEnabled = isVanguardEnabled,
                    onVanguardScanningChanged = { isVanguardScanning = it },
                    onRecordHistory = { recordHistory = true },
                    session = candidate
                )
                ensureActive()
                showVanguardBlockedDialog = startupResult.showVanguardBlockedDialog
                showVanguardEncryptedDialog = startupResult.showVanguardEncryptedDialog
                showVanguardDamagedDialog = startupResult.showVanguardDamagedDialog
                if (startupResult.totalPages > 0) {
                    viewModel.readerSourceUri = stagedUri
                    viewModel.clearContinuityUri(stagedUri)
                    viewModel.readerNavigation.onEnterReader(stagedUri)
                    documentId = candidateId
                    fileName = candidateName
                    pageLabels = startupResult.pageLabels
                    bookmarks = startupResult.bookmarks
                    totalPages = startupResult.totalPages
                    if (recordHistory) viewModel.recordReaderHistory(initialUri, candidateName)
                    val sessionPosition = viewModel.readerPositions[initialUri.toString()]
                    val savedPos = com.pdfchemy.app.utils.DocumentIdentity.getSavedReaderPosition(context, documentId, totalPages)
                    val page = sessionPosition?.page ?: if (isRememberPositionEnabled) savedPos.pageIndex else 0
                    val offset = sessionPosition?.offset ?: if (isRememberPositionEnabled) savedPos.scrollOffsetPx else 0
                    // scrollToItem waits for the list's first layout. Show the list
                    // after worker startup, while keeping tools and persistence gated
                    // until the requested position has actually been restored.
                    isRestoringPosition = true
                    com.pdfchemy.app.logic.ReaderStartupCoordinator.publishReadyThenRestorePosition(
                        publishReady = { isDocumentLoading = false },
                        restorePosition = {
                            listState.scrollToItem(page.coerceIn(0, totalPages - 1), offset.coerceAtLeast(0))
                        },
                        onPositionRestored = { isRestoringPosition = false }
                    )
                }
            } finally {
                if (totalPages == 0) {
                    session?.close()
                    session = null
                }
                isRestoringPosition = false
                isDocumentLoading = false
            }
        }
    }

    // Observe movement away from composition. A pixel of travel should neither
    // restart the document effect nor enqueue a preferences edit.
    if (!isDocumentLoading && !isRestoringPosition && totalPages > 0) {
        val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
        DisposableEffect(listState, lifecycle, initialUri, documentId, viewModel) {
            val key = initialUri.toString()
            val id = documentId
            var saved: MainViewModel.ReaderPosition? = null
            fun position() = MainViewModel.ReaderPosition(
                listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset
            )
            fun record(value: MainViewModel.ReaderPosition, settled: Boolean) {
                viewModel.readerPositions[key] = value
                if (settled && saved != value && id.isNotEmpty() && viewModel.isRememberPositionEnabled.value) {
                    DocumentIdentity.saveReaderPosition(context, id, value.page, value.offset)
                    saved = value
                }
            }
            val updates = coroutineScope.launch {
                snapshotFlow {
                    position() to (isRememberPositionEnabled && !listState.isScrollInProgress && activePointerCount == 0)
                }.collect { (value, settled) ->
                    record(value, settled)
                }
            }
            val pause = androidx.lifecycle.LifecycleEventObserver { _, event ->
                if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) record(position(), settled = true)
            }
            lifecycle.addObserver(pause)
            onDispose {
                lifecycle.removeObserver(pause)
                updates.cancel()
                record(position(), settled = true)
            }
        }
    }

    if (showAccessErrorDialog) {
        AlertDialog(
            onDismissRequest = onBack,
            title = { Text(stringResource(R.string.vanguard_provider_error_title)) },
            text = { Text(stringResource(R.string.vanguard_provider_error_message)) },
            confirmButton = { Button(onClick = onBack) { Text(stringResource(R.string.ok)) } }
        )
        return
    }

    if (showVanguardEncryptedDialog) {
        AlertDialog(
            onDismissRequest = onBack,
            title = { Text(stringResource(R.string.vanguard_encrypted_title)) },
            text = { Text(stringResource(R.string.vanguard_encrypted_message)) },
            confirmButton = {
                Button(onClick = { onNavigateToTool(Screen.UnlockPdf(selectedPdfUri ?: initialUri)) }) {
                    Text(stringResource(R.string.vanguard_action_unlock))
                }
            },
            dismissButton = {
                TextButton(onClick = onBack) { Text(stringResource(R.string.cancel)) }
            }
        )
        return
    }

    if (showVanguardDamagedDialog) {
        AlertDialog(
            onDismissRequest = onBack,
            title = { Text(stringResource(R.string.vanguard_damaged_title)) },
            text = { Text(stringResource(R.string.vanguard_damaged_message)) },
            confirmButton = {
                Button(onClick = {
                    viewModel.setContinuityUri(selectedPdfUri ?: initialUri)
                    onNavigateToTool(Screen.RepairPdf)
                }) {
                    Text(stringResource(R.string.menu_repair_pdf))
                }
            },
            dismissButton = {
                TextButton(onClick = onBack) { Text(stringResource(R.string.cancel)) }
            }
        )
        return
    }

    if (showVanguardBlockedDialog) {
        AlertDialog(
            onDismissRequest = onBack,
            title = { Text(stringResource(R.string.vanguard_blocked_title)) },
            text = { Text(stringResource(R.string.vanguard_blocked_message)) },
            confirmButton = { Button(onClick = onBack) { Text(stringResource(R.string.ok)) } }
        )
        return
    }

    if (isVanguardScanning) {
        VanguardScanningOverlay(visible = true, fileName = selectedPdfUri?.let { DocumentStager.displayName(it) })
        return
    }

    val documentReady = !isDocumentLoading && totalPages > 0 && selectedPdfUri != null
    val immersive = !showControls && documentReady
    LaunchedEffect(immersive) {
        if (immersive && !readerPrefs.getBoolean("pdf_reader_controls_hint_seen", false)) {
            showTapHint = true
            readerPrefs.edit { putBoolean("pdf_reader_controls_hint_seen", true) }
            try {
                delay(3_500)
            } finally {
                showTapHint = false
            }
        }
    }

    val window = context.findActivity()?.window
    if (window != null && immersive) {
        DisposableEffect(window) {
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            val previousBehavior = controller.systemBarsBehavior
            val systemBars = WindowInsetsCompat.Type.statusBars() or WindowInsetsCompat.Type.navigationBars()
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(systemBars)
            onDispose {
                controller.show(systemBars)
                controller.systemBarsBehavior = previousBehavior
            }
        }
    }

    val configuration = LocalConfiguration.current
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val showNavigationInToolbar = configuration.screenWidthDp >= 400 || bookmarks.isNotEmpty()
    val stablePadding = remember(isLandscape) {
        ReaderControlsUiState.computeStableViewportPadding(isLandscape)
    }
    val barLayout = remember(configuration.screenWidthDp, isLandscape, configuration.fontScale) {
        ReaderAccessibilityLayout.computeBarLayout(
            screenWidthDp = configuration.screenWidthDp,
            isLandscape = isLandscape,
            fontScale = configuration.fontScale
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFE5E5E5)) // Neutral reading background
    ) {
        if (keepScreenAwake && documentReady) {
            // The attached view owns the request and releases it when this Reader leaves composition.
            AndroidView(
                factory = {
                    View(it).apply {
                        keepScreenOn = true
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                },
                modifier = Modifier.size(0.dp)
            )
        }
        if (isDocumentLoading || totalPages == 0) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(36.dp)
                )
            }
        } else if (totalPages > 0 && selectedPdfUri != null) {
            // Interactive Reader Surface
            val rightToLeft = LocalLayoutDirection.current == LayoutDirection.Rtl
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = { applyControlsState(currentControlsState().onCanvasTap()) },
                            onDoubleTap = { tapOffset ->
                                val result = ReaderZoomCalculator.toggleDoubleTapZoom(
                                    currentScale = scale,
                                    tapX = tapOffset.x,
                                    tapY = tapOffset.y,
                                    viewportWidth = size.width.toFloat(),
                                    viewportHeight = size.height.toFloat()
                                )
                                scale = result.scale
                                offsetX = result.offsetX
                                offsetY = result.offsetY
                            }
                        )
                    }
                    .pointerInput(isHorizontalMode, rightToLeft) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            pauseTiles = false
                            do {
                                val event = try {
                                    awaitPointerEvent()
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    activePointerCount = 0
                                    throw cancelled
                                }
                                val pressedCount = event.changes.count { it.pressed }
                                activePointerCount = pressedCount
                                val zoomChange = event.calculateZoom()
                                val panChange = event.calculatePan()
                                val shouldHandleTransform = pressedCount >= 2 ||
                                    ReaderZoomCalculator.isZoomed(scale) ||
                                    kotlin.math.abs(zoomChange - 1f) > 0.01f
                                if (shouldHandleTransform) {
                                    val focal = event.calculateCentroid(useCurrent = false)
                                    val result = ReaderZoomCalculator.applyGesture(
                                        currentScale = scale,
                                        currentOffsetX = offsetX,
                                        currentOffsetY = offsetY,
                                        zoomChange = zoomChange,
                                        panX = panChange.x,
                                        panY = panChange.y,
                                        viewportWidth = size.width.toFloat(),
                                        viewportHeight = size.height.toFloat(),
                                        focalX = if (focal.isSpecified) focal.x else size.width * .5f,
                                        focalY = if (focal.isSpecified) focal.y else size.height * .5f
                                    )
                                    scale = result.scale
                                    offsetX = result.offsetX
                                    offsetY = result.offsetY
                                    val scrollDelta = if (isHorizontalMode) {
                                        if (rightToLeft) -result.horizontalScrollDelta else result.horizontalScrollDelta
                                    } else result.verticalScrollDelta
                                    if (scrollDelta != 0f) {
                                        selectedPage = null
                                        coroutineScope.launch {
                                            listState.scrollBy(scrollDelta)
                                        }
                                    }
                                    event.changes.forEach { change ->
                                        if (change.positionChanged()) {
                                            change.consume()
                                        }
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                            activePointerCount = 0
                        }
                    }
            ) {
                ReaderPageList(
                    horizontal = isHorizontalMode,
                    state = listState,
                    userScrollEnabled = ReaderZoomCalculator.isNativeScrollEnabled(scale, activePointerCount),
                    contentPadding = if (immersive) PaddingValues(0.dp) else PaddingValues(
                        top = stablePadding.topDp.dp,
                        bottom = stablePadding.bottomDp.dp,
                        start = stablePadding.horizontalDp.dp,
                        end = stablePadding.horizontalDp.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offsetX
                            translationY = offsetY
                        }
                        .onPlaced { zoomLayout.viewport = it }
                ) {
                    items(totalPages, key = { it }) { index ->
                        val priority by remember(index, listState) {
                            derivedStateOf {
                                val current = selectedPage?.takeIf { target ->
                                    listState.layoutInfo.visibleItemsInfo.any { it.index == target }
                                } ?: listState.firstVisibleItemIndex
                                when {
                                    index == current -> 0
                                    listState.layoutInfo.visibleItemsInfo.any { it.index == index } -> 1
                                    kotlin.math.abs(index - current) == 1 -> 2
                                    else -> -1
                                }
                            }
                        }
                        PdfReaderPageItem(
                            context = context,
                            priority = priority,
                            onPagePlaced = if (priority != 0) null else { coords, bounds ->
                                val viewport = zoomLayout.viewport
                                if (viewport != null && viewport.isAttached && coords.isAttached) {
                                    val origin = viewport.localPositionOf(coords, Offset.Zero)
                                    val placed = ReaderPagePlacement(
                                        index, viewport.size.width, viewport.size.height,
                                        bounds.copy(x = origin.x + bounds.x, y = origin.y + bounds.y)
                                    )
                                    val previous = zoomLayout.last
                                    zoomLayout.last = placed
                                    if (previous != null) {
                                        placed.resizeFrom(previous, scale, offsetX, offsetY)?.let {
                                            offsetX = it.offsetX
                                            offsetY = it.offsetY
                                        }
                                    }
                                }
                            },
                            zoomView = when {
                                priority !in 0..1 || pauseTiles || activePointerCount > 1 ||
                                    !ReaderZoomCalculator.isZoomed(scale) -> null
                                // The layer moves the whole page, including its current tiles.
                                // Sample the new viewport once the pointer is released.
                                activePointerCount == 1 -> ReaderZoomView(scale, 0f, 0f, panning = true)
                                else -> ReaderZoomView(scale, offsetX, offsetY)
                            },
                            session = requireNotNull(session),
                            pageIndex = index,
                            fitPage = fitPage,
                            bitmapCache = bitmapCache,
                            renderGate = renderGate,
                            invertColors = isInvertColors,
                            activeMatch = revealedMatch?.takeIf {
                                isSearchMode && it.pageIndex == index && it === searchMatches.getOrNull(currentMatchIndex)
                            },
                            matchRevealGeneration = if (revealedMatch?.pageIndex == index) matchRevealGeneration else 0,
                            modifier = if (isHorizontalMode) Modifier.fillParentMaxWidth() else Modifier.fillMaxWidth()
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = immersive && showTapHint,
            modifier = Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(24.dp)
        ) {
            Surface(shape = RoundedCornerShape(20.dp), tonalElevation = 6.dp) {
                Text(
                    stringResource(R.string.reader_tap_to_show_controls),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                )
            }
        }

        SnackbarHost(
            hostState = jumpFeedback,
            modifier = Modifier.align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = if (showControls) 120.dp else 80.dp, start = 12.dp, end = 12.dp)
        )

        // Non-intrusive floating page badge when controls are hidden in reading mode
        val currentPageOneBased = currentPage + 1
        val currentPageLabel = pageLabels[currentPage]
        val fullPageIndicatorText = if (currentPageLabel != null) {
            stringResource(R.string.reader_page_label_indicator, currentPageLabel, currentPageOneBased, totalPages)
        } else stringResource(R.string.reader_page_indicator, currentPageOneBased, totalPages)
        AnimatedVisibility(
            visible = !showControls && !isDocumentLoading && totalPages > 0,
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = 24.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                tonalElevation = 4.dp,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics(mergeDescendants = true) {
                        contentDescription = fullPageIndicatorText
                    }
                    .combinedClickable(
                        role = Role.Button,
                        onClickLabel = stringResource(R.string.reader_show_controls),
                        onLongClickLabel = stringResource(R.string.reader_go_to_page),
                        onLongClick = if (actionsEnabled && totalPages > 1) {
                            { showPageJumpDialog = true }
                        } else null,
                        onClick = { applyControlsState(currentControlsState().onCanvasTap()) }
                    )
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text(
                        text = currentPageLabel ?: stringResource(R.string.reader_page_badge_compact, currentPageOneBased, totalPages),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1
                    )
                }
            }
        }

        // Quick zoom reset pill when zoomed in
        val resetZoomLabel = stringResource(R.string.reader_reset_zoom_fmt, scale)
        AnimatedVisibility(
            visible = ReaderZoomCalculator.isZoomed(scale),
            enter = fadeIn(tween(180)),
            exit = fadeOut(tween(180)),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .navigationBarsPadding()
                .padding(start = 16.dp, bottom = if (showControls) 132.dp else 24.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.primaryContainer,
                tonalElevation = 4.dp,
                shadowElevation = 4.dp,
                modifier = Modifier
                    .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                    .semantics(mergeDescendants = true) {
                        contentDescription = resetZoomLabel
                        role = Role.Button
                    }
                    .clickable {
                        scale = 1f
                        offsetX = 0f
                        offsetY = 0f
                    }
            ) {
                Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text(
                        text = resetZoomLabel,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        maxLines = 1
                    )
                }
            }
        }

        // Top AppBar Command Centre
        AnimatedVisibility(
            visible = showControls,
            enter = slideInVertically(initialOffsetY = { -it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { -it }) + fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter)
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
            TopAppBar(
                title = {
                    Text(
                        text = fileName,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.desc_back)
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            fitPage = !fitPage
                            readerPrefs.edit { putBoolean("pdf_reader_fit_page", fitPage) }
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        },
                        enabled = actionsEnabled
                    ) {
                        Icon(
                            imageVector = if (fitPage) Icons.Rounded.FitScreen else Icons.Rounded.Fullscreen,
                            contentDescription = stringResource(
                                if (fitPage) R.string.reader_fit_width else R.string.reader_fit_page
                            )
                        )
                    }
                    IconButton(
                        onClick = {
                            if (isSearchMode) clearSearch()
                            applyControlsState(currentControlsState().onToggleSearch())
                        },
                        enabled = actionsEnabled
                    ) {
                        Icon(Icons.Rounded.Search, contentDescription = stringResource(R.string.reader_action_search))
                    }
                    if (showNavigationInToolbar) {
                        IconButton(
                            onClick = { applyControlsState(currentControlsState().onOpenToc()) },
                            enabled = actionsEnabled
                        ) {
                            Icon(Icons.Rounded.Bookmark, contentDescription = stringResource(R.string.reader_navigation_title))
                        }
                    }
                    var overflowExpanded by remember { mutableStateOf(false) }
                    IconButton(onClick = { overflowExpanded = true }) {
                        Icon(Icons.Rounded.MoreVert, contentDescription = stringResource(R.string.desc_more_options))
                    }
                    DropdownMenu(expanded = overflowExpanded, onDismissRequest = { overflowExpanded = false }) {
                        if (!showNavigationInToolbar) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.reader_navigation_title)) },
                                enabled = actionsEnabled,
                                onClick = {
                                    overflowExpanded = false
                                    applyControlsState(currentControlsState().onOpenToc())
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(if (isHorizontalMode) R.string.reader_vertical_scroll else R.string.reader_horizontal_scroll)) },
                            onClick = {
                                isHorizontalMode = !isHorizontalMode
                                readerPrefs.edit { putBoolean("pdf_reader_horizontal_scroll", isHorizontalMode) }
                                overflowExpanded = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(if (isInvertColors) R.string.reader_normal_colors else R.string.reader_invert_colors)) },
                            onClick = { isInvertColors = !isInvertColors; overflowExpanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.reader_keep_screen_awake)) },
                            trailingIcon = { Switch(checked = keepScreenAwake, onCheckedChange = null) },
                            modifier = Modifier.semantics {
                                role = Role.Switch
                                toggleableState = if (keepScreenAwake) ToggleableState.On else ToggleableState.Off
                            },
                            onClick = {
                                keepScreenAwake = !keepScreenAwake
                                readerPrefs.edit { putBoolean("pdf_reader_keep_awake", keepScreenAwake) }
                                overflowExpanded = false
                            }
                        )
                    }
                    IconButton(
                        onClick = { launchCommandAction(ReaderCommandAction.REFLOW_READER) },
                        enabled = actionsEnabled
                    ) {
                        Icon(Icons.AutoMirrored.Rounded.MenuBook, contentDescription = stringResource(R.string.menu_reflow_reader))
                    }
                    IconButton(
                        onClick = { launchCommandAction(ReaderCommandAction.EDIT_ANNOTATE) },
                        enabled = actionsEnabled
                    ) {
                        Icon(Icons.Rounded.Edit, contentDescription = stringResource(R.string.menu_edit_pdf))
                    }
                    IconButton(
                        onClick = {
                            val targetUri = selectedPdfUri ?: initialUri
                            coroutineScope.launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
                                try {
                                    com.pdfchemy.app.logic.ShareUtil.shareFilesAsync(context, listOf(targetUri),
                                        fileName.ifBlank { context.getString(R.string.share) })
                                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                                catch (_: Exception) { viewModel.notifyError(context.getString(R.string.error_no_sharing_app)) }
                            }
                        },
                        enabled = actionsEnabled
                    ) {
                        Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.share))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f)
                )
            )
            AnimatedVisibility(visible = isSearchMode) {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    tonalElevation = 4.dp
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = searchQuery,
                                onValueChange = {
                                    searchCoordinator.onQueryChanged(it)
                                    hasSubmittedSearch = false
                                    hasExecutedSearch = false
                                    searchFailed = false
                                },
                                modifier = Modifier.weight(1f),
                                placeholder = { Text(stringResource(R.string.reader_search_hint)) },
                                singleLine = true,
                                trailingIcon = {
                                    if (searchQuery.isNotEmpty()) {
                                        Row {
                                            IconButton(
                                                onClick = { submitSearch() },
                                                enabled = actionsEnabled && searchQuery.isNotBlank()
                                            ) {
                                                Icon(Icons.Rounded.Search, contentDescription = stringResource(R.string.reader_submit_search))
                                            }
                                            IconButton(onClick = ::clearSearch) {
                                                Icon(
                                                    Icons.Rounded.Close,
                                                    contentDescription = stringResource(R.string.reader_action_clear_search)
                                                )
                                            }
                                        }
                                    }
                                },
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search),
                                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { submitSearch() })
                            )
                            if (isSearching) {
                                CircularProgressIndicator(modifier = Modifier.padding(start = 12.dp).size(24.dp))
                            } else if (searchMatches.isNotEmpty()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(onClick = { showSearchResults = true }) {
                                        val resultsLabel = stringResource(R.string.reader_search_results)
                                        Text(
                                            text = "${currentMatchIndex + 1}/${searchMatches.size}",
                                            style = MaterialTheme.typography.labelMedium,
                                            modifier = Modifier.semantics { contentDescription = resultsLabel }
                                        )
                                    }
                                    IconButton(onClick = {
                                        searchCoordinator.previousMatch { page ->
                                            val match = searchCoordinator.currentMatch
                                            coroutineScope.launch { jumpToPage(page, match) }
                                        }
                                    }) {
                                        Icon(
                                            Icons.Rounded.KeyboardArrowUp,
                                            contentDescription = stringResource(R.string.previous_match)
                                        )
                                    }
                                    IconButton(onClick = {
                                        searchCoordinator.nextMatch { page ->
                                            val match = searchCoordinator.currentMatch
                                            coroutineScope.launch { jumpToPage(page, match) }
                                        }
                                    }) {
                                        Icon(
                                            Icons.Rounded.KeyboardArrowDown,
                                            contentDescription = stringResource(R.string.next_match)
                                        )
                                    }
                                }
                            }
                        }
                        if (!isSearching && hasExecutedSearch && searchQuery.isNotBlank() && searchMatches.isEmpty()) {
                            Text(
                                text = stringResource(R.string.reader_search_no_matches),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 6.dp, start = 4.dp)
                            )
                        }
                    }
                }
            }
            }
        }

        // Bottom AppBar Command Centre (Document Continuity Tools)
        AnimatedVisibility(
            visible = showControls,
            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Surface(
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                tonalElevation = 8.dp,
                shadowElevation = 8.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .navigationBarsPadding()
                        .padding(
                            horizontal = barLayout.horizontalPaddingDp.dp,
                            vertical = barLayout.verticalPaddingDp.dp
                        )
                ) {
                    Text(
                        text = fullPageIndicatorText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .align(Alignment.CenterHorizontally)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = actionsEnabled && totalPages > 1) {
                                showPageJumpDialog = true
                            }
                            .padding(
                                horizontal = 10.dp,
                                vertical = if (barLayout.compactLandscape) 2.dp else 4.dp
                            )
                            .padding(bottom = if (barLayout.compactLandscape) 2.dp else 4.dp)
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ContinuityToolButton(
                            icon = Icons.Rounded.Compress,
                            label = stringResource(R.string.menu_compress),
                            enabled = actionsEnabled,
                            onClick = { launchCommandAction(ReaderCommandAction.COMPRESS) }
                        )
                        ContinuityToolButton(
                            icon = Icons.Rounded.DocumentScanner,
                            label = stringResource(R.string.menu_ocr_pdf),
                            enabled = actionsEnabled,
                            onClick = { launchCommandAction(ReaderCommandAction.OCR_SEARCHABLE) }
                        )
                        ContinuityToolButton(
                            icon = Icons.Rounded.Draw,
                            label = stringResource(R.string.menu_sign_pdf),
                            enabled = actionsEnabled,
                            onClick = { launchCommandAction(ReaderCommandAction.SIGN_PDF) }
                        )
                        ContinuityToolButton(
                            icon = Icons.Rounded.Security,
                            label = stringResource(R.string.menu_protect_pdf),
                            enabled = actionsEnabled,
                            onClick = { launchCommandAction(ReaderCommandAction.PROTECT_ENCRYPT) }
                        )
                        ContinuityToolButton(
                            icon = Icons.Rounded.Apps,
                            label = stringResource(R.string.menu_more_tools),
                            enabled = actionsEnabled,
                            onClick = { applyControlsState(currentControlsState().onOpenCommandCentre()) }
                        )
                    }
                }
            }
        }

        if (showCommandCentreSheet) {
            ModalBottomSheet(
                onDismissRequest = { applyControlsState(currentControlsState().onDismissCommandCentre()) }
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.menu_more_tools),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(bottom = 12.dp)
                    )
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 420.dp)
                    ) {
                        items(ReaderCommandCentreCatalog.allSheetActions) { action ->
                            val (icon, titleRes) = readerCommandPresentation(action)
                            ListItem(
                                leadingContent = {
                                    Icon(
                                        imageVector = icon,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary
                                    )
                                },
                                headlineContent = {
                                    Text(
                                        text = stringResource(titleRes),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                },
                                modifier = Modifier
                                    .defaultMinSize(minHeight = 48.dp)
                                    .clickable(enabled = actionsEnabled) { launchCommandAction(action) }
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                }
            }
        }

        if (showTocSheet && actionsEnabled) {
            ReaderNavigationSheet(
                savedPages = savedPages,
                outline = bookmarks,
                currentPage = currentPage,
                canSavePage = actionsEnabled && documentId.isNotEmpty(),
                onDismiss = { applyControlsState(currentControlsState().onDismissToc()) },
                onToggleSavedPage = {
                    val updated = if (currentPage in savedPages) savedPages - currentPage else savedPages + currentPage
                    DocumentIdentity.saveBookmarks(context, documentId, updated)
                    savedPages = updated
                },
                onSelectPage = { page ->
                    applyControlsState(currentControlsState().onDismissToc())
                    coroutineScope.launch { jumpToPage(page) }
                }
            )
        }

        val previewUri = selectedPdfUri
        if (showThumbnails && actionsEnabled && previewUri != null && totalPages > 1) {
            ReaderThumbnailSheet(
                uri = previewUri,
                pageCount = totalPages,
                currentPage = currentPage,
                onDismiss = { showThumbnails = false },
                onEnterPageNumber = {
                    showThumbnails = false
                    showPageJumpDialog = true
                },
                onSelectPage = { page ->
                    showThumbnails = false
                    coroutineScope.launch { jumpToPage(page) }
                }
            )
        }

        if (showSearchResults && isSearchMode && searchMatches.isNotEmpty()) {
            ReaderSearchResultsSheet(
                matches = searchMatches,
                selectedIndex = currentMatchIndex,
                onDismiss = { showSearchResults = false },
                onSelectMatch = { index ->
                    showSearchResults = false
                    searchCoordinator.selectMatch(index) { page ->
                        val match = searchCoordinator.currentMatch
                        coroutineScope.launch { jumpToPage(page, match) }
                    }
                }
            )
        }

        if (showPageJumpDialog && totalPages > 1) {
            PageJumpDialog(
                currentPageZeroBased = currentPage,
                totalPages = totalPages,
                pageLabels = pageLabels,
                onDismiss = { showPageJumpDialog = false },
                onBrowsePages = {
                    showPageJumpDialog = false
                    showThumbnails = true
                },
                onJumpToPage = { targetZeroBased ->
                    showPageJumpDialog = false
                    coroutineScope.launch {
                        jumpToPage(targetZeroBased)
                    }
                }
            )
        }
    }
}

@Composable
internal fun PageJumpDialog(
    currentPageZeroBased: Int,
    totalPages: Int,
    onDismiss: () -> Unit,
    onBrowsePages: (() -> Unit)? = null,
    pageLabels: Map<Int, String> = emptyMap(),
    onJumpToPage: (Int) -> Unit
) {
    var pageInput by remember(currentPageZeroBased, totalPages) {
        mutableStateOf(pageLabels[currentPageZeroBased] ?: (currentPageZeroBased + 1).coerceIn(1, totalPages).toString())
    }
    val input = pageInput.trim()
    val matchingLabels = if (input.startsWith('#')) emptyList() else {
        pageLabels.entries.filter { it.value.equals(input, ignoreCase = true) }
    }
    val parsedPage = when {
        matchingLabels.size == 1 -> matchingLabels.first().key
        matchingLabels.isNotEmpty() -> null
        else -> input.removePrefix("#").toIntOrNull()?.takeIf { it in 1..totalPages }?.minus(1)
    }
    val isValid = parsedPage != null

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "${stringResource(R.string.visual_page_number, (currentPageZeroBased + 1).coerceIn(1, totalPages))} (1–$totalPages)",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = pageInput,
                    onValueChange = { next ->
                        if (pageLabels.isNotEmpty() && next.length <= 64 || next.length <= 6 && next.all { it.isDigit() }) {
                            pageInput = next
                        }
                    },
                    label = { Text("1 – $totalPages") },
                    supportingText = if (pageLabels.isNotEmpty()) {
                        { Text(stringResource(R.string.reader_page_label_jump_hint)) }
                    } else null,
                    singleLine = true,
                    isError = pageInput.isNotBlank() && !isValid,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                        keyboardType = if (pageLabels.isNotEmpty()) androidx.compose.ui.text.input.KeyboardType.Text
                            else androidx.compose.ui.text.input.KeyboardType.Number,
                        imeAction = androidx.compose.ui.text.input.ImeAction.Go
                    ),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(
                        onGo = {
                            parsedPage?.let(onJumpToPage)
                        }
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                if (onBrowsePages != null) {
                    TextButton(onClick = onBrowsePages) {
                        Text(stringResource(R.string.reader_page_thumbnails))
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { onJumpToPage(0) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("1")
                    }
                    if (totalPages >= 4) {
                        val midPage = (totalPages + 1) / 2
                        OutlinedButton(
                            onClick = { onJumpToPage(midPage - 1) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("$midPage")
                        }
                    }
                    OutlinedButton(
                        onClick = { onJumpToPage(totalPages - 1) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("$totalPages")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    parsedPage?.let(onJumpToPage)
                },
                enabled = isValid
            ) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

private fun readerCommandPresentation(
    action: ReaderCommandAction
): Pair<androidx.compose.ui.graphics.vector.ImageVector, Int> {
    return when (action) {
        ReaderCommandAction.EDIT_ANNOTATE -> Icons.Rounded.Edit to R.string.menu_edit_pdf
        ReaderCommandAction.REFLOW_READER -> Icons.AutoMirrored.Rounded.MenuBook to R.string.menu_reflow_reader
        ReaderCommandAction.COMPRESS -> Icons.Rounded.Compress to R.string.menu_compress
        ReaderCommandAction.OCR_SEARCHABLE -> Icons.Rounded.DocumentScanner to R.string.menu_ocr_pdf
        ReaderCommandAction.SIGN_PDF -> Icons.Rounded.Draw to R.string.menu_sign_pdf
        ReaderCommandAction.PROTECT_ENCRYPT -> Icons.Rounded.Security to R.string.menu_protect_pdf
        ReaderCommandAction.SPLIT -> Icons.AutoMirrored.Rounded.CallSplit to R.string.menu_split
        ReaderCommandAction.PAGE_ORGANIZER -> Icons.Rounded.ViewModule to R.string.menu_page_organizer
        ReaderCommandAction.ROTATE_PAGES -> Icons.AutoMirrored.Rounded.RotateRight to R.string.menu_rotate_pages
        ReaderCommandAction.DELETE_PAGES -> Icons.Rounded.Delete to R.string.menu_delete_pages
        ReaderCommandAction.FILL_FORM -> Icons.Rounded.DynamicForm to R.string.menu_fill_form
        ReaderCommandAction.QUICK_FILL_SIGN -> Icons.Rounded.Draw to R.string.menu_quick_fill_sign
        ReaderCommandAction.EXTRACT_TABLES -> Icons.Rounded.TableChart to R.string.table_extractor_title
        ReaderCommandAction.EXPORT_OFFICE -> Icons.Rounded.Description to R.string.title_office_exporter
        ReaderCommandAction.REDACT -> Icons.Rounded.VisibilityOff to R.string.menu_redaction_studio
        ReaderCommandAction.WATERMARK -> Icons.AutoMirrored.Rounded.BrandingWatermark to R.string.menu_watermark_pdf
        ReaderCommandAction.PAGE_NUMBERS -> Icons.Rounded.Numbers to R.string.menu_page_number_pdf
    }
}

@Composable
fun ContinuityToolButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .defaultMinSize(
                minWidth = ReaderAccessibilityLayout.MIN_TOUCH_TARGET_DP.dp,
                minHeight = ReaderAccessibilityLayout.MIN_TOUCH_TARGET_DP.dp
            )
            .semantics(mergeDescendants = true) {
                contentDescription = label
                role = Role.Button
            }
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp)
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

private fun readerImageBounds(size: IntSize, bitmap: Bitmap, scale: ContentScale): ReaderImageBounds {
    val bitmapSize = Size(bitmap.width.toFloat(), bitmap.height.toFloat())
    val viewSize = Size(size.width.toFloat(), size.height.toFloat())
    val factor = scale.computeScaleFactor(bitmapSize, viewSize)
    val w = bitmapSize.width * factor.scaleX
    val h = bitmapSize.height * factor.scaleY
    return ReaderImageBounds((viewSize.width - w) / 2, (viewSize.height - h) / 2, w, h)
}

private class ReaderZoomLayout {
    var viewport: LayoutCoordinates? = null
    var last: ReaderPagePlacement? = null
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PdfReaderPageItem(
    context: Context,
    session: ReaderSession,
    pageIndex: Int,
    priority: Int = 0,
    fitPage: Boolean = false,
    bitmapCache: BoundedPageBitmapCache,
    renderGate: ReaderRenderGate,
    invertColors: Boolean = false,
    modifier: Modifier = Modifier.fillMaxWidth(),
    activeMatch: TextMatchOccurrence? = null,
    matchRevealGeneration: Int = 0,
    zoomView: ReaderZoomView? = null,
    onPagePlaced: ((LayoutCoordinates, ReaderImageBounds) -> Unit)? = null
) {
    val uri = session.uri
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val targetWidth = remember(configuration.screenWidthDp, configuration.densityDpi, fitPage) {
        val baseWidth = context.resources.displayMetrics.widthPixels.coerceAtLeast(360)
        if (fitPage) baseWidth else (baseWidth * 1.35f).toInt()
    }
    val pageKey = remember(uri, pageIndex, targetWidth, fitPage) {
        ReaderPageKey(uri.toString(), pageIndex, targetWidth, fitPage)
    }
    var bitmap by remember(pageKey) { mutableStateOf<Bitmap?>(null) }
    var renderFailed by remember(pageKey) { mutableStateOf(false) }
    var retryAttempt by remember(pageKey) { mutableIntStateOf(0) }
    DisposableEffect(pageKey) {
        val cached = bitmapCache.acquire(pageKey)
        if (cached != null) {
            bitmap = cached
            renderFailed = false
        }
        onDispose {
            renderGate.cancelPage(pageIndex)
            bitmapCache.release(bitmap)
            bitmap = null
        }
    }

    LaunchedEffect(pageKey, retryAttempt, priority >= 0) {
        if (bitmap != null && !bitmap!!.isRecycled) return@LaunchedEffect
        if (priority < 0) return@LaunchedEffect
        // Let the current page take the serial permit before visible neighbours.
        if (priority > 0) kotlinx.coroutines.delay(if (priority == 1) 32L else 120L)
        renderFailed = false
        val token = renderGate.beginRender(pageIndex)
        if (token < 0L) return@LaunchedEffect
        var rendered: Bitmap? = null
        val bitmapTransferOwner = com.pdfchemy.app.utils.ResourceTransferOwner<Bitmap> {
            if (!it.isRecycled) it.recycle()
        }
        var reservation: BoundedPageBitmapCache.FrameReservation? = null
        try {
            if (!renderGate.isCurrent(pageIndex, token)) return@LaunchedEffect
            val frame = bitmapCache.reserveFrame(targetWidth.toLong() * 2048 * 4)
            reservation = frame
            rendered = session.render(pageIndex, targetWidth, bitmapTransferOwner, frame.bytes)
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            if (rendered != null && renderGate.isCurrent(pageIndex, token)) {
                bitmap = frame.publish(pageKey, rendered)
                rendered = null
                renderFailed = false
            } else if (renderGate.isCurrent(pageIndex, token)) {
                renderFailed = true
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            bitmapTransferOwner.discard()
            throw cancelled
        } catch (_: Exception) {
            bitmapTransferOwner.discard()
            if (renderGate.isCurrent(pageIndex, token)) renderFailed = true
        } finally {
            bitmapTransferOwner.close()
            reservation?.close()
            rendered?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    val maxPageHeightDp = with(LocalDensity.current) {
        (context.resources.displayMetrics.heightPixels * 0.82f).toDp()
    }

    Box(
        modifier = modifier
            .then(if (fitPage) Modifier.heightIn(max = maxPageHeightDp) else Modifier.wrapContentHeight())
            .shadow(4.dp, RoundedCornerShape(4.dp))
            .background(Color.White)
            .clip(RoundedCornerShape(4.dp)),
        contentAlignment = Alignment.Center
    ) {
        val activeBitmap = bitmap?.takeIf { !it.isRecycled }
        if (activeBitmap != null) {
            val colorFilter = if (invertColors) {
                androidx.compose.ui.graphics.ColorFilter.colorMatrix(
                    androidx.compose.ui.graphics.ColorMatrix(floatArrayOf(
                        -1f, 0f, 0f, 0f, 255f,
                        0f, -1f, 0f, 0f, 255f,
                        0f, 0f, -1f, 0f, 255f,
                        0f, 0f, 0f, 1f, 0f
                    ))
                )
            } else null
            val contentScale = if (fitPage) ContentScale.Fit else ContentScale.FillWidth
            val matchBounds = activeMatch?.displayBounds
            val matchRequester = remember { BringIntoViewRequester() }
            var imageSize by remember { mutableStateOf(IntSize.Zero) }
            var coordinates by remember(pageKey) { mutableStateOf<LayoutCoordinates?>(null) }
            var visible by remember(pageKey) { mutableStateOf<Rect?>(null) }
            LaunchedEffect(zoomView, imageSize) {
                if (zoomView?.panning == true) return@LaunchedEffect
                if (zoomView != null) {
                    // A graphics-layer transform need not trigger another layout pass.
                    withFrameNanos { }
                    visible = coordinates?.visibleLocalBounds()
                } else visible = null
            }
            val image = remember(imageSize, activeBitmap, contentScale) {
                if (imageSize == IntSize.Zero) null else readerImageBounds(imageSize, activeBitmap, contentScale)
            }
            val tiles = readerTiles(session, pageKey, bitmapCache, zoomView, image, visible, invertColors)
            val highlight = remember(matchBounds, image) {
                if (matchBounds == null || image == null) null else Rect(
                    image.x + matchBounds.left * image.width,
                    image.y + matchBounds.top * image.height,
                    image.x + matchBounds.right * image.width,
                    image.y + matchBounds.bottom * image.height
                )
            }
            LaunchedEffect(activeMatch, matchRevealGeneration, highlight) {
                if (highlight != null) matchRequester.bringIntoView(highlight)
            }
            Image(
                bitmap = activeBitmap.asImageBitmap(),
                contentDescription = stringResource(R.string.reader_page_content_desc, pageIndex + 1),
                colorFilter = colorFilter,
                contentScale = contentScale,
                modifier = Modifier.fillMaxWidth()
                    .bringIntoViewRequester(matchRequester)
                    .onSizeChanged { imageSize = it }
                    .onGloballyPositioned {
                        coordinates = it
                        if (onPagePlaced != null && it.size.width > 0 && it.size.height > 0) {
                            // The remembered image may still describe the previous measure.
                            onPagePlaced(it, readerImageBounds(it.size, activeBitmap, contentScale))
                        }
                        if (zoomView?.panning != true) visible = if (zoomView != null) it.visibleLocalBounds() else null
                    }
                    .drawWithContent {
                        drawContent()
                        if (image != null) drawReaderTiles(tiles, image, colorFilter)
                        if (highlight != null) {
                            drawRect(Color(0x66FFB300), highlight.topLeft, highlight.size)
                            drawRect(
                                Color(0xFFAD6800),
                                highlight.topLeft,
                                highlight.size,
                                style = androidx.compose.ui.graphics.drawscope.Stroke(width = 1.dp.toPx())
                            )
                        }
                    }
            )
        } else if (renderFailed) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.7f)
                    .background(Color.White)
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(R.string.page_render_failed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedButton(onClick = { retryAttempt++ }) {
                    Text(stringResource(R.string.retry))
                }
            }
        } else {
            // Placeholder while loading
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.7f)
                    .background(Color.White),
                contentAlignment = Alignment.Center
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
            }
        }
    }
}

@Composable
private fun ReaderPageList(
    horizontal: Boolean,
    state: androidx.compose.foundation.lazy.LazyListState,
    userScrollEnabled: Boolean,
    contentPadding: PaddingValues,
    verticalArrangement: Arrangement.Vertical,
    modifier: Modifier,
    content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit
) {
    if (horizontal) {
        LazyRow(
            state = state,
            userScrollEnabled = userScrollEnabled,
            contentPadding = contentPadding,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = modifier,
            content = content
        )
    } else {
        LazyColumn(
            state = state,
            userScrollEnabled = userScrollEnabled,
            contentPadding = contentPadding,
            verticalArrangement = verticalArrangement,
            modifier = modifier,
            content = content
        )
    }
}
