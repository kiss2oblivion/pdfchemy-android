package com.pdfchemy.app.ui

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.AndroidViewModel
import android.app.Application
import androidx.lifecycle.viewModelScope
import com.pdfchemy.app.logic.PdfCompressor
import com.pdfchemy.app.logic.PdfAnalysis
import com.pdfchemy.app.logic.PdfScenario
import com.pdfchemy.app.logic.PdfManipulator
import com.pdfchemy.app.logic.PdfMetadata
import com.pdfchemy.app.logic.PdfMetadataManager
import com.pdfchemy.app.logic.PdfTextExtractor
import com.pdfchemy.app.logic.TextToPdfConverter
import com.pdfchemy.app.billing.BillingManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.pdfchemy.app.utils.AppLogger

import android.graphics.Bitmap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.currentCoroutineContext
import java.io.File
import java.io.FileInputStream
import androidx.compose.ui.res.stringResource
import androidx.documentfile.provider.DocumentFile
import com.pdfchemy.app.logic.ImageCompressor
import com.pdfchemy.app.logic.ImageOutputFormat
import com.pdfchemy.app.logic.ImageCompressionResult
import com.pdfchemy.app.logic.BatchImageCompressionResult
import com.pdfchemy.app.R
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MainViewModel(application: Application) : AndroidViewModel(application) {

    internal val scanDraftPages = mutableStateOf<List<Bitmap>>(emptyList())

    internal fun clearScanDraft() {
        // A final Compose frame or an export can still hold these bitmaps.
        // Release the draft references and let Android reclaim them after the last user.
        scanDraftPages.value = emptyList()
    }

    class TrackedOutput(
        val uri: android.net.Uri,
        val provenance: com.pdfchemy.app.logic.DestinationProvenance,
        publicationState: com.pdfchemy.app.logic.PublicationState = com.pdfchemy.app.logic.PublicationState.PENDING
    ) {
        private val publication = java.util.concurrent.atomic.AtomicReference(publicationState)
        var publicationState: com.pdfchemy.app.logic.PublicationState
            get() = publication.get()
            set(value) {
                // Publication is terminal even when cancellation races its writer.
                publication.updateAndGet { previous ->
                    if (previous == com.pdfchemy.app.logic.PublicationState.PUBLISHED) previous else value
                }
            }
        val isFreshCopy: Boolean get() = provenance == com.pdfchemy.app.logic.DestinationProvenance.FRESH_COPY
    }

    private class OperationOutputRecord(
        val operationId: Long,
        @Volatile var job: kotlinx.coroutines.Job? = null,
        val outputs: MutableList<TrackedOutput> = java.util.Collections.synchronizedList(mutableListOf())
    )

    private val operationCounter = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var currentOperationId: Long = 0L
    private val activeOperations = java.util.concurrent.ConcurrentHashMap<Long, OperationOutputRecord>()

    private fun getOrCreateCurrentOperation(): OperationOutputRecord {
        val currentId = currentOperationId
        if (currentId != 0L) {
            val existing = activeOperations[currentId]
            if (existing != null && (existing.job == null || existing.job?.isActive == true)) {
                return existing
            }
        }
        val newId = operationCounter.incrementAndGet()
        currentOperationId = newId
        val newRecord = OperationOutputRecord(newId)
        activeOperations[newId] = newRecord
        return newRecord
    }

    private val ocrProgressRequests = com.pdfchemy.app.logic.LatestRequest()
    private val textLoadRequests = com.pdfchemy.app.logic.LatestRequest()
    private val _canCancelOperation = MutableStateFlow(false)
    val canCancelOperation: StateFlow<Boolean> = _canCancelOperation.asStateFlow()
    private var activeJob: kotlinx.coroutines.Job? = null
        set(job) {
            field = job
            _canCancelOperation.value = job?.isActive == true
            if (job != null) {
                val record = getOrCreateCurrentOperation()
                record.job = job
                job.invokeOnCompletion { if (field === job) _canCancelOperation.value = false }
            }
        }

    private val operationAdmissionLock = Any()
    private val teardownJobs = java.util.Collections.synchronizedSet(mutableSetOf<kotlinx.coroutines.Job>())

    fun isProcessingActive(): Boolean {
        return _uiStateInternal.value is UiState.Processing ||
               _uiStateInternal.value is UiState.BatchProcessing ||
               activeJob?.isActive == true ||
               teardownJobs.any { !it.isCompleted }
    }

    internal val currentOpId: Long get() = currentOperationId
    internal val activeJobRef: kotlinx.coroutines.Job? get() = activeJob
    internal fun getActiveOperationOutputs(opId: Long): List<android.net.Uri> {
        return activeOperations[opId]?.outputs?.map { it.uri } ?: emptyList()
    }

    private inline fun tryAdmitOperation(
        crossinline onReject: () -> Unit = {},
        admissionAction: () -> Unit
    ): Boolean {
        synchronized(operationAdmissionLock) {
            if (isProcessingActive()) {
                onReject()
                return false
            }
            admissionAction()
            return true
        }
    }

    fun addPendingOutput(destination: com.pdfchemy.app.logic.OutputDestination) {
        val record = getOrCreateCurrentOperation()
        synchronized(record.outputs) {
            if (record.outputs.none { it.uri == destination.uri }) {
                record.outputs.add(TrackedOutput(destination.uri, destination.provenance))
            }
        }
    }

    fun addPendingOutputUri(uri: android.net.Uri, isFreshCopy: Boolean = com.pdfchemy.app.logic.OutputPolicy.isFreshCopy(uri)) {
        addPendingOutput(com.pdfchemy.app.logic.OutputDestination(
            uri,
            if (isFreshCopy) com.pdfchemy.app.logic.DestinationProvenance.FRESH_COPY else com.pdfchemy.app.logic.DestinationProvenance.EXISTING_OR_UNKNOWN
        ))
    }

    fun removePendingOutputUri(uri: android.net.Uri) {
        val currentId = currentOperationId
        if (currentId != 0L) {
            activeOperations[currentId]?.outputs?.removeAll { it.uri == uri }
        }
    }

    fun markOutputPublished(uri: android.net.Uri) {
        val currentId = currentOperationId
        if (currentId != 0L) {
            activeOperations[currentId]?.outputs?.find { it.uri == uri }?.publicationState = com.pdfchemy.app.logic.PublicationState.PUBLISHED
        }
        com.pdfchemy.app.logic.OutputPolicy.markPublished(uri)
    }

    fun clearPendingOutputUris() {
        val currentId = currentOperationId
        if (currentId != 0L) {
            activeOperations[currentId]?.outputs?.clear()
        }
    }

    private fun launchTeardownIfNeeded(
        opId: Long,
        opRecord: OperationOutputRecord?,
        jobToJoin: kotlinx.coroutines.Job?,
        context: android.content.Context
    ) {
        val hasFreshTargets = opRecord?.outputs?.any {
            it.isFreshCopy && it.publicationState != com.pdfchemy.app.logic.PublicationState.PUBLISHED
        } == true
        if (jobToJoin == null && !hasFreshTargets) return
        val teardown = viewModelScope.launch {
            // A provider write must finish/abort before its document is deleted.
            val stopped = kotlinx.coroutines.withTimeoutOrNull(com.pdfchemy.app.security.PublicationCoordinator.stopTimeoutMs) {
                jobToJoin?.join()
                true
            } ?: false
            if (!stopped) {
                // Writer did not terminate within grace period (uninterruptible provider open/write).
                // Do not delete partial destination while writer is still active; preserve quarantine.
                return@launch
            }
            val freshTargets = opRecord?.outputs?.filter {
                it.isFreshCopy && it.publicationState != com.pdfchemy.app.logic.PublicationState.PUBLISHED
            }.orEmpty()
            if (freshTargets.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    // Only proven fresh incomplete destinations may be deleted; existing/unknown destinations remain intact.
                    freshTargets.forEach { tracked ->
                        val claimedByNewerOp = activeOperations.values.any { other ->
                            other.operationId > opId && other.outputs.any { it.uri == tracked.uri }
                        }
                        if (!claimedByNewerOp && !com.pdfchemy.app.security.PublicationCoordinator.hasActiveWriter(tracked.uri)) {
                            com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, tracked.uri)
                        }
                    }
                }
            }
        }
        teardownJobs.add(teardown)
        teardown.invokeOnCompletion { teardownJobs.remove(teardown) }
    }

    fun cancelOperation(context: android.content.Context) {
        val opId: Long
        val opRecord: OperationOutputRecord?
        val cancelledJob: kotlinx.coroutines.Job?
        synchronized(operationAdmissionLock) {
            opId = currentOperationId
            opRecord = if (opId != 0L) activeOperations.remove(opId) else null
            cancelledJob = opRecord?.job ?: activeJob
            activeJob = null
            _canCancelOperation.value = false
            currentOperationId = 0L
            _uiState.value = UiState.Idle

            opRecord?.outputs?.forEach { it.publicationState = com.pdfchemy.app.logic.PublicationState.CANCELLED }
            cancelledJob?.cancel()
            launchTeardownIfNeeded(opId, opRecord, cancelledJob, context)
        }
    }

    data class CompletedOperationOpportunity(
        val operationId: Long,
        val toolName: String,
        val outputUris: List<Uri>,
        val timestamp: Long = System.currentTimeMillis()
    )

    private val _pendingAdOpportunity = MutableStateFlow<CompletedOperationOpportunity?>(null)
    val pendingAdOpportunity: StateFlow<CompletedOperationOpportunity?> = _pendingAdOpportunity.asStateFlow()

    fun recordCompletedOpportunity(toolName: String, outputUris: List<Uri>) {
        if (outputUris.isEmpty()) return
        val opId = if (currentOperationId != 0L) currentOperationId else System.currentTimeMillis()
        _pendingAdOpportunity.value = CompletedOperationOpportunity(opId, toolName, outputUris)
        com.pdfchemy.app.billing.AdManager.debugCounters.operationComplete++
    }

    fun consumeAdOpportunity(): CompletedOperationOpportunity? {
        return _pendingAdOpportunity.getAndUpdate { null }
    }

    fun clearAdOpportunity() {
        _pendingAdOpportunity.value = null
    }

    private val _uiStateInternal = MutableStateFlow<UiState>(UiState.Idle)
    val uiState: StateFlow<UiState> = _uiStateInternal.asStateFlow()

    private val _uiState = object {
        var value: UiState
            get() = _uiStateInternal.value
            set(v) {
                synchronized(operationAdmissionLock) {
                    if (v is UiState.Error) {
                        clearAdOpportunity()
                        val opId = currentOperationId
                        val opRecord = if (opId != 0L) activeOperations.remove(opId) else null
                        val jobToJoin = opRecord?.job ?: activeJob
                        activeJob = null
                        _canCancelOperation.value = false
                        currentOperationId = 0L
                        val context = getApplication<Application>()
                        launchTeardownIfNeeded(opId, opRecord, jobToJoin, context)
                    }
                    if (v is UiState.Success || v is UiState.Warning || v is UiState.CompressionBatchComplete) {
                        val outputUris = when (v) {
                            is UiState.Success -> v.outputUris
                            is UiState.Warning -> v.outputUris
                            is UiState.CompressionBatchComplete -> v.outputUris
                            else -> emptyList()
                        }
                        if (outputUris.isNotEmpty()) {
                            recordCompletedOpportunity(if (v is UiState.Warning) "warning" else "success", outputUris)
                        }
                        val opId = currentOperationId
                        if (opId != 0L) {
                            val opRecord = activeOperations.remove(opId)
                            opRecord?.outputs?.takeUnless { v is UiState.CompressionBatchComplete }?.forEach { tracked ->
                                tracked.publicationState = com.pdfchemy.app.logic.PublicationState.PUBLISHED
                                com.pdfchemy.app.logic.OutputPolicy.markPublished(tracked.uri)
                            }
                        }
                        outputUris.forEach { com.pdfchemy.app.logic.OutputPolicy.markPublished(it) }
                        activeJob = null
                        _canCancelOperation.value = false
                        currentOperationId = 0L
                    }
                    if (v is UiState.Idle) {
                        val opId = currentOperationId
                        val runningJob = activeJob
                        if (opId != 0L) {
                            activeOperations.remove(opId)
                            currentOperationId = 0L
                        }
                        activeJob = null
                        _canCancelOperation.value = false
                        runningJob?.cancel()
                    }
                    if (v !is UiState.Processing && v !is UiState.BatchProcessing) {
                        ocrProgressRequests.invalidate()
                    }
                    _uiStateInternal.value = v
                }
            }
    }

    @androidx.annotation.VisibleForTesting
    internal fun setUiStateForTesting(state: UiState) {
        _uiState.value = state
    }

    internal var quickFillDraft: QuickFillDraft? = null
    private val inactiveEditor = com.pdfchemy.app.logic.EditorSession()
    val editorSession get() = editorDocument?.session ?: inactiveEditor
    // Never persist a capability, draft, or provider grant in saved instance state.
    internal var editorDocument: ReadyEditor? = null
        private set
    val editorUri: Uri? get() = editorDocument?.source
    val editorSourceUri: Uri? get() = editorDocument?.entry
    internal val editorSnapshotId: String? get() = editorDocument?.id

    internal fun acceptEditor(document: ReadyEditor) {
        if (editorDocument === document) return
        closeEditor(editorDocument)
        editorDocument = document
    }

    internal fun closeEditor(document: ReadyEditor?) {
        if (document == null || document !== editorDocument) return
        editorDocument = null
        document.session.clear()
        document.snapshot.discard(document.source)
    }

    data class ReaderPosition(val page: Int, val offset: Int)
    internal data class ReaderSearchSession(val uri: Uri, val query: String, val submitted: Boolean, val matchIndex: Int)
    internal var readerSearchSession: ReaderSearchSession? = null
    val readerPositions = object : LinkedHashMap<String, ReaderPosition>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ReaderPosition>?): Boolean {
            return size > 32
        }
    }
    private var readerSourceLease: java.io.Closeable? = null
    var readerSourceUri: Uri? = null
        set(value) {
            val next = value?.takeIf { it != Uri.EMPTY }
            if (field == next && (next == null || readerSourceLease != null)) return
            val nextLease = next?.let { com.pdfchemy.app.utils.DocumentStager.retain(it) }
            val previous = field
            val previousLease = readerSourceLease
            readerSourceLease = nextLease
            field = next
            previousLease?.close()
            if (previous != null && previous != next) com.pdfchemy.app.utils.DocumentStager.release(previous)
        }
    val readerNavigation = com.pdfchemy.app.logic.ReaderNavigationCoordinator()

    internal fun readerScreenForStateSave(screen: com.pdfchemy.app.Screen): com.pdfchemy.app.Screen {
        if (screen !is com.pdfchemy.app.Screen.PdfReader) return screen
        val owned = readerSourceUri ?: return screen
        if (readerSourceLease == null) return screen
        val requested = screen.initialPdfUri
        // Cold recovery can restage a saved cache URI into a new owned snapshot.
        // Persist that live capability, but never substitute a previous document
        // while a different request is still loading.
        if (requested != null && requested != owned &&
            com.pdfchemy.app.utils.DocumentStager.originalSourceFor(owned) != requested) return screen
        if (requested != null && requested != owned) {
            readerPositions[requested.toString()]?.let { readerPositions[owned.toString()] = it }
        }
        return com.pdfchemy.app.Screen.PdfReader(owned)
    }

    fun exitReader() {
        readerSearchSession = null
        readerNavigation.onExitReader()
        readerSourceUri = null
    }

    private val _continuityDocumentUri = MutableStateFlow<Uri?>(null)
    val continuityDocumentUri: StateFlow<Uri?> = _continuityDocumentUri.asStateFlow()
    private var continuityLease: java.io.Closeable? = null

    fun setContinuityUri(uri: Uri?) {
        val previousUri = _continuityDocumentUri.value
        if (previousUri == uri) return
        // Acquire the next capability before releasing the previous owner. Closing
        // the last lease may immediately unlink a snapshot pending release.
        val nextLease = uri?.let { com.pdfchemy.app.utils.DocumentStager.retain(it) }
        val previousLease = continuityLease
        continuityLease = nextLease
        _continuityDocumentUri.value = uri
        previousLease?.close()
        if (previousUri != null && previousUri != uri) {
            com.pdfchemy.app.utils.DocumentStager.release(previousUri)
        }
    }

    fun clearContinuityUri() {
        setContinuityUri(null)
    }

    fun clearContinuityUri(expectedUri: Uri) {
        if (_continuityDocumentUri.value == expectedUri) clearContinuityUri()
    }

    fun navigateFromReaderToTool(sourceUri: Uri?, targetScreen: com.pdfchemy.app.Screen): com.pdfchemy.app.Screen {
        val effectiveUri = sourceUri?.takeIf { it != Uri.EMPTY } ?: readerNavigation.activeReaderUri
        setContinuityUri(effectiveUri)
        return readerNavigation.prepareToolNavigationFromReader(effectiveUri, targetScreen)
    }

    fun returnFromTool(fallback: com.pdfchemy.app.Screen): com.pdfchemy.app.Screen {
        return readerNavigation.resolveReturnFromTool(fallback) { clearContinuityUri() }
    }


    private val vmCleanupScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
    @androidx.annotation.VisibleForTesting
    internal var lastCleanupJob: kotlinx.coroutines.Job? = null
    @androidx.annotation.VisibleForTesting
    internal var onClearedWriterJoinTimeoutMs: Long = 3000L

    override fun onCleared() {
        quickFillDraft?.close()
        quickFillDraft = null
        closeEditor(editorDocument)
        clearScanDraft()
        super.onCleared()
        exitReader()
        batchInputOwner.close()
        setContinuityUri(null)
        val context = getApplication<Application>()
        val records = activeOperations.values.toList()
        activeOperations.clear()

        lastCleanupJob = vmCleanupScope.launch {
            records.forEach { opRecord ->
                val job = opRecord.job
                job?.cancel()

                val completed = job == null || kotlinx.coroutines.withTimeoutOrNull(onClearedWriterJoinTimeoutMs) {
                    job.join()
                    true
                } == true

                fun cleanupFreshOutputs() {
                    opRecord.outputs.forEach { tracked ->
                        if (tracked.isFreshCopy && tracked.publicationState != com.pdfchemy.app.logic.PublicationState.PUBLISHED) {
                            com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, tracked.uri)
                        }
                    }
                }

                if (completed) {
                    cleanupFreshOutputs()
                } else {
                    // Writer exceeded timeout and is STILL ACTIVE.
                    // DO NOT delete outputs while writer is still running.
                    // Defer cleanup until the writer confirms termination.
                    job.invokeOnCompletion {
                        vmCleanupScope.launch {
                            cleanupFreshOutputs()
                        }
                    }
                }
            }
        }
    }


    private val prefs = application.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE)
    private val compressionDefaults = com.pdfchemy.app.logic.CompressionDefaultsStore(prefs)
    private val latestAnalysis = com.pdfchemy.app.logic.LatestRequest()
    private var fileAnalysisJob: kotlinx.coroutines.Job? = null
    private var batchAnalysisTicket = 0L

    private val historyRepository = com.pdfchemy.app.logic.HistoryRepository(application)
    private val _historyList = MutableStateFlow(historyRepository.getHistory())
    val historyList: StateFlow<List<com.pdfchemy.app.logic.HistoryItem>> = _historyList.asStateFlow()

    private val historyEpoch = java.util.concurrent.atomic.AtomicLong()
    private fun invalidateHistory() = synchronized(historyEpoch) { historyEpoch.incrementAndGet() }
    private fun publishHistory(ticket: Long) {
        val items = historyRepository.getHistory()
        synchronized(historyEpoch) { if (historyEpoch.get() == ticket) _historyList.value = items }
    }
    private fun recordHistoryAsync(uri: Uri, name: String, action: String) {
        val ticket = historyEpoch.get()
        viewModelScope.launch(Dispatchers.IO) {
            val owner = kotlinx.coroutines.currentCoroutineContext()
            kotlinx.coroutines.runInterruptible {
                historyRepository.addHistoryItem(uri, name, action) {
                    owner[kotlinx.coroutines.Job]?.isActive == true && historyEpoch.get() == ticket
                }
            }
            publishHistory(ticket)
        }
    }

    fun removeHistory(uriString: String) {
        invalidateHistory()
        viewModelScope.launch(Dispatchers.IO) { historyRepository.remove(uriString); refreshHistory() }
    }
    fun refreshHistory() {
        val ticket = historyEpoch.get()
        viewModelScope.launch(Dispatchers.IO) { publishHistory(ticket) }
    }

    fun removeHistoryItem(uriString: String) {
        invalidateHistory()
        if (uriString.isBlank()) return
        historyRepository.removeHistoryItem(uriString)
        _historyList.value = historyRepository.getHistory()
    }

    fun recordReaderHistory(uri: Uri, name: String, actionLabel: String = "Read PDF") {
        if (!_isHistoryEnabled.value) return
        // Avoid recording transient staged snapshot paths into long-term history if the URI is inside cacheDir/staged_documents
        val path = uri.path ?: ""
        if (uri.scheme == "file" && path.contains("staged_documents")) return
        recordHistoryAsync(uri, name, actionLabel)
    }
    private val _isHapticEnabled = MutableStateFlow(prefs.getBoolean("haptic", true))
    val isHapticEnabled: StateFlow<Boolean> = _isHapticEnabled.asStateFlow()

    private val _isSfxEnabled = MutableStateFlow(prefs.getBoolean("sfx", true))
    val isSfxEnabled: StateFlow<Boolean> = _isSfxEnabled.asStateFlow()

    fun setHapticEnabled(enabled: Boolean) {
        _isHapticEnabled.value = enabled
        prefs.edit { putBoolean("haptic", enabled) }
    }

    fun setSfxEnabled(enabled: Boolean) {
        _isSfxEnabled.value = enabled
        prefs.edit { putBoolean("sfx", enabled) }
    }

    private val _isHistoryEnabled = MutableStateFlow(prefs.getBoolean("history_enabled", false))
    val isHistoryEnabled: StateFlow<Boolean> = _isHistoryEnabled.asStateFlow()

    fun setHistoryEnabled(enabled: Boolean) {
        _isHistoryEnabled.value = enabled
        prefs.edit { putBoolean("history_enabled", enabled) }
        if (!enabled) {
            clearHistory()
        }
    }

    private val _isRememberPositionEnabled = kotlinx.coroutines.flow.MutableStateFlow(prefs.getBoolean("remember_position", true))
    val isRememberPositionEnabled: kotlinx.coroutines.flow.StateFlow<Boolean> = _isRememberPositionEnabled.asStateFlow()

    fun setRememberPositionEnabled(enabled: Boolean) {
        _isRememberPositionEnabled.value = enabled
        prefs.edit { putBoolean("remember_position", enabled) }
    }

    fun clearHistory() {
        invalidateHistory()
        historyRepository.clearHistory()
        refreshHistory()
    }

    private val _isVanguardEnabled = MutableStateFlow(prefs.getBoolean("vanguard_enabled", true))
    val isVanguardEnabled: StateFlow<Boolean> = _isVanguardEnabled.asStateFlow()

    fun setVanguardEnabled(enabled: Boolean) {
        _isVanguardEnabled.value = enabled
        prefs.edit { putBoolean("vanguard_enabled", enabled) }
    }

    private val _warning = MutableStateFlow<String?>(null)
    val warning: StateFlow<String?> = _warning.asStateFlow()

    private val _safeguardAssessment = MutableStateFlow<com.pdfchemy.app.logic.DeviceGuard.CapacityAssessment?>(null)
    val safeguardAssessment: StateFlow<com.pdfchemy.app.logic.DeviceGuard.CapacityAssessment?> = _safeguardAssessment.asStateFlow()
    private val _safeguardSourceUri = MutableStateFlow<Uri?>(null)
    val safeguardSourceUri: StateFlow<Uri?> = _safeguardSourceUri.asStateFlow()

    fun dismissSafeguardAssessment() {
        _safeguardAssessment.value = null
        _safeguardSourceUri.value = null
    }

    private val _isPremium = MutableStateFlow(false)
    val isPremium: StateFlow<Boolean> = _isPremium.asStateFlow()

    fun setPremiumForScreenshot() {
        _isPremium.value = true
    }

    private val _premiumPrice = MutableStateFlow("")
    val premiumPrice: StateFlow<String> = _premiumPrice.asStateFlow()

    private var billingManager: BillingManager? = null
    private val _billingUi = MutableStateFlow(com.pdfchemy.app.billing.BillingUiState())
    val billingUi = _billingUi.asStateFlow()
    fun retryBilling(context: Context) { initBilling(context); billingManager?.retry() }

    fun initBilling(context: Context) {
        if (billingManager == null) {
            billingManager = BillingManager(context.applicationContext, viewModelScope)
            viewModelScope.launch { billingManager?.billingUi?.collect { _billingUi.value = it } }
            viewModelScope.launch {
                billingManager?.isPremium?.collect { _isPremium.value = it }
            }
            viewModelScope.launch {
                billingManager?.premiumPrice?.collect { _premiumPrice.value = it }
            }
        }
    }
    private val _compressionQuality = MutableStateFlow(compressionDefaults.load().quality)
    val compressionQuality: StateFlow<Float> = _compressionQuality.asStateFlow()

    private val _inputText = MutableStateFlow("")
    val inputText: StateFlow<String> = _inputText.asStateFlow()

    private val _selectedFileSize = MutableStateFlow<Long>(-1L)
    val selectedFileSize: StateFlow<Long> = _selectedFileSize.asStateFlow()

    private val _pdfAnalysis = MutableStateFlow<PdfAnalysis?>(null)
    val pdfAnalysis: StateFlow<PdfAnalysis?> = _pdfAnalysis.asStateFlow()

    private val _isAnalyzing = MutableStateFlow(false)
    val isAnalyzing: StateFlow<Boolean> = _isAnalyzing.asStateFlow()

    private val _useGrayscale = MutableStateFlow(compressionDefaults.load().grayscale)
    val useGrayscale: StateFlow<Boolean> = _useGrayscale.asStateFlow()

    private val _useLossless = MutableStateFlow(compressionDefaults.load().lossless)
    val useLossless: StateFlow<Boolean> = _useLossless.asStateFlow()

    private val _stripMetadata = MutableStateFlow(compressionDefaults.load().stripMetadata)
    val stripMetadata: StateFlow<Boolean> = _stripMetadata.asStateFlow()

    private val metadataManager = PdfMetadataManager()

    private val _currentMetadata = MutableStateFlow<PdfMetadata?>(null)
    val currentMetadata: StateFlow<PdfMetadata?> = _currentMetadata.asStateFlow()

    sealed class UiState {
        object Idle : UiState()
        data class Processing(val taskNameResId: Int? = null, val completedPages: Int = 0, val totalPages: Int = 0) : UiState()
        data class BatchProcessing(val current: Int, val total: Int, val currentFileName: String, val completed: Int = (current - 1).coerceAtLeast(0)) : UiState()
        data class CompressionBatchComplete(val folder: Uri, val files: List<BatchCompressionItem>) : UiState() {
            val outputUris = files.mapNotNull { it.output }
            val hasFailures = outputUris.size < files.size
        }
        data class Success(val title: String, val message: String, val outputUris: List<Uri> = emptyList(), val outputFolderUri: Uri? = null) : UiState()
        data class Warning(val title: String, val message: String, val outputUris: List<Uri> = emptyList()) : UiState()
        data class Error(
            val message: String,
            val technicalDetails: String? = null,
            val ocrReport: com.pdfchemy.app.logic.OcrPageFailure? = null
        ) : UiState()
    }

    data class BatchCompressionItem(
        val input: SelectedFile,
        val output: Uri? = null,
        val bytesSaved: Long = 0,
        @param:androidx.annotation.StringRes val errorMessage: Int? = null
    )

    data class SelectedFile(
        val uri: Uri,
        val name: String,
        val size: Long,
        val analysis: PdfAnalysis? = null,
        val isAnalyzing: Boolean = false
    )

    fun setQuality(quality: Float) {
        compressionDefaults.userChanged(com.pdfchemy.app.logic.CompressionChoice.QUALITY)
        _compressionQuality.value = quality
    }

    fun setInputText(text: String) {
        _inputText.value = text
    }

    fun purchasePremium(activity: android.app.Activity) {
        billingManager?.launchPurchaseFlow(activity)
    }

    fun restorePurchases() {
        billingManager?.restorePurchases()
    }

    fun setUseGrayscale(value: Boolean) {
        compressionDefaults.userChanged(com.pdfchemy.app.logic.CompressionChoice.GRAYSCALE)
        _useGrayscale.value = value
    }

    fun setUseLossless(value: Boolean) {
        compressionDefaults.userChanged(com.pdfchemy.app.logic.CompressionChoice.LOSSLESS)
        _useLossless.value = value
    }

    fun setStripMetadata(value: Boolean) {
        compressionDefaults.userChanged(com.pdfchemy.app.logic.CompressionChoice.STRIP_METADATA)
        _stripMetadata.value = value
    }

    fun onFileSelected(context: Context, uri: Uri) {
        val ticket = latestAnalysis.begin()
        fileAnalysisJob?.cancel()
        compressionDefaults.beginInput()
        dismissSafeguardAssessment()
        val defaults = compressionDefaults.load()
        _pdfAnalysis.value = null
        _selectedFileSize.value = -1L
        _compressionQuality.value = defaults.quality
        _useGrayscale.value = defaults.grayscale
        _useLossless.value = defaults.lossless
        _stripMetadata.value = defaults.stripMetadata
        _isAnalyzing.value = true
        fileAnalysisJob = viewModelScope.launch(Dispatchers.IO) {
            val size = try {
                context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                -1L
            }
            withContext(Dispatchers.Main) {
                if (!latestAnalysis.isCurrent(ticket)) return@withContext
                _selectedFileSize.value = size
                _isAnalyzing.value = true
            }

            val analysisResult = PdfCompressor.analyzePdf(context, uri)
            withContext(Dispatchers.Main) {
                if (!latestAnalysis.isCurrent(ticket)) return@withContext
                _isAnalyzing.value = false
                analysisResult.onSuccess { analysis ->
                    _pdfAnalysis.value = analysis
                    if (compressionDefaults.mayRecommend(com.pdfchemy.app.logic.CompressionChoice.QUALITY)) {
                        _compressionQuality.value = analysis.recommendedQuality
                    }

                    // Smart auto-toggles recommendation based on scenario
                    applyScenarioDefaults(analysis.scenario)

                    // Pre-flight Device Capacity Assessment
                    val guardCheck = com.pdfchemy.app.logic.DeviceGuard.assessTask(
                        context = context,
                        pageCount = analysis.pageCount,
                        fileSizeBytes = size,
                        isImageHeavy = analysis.imageCount > 10,
                        sourceUri = uri
                    )
                    if (guardCheck.status != com.pdfchemy.app.logic.DeviceGuard.CapacityStatus.SAFE) {
                        _safeguardSourceUri.value = uri
                        _safeguardAssessment.value = guardCheck
                    }
                }.onFailure {
                    // A failed analysis has no authority to change user choices.
                }
            }
        }
    }

    fun loadTextFromFile(context: Context, uri: Uri) {
        val ticket = textLoadRequests.begin()
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val text = context.contentResolver.openInputStream(uri)?.use { inputStream ->
                    readCleanerText(inputStream)
                }
                ensureActive()
                if (text != null && textLoadRequests.isCurrent(ticket)) {
                    _inputText.value = text
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                if (textLoadRequests.isCurrent(ticket)) {
                    _uiState.value = UiState.Error(context.getString(R.string.msg_error_unknown))
                }
            }
        }
    }

    private val _targetMb = MutableStateFlow<Float?>(null)
    val targetMb: StateFlow<Float?> = _targetMb.asStateFlow()

    fun setTargetMb(mb: Float?) {
        _targetMb.value = mb
    }

    // =============================================================================================
    // [FEATURE: PDF Compressor] (FEATURES_REGISTRY Android §1: Compression & Optimization)
    // =============================================================================================
    fun compressPdf(context: Context, sourceUri: Uri, destUri: Uri) {
        tryAdmitOperation {
            if (com.pdfchemy.app.security.SourcePreservationPolicy.isSameDocument(context, sourceUri, destUri)) {
                _uiState.value = UiState.Error(context.getString(R.string.error_destination_same_as_source))
                return@tryAdmitOperation
            }

            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            _uiState.value = UiState.Processing()

            val compressionQuality = _compressionQuality.value
            val useGrayscale = _useGrayscale.value
            val useLossless = _useLossless.value
            val stripMetadata = _stripMetadata.value
            val targetMb = _targetMb.value
            val result = PdfCompressor.compressPdf(
                context = context,
                sourceUri = sourceUri,
                destUri = destUri,
                quality = compressionQuality,
                useGrayscale = useGrayscale,
                useLossless = useLossless,
                stripMetadata = stripMetadata,
                targetMb = targetMb
            )

            result.onSuccess { report ->
                // The compressor has closed the completed destination. Publication
                // must precede result presentation, including a missed-size Warning.
                markOutputPublished(destUri)
                if (report.hasSignatures) {
                    _warning.value = context.getString(R.string.msg_compress_warning_signature)
                }

                val compressedSize = if (report.achievedBytes > 0L) report.achievedBytes else try {
                    context.contentResolver.openFileDescriptor(destUri, "r")?.use { it.statSize } ?: -1L
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    -1L
                }

                val originalSize = report.originalSize

                val reductionDetails = StringBuilder().apply {
                    if (originalSize > 0 && compressedSize > 0) {
                        val reductionPercent = ((originalSize - compressedSize).toFloat() / originalSize * 100).toInt()
                        val saved = formatSize(originalSize - compressedSize)
                        if (compressedSize > originalSize) {
                            append(context.getString(R.string.msg_compress_slightly_larger))
                        } else {
                            append(context.getString(R.string.msg_compress_reduced, reductionPercent, saved))
                        }

                        val verdict = when {
                            compressedSize > originalSize -> context.getString(R.string.msg_compress_verdict_no_benefit)
                            reductionPercent >= 50 -> context.getString(R.string.msg_compress_verdict_excellent)
                            reductionPercent >= 20 -> context.getString(R.string.msg_compress_verdict_good)
                            reductionPercent >= 5 -> context.getString(R.string.msg_compress_verdict_minor)
                            else -> context.getString(R.string.msg_compress_verdict_minimal)
                        }
                        append(context.getString(R.string.msg_compress_verdict_format, verdict))
                        append(context.getString(R.string.msg_compress_original_size, formatSize(originalSize)))
                        append(context.getString(R.string.msg_compress_compressed_size, formatSize(compressedSize)))
                        append(context.getString(R.string.msg_compress_settings_used))
                        if (targetMb != null) {
                            append(context.getString(R.string.msg_compress_target_size, targetMb.toString()))
                        } else {
                            append(context.getString(R.string.msg_compress_quality_preset, (compressionQuality * 100).toInt()))
                        }
                        append(context.getString(R.string.msg_compress_grayscale, if (useGrayscale) context.getString(R.string.msg_compress_enabled) else context.getString(R.string.msg_compress_disabled)))
                        append(context.getString(R.string.msg_compress_lossless_zip, if (useLossless) context.getString(R.string.msg_compress_enabled) else context.getString(R.string.msg_compress_disabled)))
                        append(context.getString(R.string.msg_compress_metadata_removed, if (stripMetadata) context.getString(R.string.value_yes) else context.getString(R.string.value_no)))
                    } else {
                        append(context.getString(R.string.msg_compress_success))
                    }
                }.toString()

                if (report.targetMissed) {
                    _uiState.value = UiState.Warning(
                        context.getString(R.string.title_target_size_unreachable),
                        context.getString(R.string.msg_compress_limit_reached, targetMb.toString()) + reductionDetails,
                        listOf(destUri)
                    )
                } else {
                    _uiState.value = UiState.Success(context.getString(R.string.title_compress_result), reductionDetails, listOf(destUri))
                }
                recordHistoryAsync(destUri, context.getString(R.string.label_compressed_pdf), context.getString(R.string.action_compress))
                refreshHistory()

            }.onFailure { error ->
                if (error is kotlinx.coroutines.CancellationException) throw error
                val userFriendlyMessage = when {
                    error.message?.contains("password", ignoreCase = true) == true || error.message?.contains("encrypt", ignoreCase = true) == true ->
                        context.getString(R.string.error_user_encrypted)
                    error.message?.contains("memory", ignoreCase = true) == true || error.message?.contains("dimension", ignoreCase = true) == true || error.message?.contains("bitmap", ignoreCase = true) == true ->
                        context.getString(R.string.error_user_memory)
                    error.message?.contains("damaged", ignoreCase = true) == true || error.message?.contains("corrupt", ignoreCase = true) == true || error.message?.contains("structure", ignoreCase = true) == true ->
                        context.getString(R.string.error_user_corrupt)
                    error.message?.contains("destination", ignoreCase = true) == true || error.message?.contains("space", ignoreCase = true) == true ->
                        context.getString(R.string.error_user_storage)
                    else -> error.message ?: context.getString(R.string.msg_error_unknown)
                }

                val techDetails = "${error.javaClass.name}: ${error.message}\n" +
                        (error.cause?.let { "Caused by: ${it.javaClass.name}: ${it.message}\n" } ?: "") +
                        error.stackTrace.take(8).joinToString("\n") { "  at ${it.className}.${it.methodName}(${it.fileName}:${it.lineNumber})" }

                _uiState.value = UiState.Error(userFriendlyMessage, techDetails)
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Text to PDF Converter] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun convertTextToPdf(context: Context, destUri: Uri) {
        tryAdmitOperation {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
                val result = TextToPdfConverter.convert(context, _inputText.value, destUri)

                result.onSuccess {
                    recordHistoryAsync(destUri, context.getString(R.string.history_text_to_pdf), context.getString(R.string.history_convert))
                    refreshHistory()
                    _uiState.value = UiState.Success(context.getString(R.string.success_pdf_created), context.getString(R.string.success_doc_saved), listOf(destUri))
                }.onFailure { error ->
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    _uiState.value = UiState.Error(error.message ?: context.getString(R.string.error_create_pdf))
                }
            }
        }
    }

    // =============================================================================================
    // [FEATURE: Images to PDF] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun convertImagesToPdf(context: Context, imageUris: List<Uri>, destUri: Uri) {
        tryAdmitOperation {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
                try {
                    com.pdfchemy.app.security.SecurityLimits.requireBatchDescriptorCounts(imageUris.size, 1)
                    com.pdfchemy.app.logic.PdfGateway.executeEngineBatch(context, "IMAGES_TO_PDF", imageUris, listOf(destUri), "{}")
                    _uiState.value = UiState.Success(context.getString(R.string.success_pdf_created), context.getString(R.string.success_images_converted), listOf(destUri))
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    AppLogger.e("Exception in MainViewModel", e)
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_create_pdf_images))
                }
            }
        }
    }

    private val batchInputOwner = com.pdfchemy.app.logic.StagedSelectionOwner()
    private val _selectedFiles = MutableStateFlow<List<SelectedFile>>(emptyList())
    val selectedFiles: StateFlow<List<SelectedFile>> = _selectedFiles.asStateFlow()

    fun clearSelectedFiles() {
        _selectedFiles.value = emptyList()
        batchInputOwner.close()
    }

    fun removeSelectedFile(uri: Uri) {
        _selectedFiles.value = _selectedFiles.value.filter { it.uri != uri }
        batchInputOwner.retainOnly(_selectedFiles.value.map { it.uri })
    }

    fun onFilesSelected(context: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        batchInputOwner.retainOnly(batchInputOwner.uris + uris)
        if (_selectedFiles.value.isEmpty()) {
            batchAnalysisTicket = latestAnalysis.begin()
            fileAnalysisJob?.cancel()
            compressionDefaults.beginInput()
            val saved = compressionDefaults.load()
            _compressionQuality.value = saved.quality
            _useGrayscale.value = saved.grayscale
            _useLossless.value = saved.lossless
            _stripMetadata.value = saved.stripMetadata
            _pdfAnalysis.value = null
            _isAnalyzing.value = false
            dismissSafeguardAssessment()
        }
        val ticket = batchAnalysisTicket
        viewModelScope.launch {
            val existingUris = _selectedFiles.value.map { it.uri }.toSet()
            val newUris = uris.filter { it !in existingUris }
            if (newUris.isEmpty()) return@launch

            val newList = newUris.map { uri ->
                val size = try {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    -1L
                }
                val name = com.pdfchemy.app.utils.FileUtils.getFileName(context, uri) ?: "unknown_file.pdf"
                SelectedFile(uri, name, size, isAnalyzing = true)
            }
            _selectedFiles.value = _selectedFiles.value + newList

            // Analyze them concurrently
            withContext(Dispatchers.IO) {
                newList.map { selectedFile ->
                    async {
                        val analysisResult = PdfCompressor.analyzePdf(context, selectedFile.uri)
                        withContext(Dispatchers.Main) {
                            if (!latestAnalysis.isCurrent(ticket)) return@withContext
                            analysisResult.onSuccess { analysis ->
                                _selectedFiles.update { currentFiles ->
                                    currentFiles.map { item ->
                                        if (item.uri == selectedFile.uri) item.copy(analysis = analysis, isAnalyzing = false) else item
                                    }
                                }
                                if (_pdfAnalysis.value == null && _selectedFiles.value.firstOrNull()?.uri == selectedFile.uri) {
                                    _pdfAnalysis.value = analysis
                                    if (compressionDefaults.mayRecommend(com.pdfchemy.app.logic.CompressionChoice.QUALITY)) {
                                        _compressionQuality.value = analysis.recommendedQuality
                                    }
                                    applyScenarioDefaults(analysis.scenario)
                                }
                            }.onFailure {
                                _selectedFiles.update { currentFiles ->
                                    currentFiles.map { item ->
                                        if (item.uri == selectedFile.uri) item.copy(isAnalyzing = false) else item
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        }
    }

    // =============================================================================================
    // [FEATURE: Batch PDF Compressor] (FEATURES_REGISTRY Android §1: Compression & Optimization)
    // =============================================================================================
    fun compressBatch(context: Context, destTreeUri: Uri) {
        runCompressionBatch(context, destTreeUri, _selectedFiles.value.map { BatchCompressionItem(it) })
    }

    fun retryFailedCompression(context: Context) {
        val previous = _uiStateInternal.value as? UiState.CompressionBatchComplete ?: return
        if (previous.hasFailures) runCompressionBatch(context, previous.folder, previous.files)
    }

    private fun runCompressionBatch(context: Context, destTreeUri: Uri, files: List<BatchCompressionItem>) {
        tryAdmitOperation {
            _uiState.value = UiState.Processing()
            val results = files.toMutableList()
            val pending = files.indices.filter { files[it].output == null }
            val options = com.pdfchemy.app.logic.CompressionDefaults(
                _compressionQuality.value, _useGrayscale.value, _useLossless.value, _stripMetadata.value
            )
            val targetMb = _targetMb.value
            val operationInputs = com.pdfchemy.app.logic.StagedSelectionOwner().apply {
                retainOnly(pending.map { files[it].input.uri })
            }
            activeJob = viewModelScope.launch(Dispatchers.IO) {
                try {
                    check(pending.isNotEmpty()) { context.getString(R.string.msg_no_files_batch) }
                    val directory = DocumentFile.fromTreeUri(context, destTreeUri)
                    check(directory != null && directory.exists()) { context.getString(R.string.msg_invalid_folder) }

                    pending.forEachIndexed { attempt, index ->
                        val input = files[index].input
                        synchronized(operationAdmissionLock) {
                            ensureActive()
                            _uiState.value = UiState.BatchProcessing(attempt + 1, pending.size, input.name)
                        }
                        results[index] = compressBatchItem(context, directory, input, options, targetMb)
                    }

                    // Cancellation and completion must not race to replace the UI state.
                    synchronized(operationAdmissionLock) {
                        ensureActive()
                        if (files.none { it.output != null } && results.any { it.output != null }) {
                            recordHistoryAsync(
                                destTreeUri,
                                context.getString(R.string.label_batch_compress_folder),
                                context.getString(R.string.action_compress_batch)
                            )
                            refreshHistory()
                        }
                        _uiState.value = UiState.CompressionBatchComplete(destTreeUri, results.toList())
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    synchronized(operationAdmissionLock) {
                        ensureActive()
                        _uiState.value = UiState.Error(error.message ?: context.getString(R.string.msg_batch_compress_fail))
                    }
                }
            }.also { job -> job.invokeOnCompletion { operationInputs.close() } }
        }
    }

    private suspend fun compressBatchItem(
        context: Context,
        directory: DocumentFile,
        input: SelectedFile,
        options: com.pdfchemy.app.logic.CompressionDefaults,
        targetMb: Float?
    ): BatchCompressionItem {
        val output = try {
            com.pdfchemy.app.logic.OutputPolicy.createCopy(directory, "application/pdf", "compressed_${input.name}").uri
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.e("Batch PDF destination creation failed", error)
            return BatchCompressionItem(input, errorMessage = R.string.batch_result_create_failed)
        }
        val coroutine = currentCoroutineContext()
        var published = false
        try {
            synchronized(operationAdmissionLock) {
                coroutine.ensureActive()
                addPendingOutputUri(output)
            }
            val report = PdfCompressor.compressPdf(
                context = context,
                sourceUri = input.uri,
                destUri = output,
                quality = options.quality,
                useGrayscale = options.grayscale,
                useLossless = options.lossless,
                stripMetadata = options.stripMetadata,
                targetMb = targetMb
            ).getOrThrow()
            markOutputPublished(output)
            published = true
            val size = try {
                context.contentResolver.openFileDescriptor(output, "r")?.use { it.statSize } ?: -1L
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                -1L
            }
            val saved = if (size > 0 && report.originalSize > size) report.originalSize - size else 0
            return BatchCompressionItem(input, output, saved)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            AppLogger.e("Batch PDF compression failed", error)
            return BatchCompressionItem(input, errorMessage = R.string.batch_result_compression_failed)
        } finally {
            if (!published) {
                com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, output)
                removePendingOutputUri(output)
            }
        }
    }

    fun dismissError() {
        synchronized(operationAdmissionLock) {
            if (_uiStateInternal.value is UiState.Error) {
                _uiState.value = UiState.Idle
            }
        }
    }

    fun resetState() {
        synchronized(operationAdmissionLock) {
            if (isProcessingActive()) {
                cancelOperation(getApplication())
            }
            latestAnalysis.invalidate()
            fileAnalysisJob?.cancel()
            _uiState.value = UiState.Idle
            _warning.value = null
            _pdfAnalysis.value = null
            _isAnalyzing.value = false
            clearSelectedFiles()
        }
    }

    private fun applyScenarioDefaults(scenario: com.pdfchemy.app.logic.PdfScenario) {
        val suggested = when (scenario) {
            com.pdfchemy.app.logic.PdfScenario.SIGNED_OFFICIAL -> Triple(false, true, false)
            com.pdfchemy.app.logic.PdfScenario.SCANNED_IMAGE_HEAVY -> Triple(true, false, true)
            com.pdfchemy.app.logic.PdfScenario.TEXT_VECTOR -> Triple(false, true, true)
            com.pdfchemy.app.logic.PdfScenario.MIXED -> Triple(false, false, true)
        }
        if (compressionDefaults.mayRecommend(com.pdfchemy.app.logic.CompressionChoice.GRAYSCALE)) _useGrayscale.value = suggested.first
        if (compressionDefaults.mayRecommend(com.pdfchemy.app.logic.CompressionChoice.LOSSLESS)) _useLossless.value = suggested.second
        if (compressionDefaults.mayRecommend(com.pdfchemy.app.logic.CompressionChoice.STRIP_METADATA)) _stripMetadata.value = suggested.third
    }

    fun saveCompressionDefaults() {
        compressionDefaults.save(com.pdfchemy.app.logic.CompressionDefaults(
            _compressionQuality.value, _useGrayscale.value, _useLossless.value, _stripMetadata.value
        ))
    }

    fun resetCompressionDefaults() {
        latestAnalysis.invalidate()
        fileAnalysisJob?.cancel()
        _isAnalyzing.value = false
        compressionDefaults.reset()
        _compressionQuality.value = 0.5f
        _useGrayscale.value = false
        _useLossless.value = false
        _stripMetadata.value = false
        dismissSafeguardAssessment()
    }

    fun dismissWarning() {
        _warning.value = null
    }

    fun estimateCompressedSize(originalSize: Long, quality: Float, useLossless: Boolean, useGrayscale: Boolean, scenario: com.pdfchemy.app.logic.PdfScenario?): Long {
        if (originalSize <= 0) return 0L
        if (useLossless) return (originalSize * 1.05).toLong()

        // Use continuous ratio estimation instead of fixed breakpoints
        var ratio = 0.10f + (quality * 0.85f) // Maps 0.25 -> ~0.31, 0.50 -> ~0.52, 0.75 -> ~0.74
        if (scenario == com.pdfchemy.app.logic.PdfScenario.TEXT_VECTOR) {
            ratio = 0.80f + (quality * 0.20f) // Maps 0.25 -> 0.85, 0.50 -> 0.90, 0.75 -> 0.95
        }

        val grayscaleDiscount = if (useGrayscale) 0.85f else 1.0f
        return (originalSize * ratio * grayscaleDiscount).toLong()
    }

    fun formatSize(bytes: Long): String {
        if (bytes < 0) return "-${formatSize(-bytes)}"
        if (bytes == 0L) return "0 B"
        val units = arrayOf("B", "KB", "MB", "GB")
        val digitGroups = (Math.log10(bytes.toDouble()) / Math.log10(1024.0)).toInt()
            .coerceIn(0, units.size - 1)
        return String.format(java.util.Locale.getDefault(), "%.1f %s", bytes / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
    }

    // =============================================================================================
    // [FEATURE: Merge PDFs] (FEATURES_REGISTRY Android §2: Page Studio & Organization)
    // =============================================================================================
    fun mergePdfs(context: Context, sourceUris: List<Uri>, destUri: Uri) {
        tryAdmitOperation {
            if (sourceUris.any { com.pdfchemy.app.security.SourcePreservationPolicy.isSameDocument(context, it, destUri) }) {
                _uiState.value = UiState.Error(context.getString(R.string.error_destination_same_as_source))
                return@tryAdmitOperation
            }

            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            val operationInputs = com.pdfchemy.app.logic.StagedSelectionOwner().apply { retainOnly(sourceUris) }
            activeJob = viewModelScope.launch {
                try {
                    PdfManipulator.mergePdfs(context, sourceUris, destUri)
                    recordHistoryAsync(destUri, context.getString(R.string.history_merged_pdf), context.getString(R.string.desc_merge))
                    refreshHistory()
                    _uiState.value = UiState.Success(context.getString(R.string.success_merge_complete), context.getString(R.string.success_merged_docs, sourceUris.size), listOf(destUri))
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_merge_failed))
                }
            }.also { job -> job.invokeOnCompletion { operationInputs.close() } }
        }
    }

    fun resetMetadata() {
        _currentMetadata.value = null
        _pdfAnalysis.value = null
    }

    // =============================================================================================
    // [FEATURE: Metadata Sanitizer & Inspector] (FEATURES_REGISTRY Android §5: Security, Privacy & Compliance)
    // =============================================================================================
    fun loadMetadata(context: Context, uri: Uri) {
        viewModelScope.launch {
            _isAnalyzing.value = true
            val metadataResult = metadataManager.getMetadata(context, uri)
            val analysisResult = PdfCompressor.analyzePdf(context, uri)

            if (metadataResult.isSuccess && analysisResult.isSuccess) {
                _currentMetadata.value = metadataResult.getOrNull()
                _pdfAnalysis.value = analysisResult.getOrNull()
            } else {
                _uiState.value = UiState.Error(context.getString(R.string.msg_error_unknown))
            }
            _isAnalyzing.value = false
        }
    }

    fun updateMetadata(context: Context, sourceUri: Uri, destUri: Uri, newMetadata: PdfMetadata) {
        tryAdmitOperation(onReject = { com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri) }) {
            if (com.pdfchemy.app.security.SourcePreservationPolicy.isSameDocument(context, sourceUri, destUri)) {
                com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
                _uiState.value = UiState.Error(context.getString(R.string.error_destination_same_as_source))
                return@tryAdmitOperation
            }
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
                try {
                    val result = metadataManager.updateMetadata(context, sourceUri, destUri, newMetadata)
                    if (result.isSuccess) {
                        markOutputPublished(destUri)
                        recordHistoryAsync(destUri, context.getString(R.string.history_updated_metadata), context.getString(R.string.history_metadata))
                        refreshHistory()
                        _uiState.value = UiState.Success(context.getString(R.string.success_metadata_updated), context.getString(R.string.success_metadata_updated), listOf(destUri))
                    } else {
                        com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                        _uiState.value = UiState.Error(result.exceptionOrNull()?.message ?: context.getString(R.string.error_update_metadata_failed))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_update_metadata_failed))
                }
            }
        }
    }

    fun clearMetadata(context: Context, sourceUri: Uri, destUri: Uri) {
        tryAdmitOperation(onReject = { com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri) }) {
            if (com.pdfchemy.app.security.SourcePreservationPolicy.isSameDocument(context, sourceUri, destUri)) {
                com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
                _uiState.value = UiState.Error(context.getString(R.string.error_destination_same_as_source))
                return@tryAdmitOperation
            }
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
                try {
                    val result = metadataManager.clearMetadata(context, sourceUri, destUri)
                    if (result.isSuccess) {
                        markOutputPublished(destUri)
                        recordHistoryAsync(destUri, context.getString(R.string.history_cleared_metadata), context.getString(R.string.history_metadata))
                        refreshHistory()
                        _uiState.value = UiState.Success(context.getString(R.string.success_metadata_removed), context.getString(R.string.success_metadata_stripped), listOf(destUri))
                    } else {
                        com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                        _uiState.value = UiState.Error(result.exceptionOrNull()?.message ?: context.getString(R.string.error_remove_metadata_failed))
                    }
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_remove_metadata_failed))
                }
            }
        }
    }

    // =============================================================================================
    // [FEATURE: Split PDFs (Range / All)] (FEATURES_REGISTRY Android §2: Page Studio & Organization)
    // =============================================================================================
    fun splitPdf(context: Context, sourceUri: Uri, destTreeUri: Uri, pageRange: String? = null) {
        tryAdmitOperation {
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val directory = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, destTreeUri)
                if (directory == null || !directory.exists()) {
                    _uiState.value = UiState.Error(context.getString(R.string.msg_invalid_folder))
                    return@launch
                }

                val baseName = com.pdfchemy.app.utils.FileUtils.getFileName(context, sourceUri)?.substringBeforeLast(".") ?: "split_doc"

                val results = PdfManipulator.splitPdf(context, sourceUri, directory, baseName, pageRange)
                recordHistoryAsync(destTreeUri, context.getString(R.string.history_split_pdf_folder), context.getString(R.string.desc_split))
                refreshHistory()
                _uiState.value = UiState.Success(context.getString(R.string.success_split_complete), context.getString(R.string.success_split_success), results, destTreeUri)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_split_pdf_failed))
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Split by Blank Pages] (FEATURES_REGISTRY Android §2: Page Studio & Organization)
    // =============================================================================================
    fun splitByBlankPages(context: Context, sourceUri: Uri, destTreeUri: Uri) {
        tryAdmitOperation {
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val directory = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, destTreeUri)
                if (directory == null || !directory.exists()) {
                    _uiState.value = UiState.Error(context.getString(R.string.msg_invalid_folder))
                    return@launch
                }
                val baseName = com.pdfchemy.app.utils.FileUtils.getFileName(context, sourceUri)?.substringBeforeLast(".") ?: "split_doc"
                val results = PdfManipulator.splitByBlankPages(context, sourceUri, directory, baseName)
                if (results.isEmpty()) {
                    _uiState.value = UiState.Error(context.getString(R.string.error_no_blank_dividers))
                    return@launch
                }
                recordHistoryAsync(destTreeUri, context.getString(R.string.history_split_pdf_folder), context.getString(R.string.desc_split))
                refreshHistory()
                _uiState.value = UiState.Success(context.getString(R.string.success_split_complete), context.getString(R.string.split_blank_pages_found, results.size), results, destTreeUri)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_split_blank_failed))
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Split by Bookmarks / Chapters] (FEATURES_REGISTRY Android §2: Page Studio & Organization)
    // =============================================================================================
    fun splitByBookmarks(context: Context, sourceUri: Uri, destTreeUri: Uri) {
        tryAdmitOperation {
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val directory = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, destTreeUri)
                if (directory == null || !directory.exists()) {
                    _uiState.value = UiState.Error(context.getString(R.string.msg_invalid_folder))
                    return@launch
                }
                val baseName = com.pdfchemy.app.utils.FileUtils.getFileName(context, sourceUri)?.substringBeforeLast(".") ?: "split_doc"
                val results = PdfManipulator.splitByBookmarks(context, sourceUri, directory, baseName)
                if (results.isEmpty()) {
                    _uiState.value = UiState.Error(context.getString(R.string.split_no_bookmarks))
                    return@launch
                }
                recordHistoryAsync(destTreeUri, context.getString(R.string.history_split_pdf_folder), context.getString(R.string.desc_split))
                refreshHistory()
                _uiState.value = UiState.Success(context.getString(R.string.success_split_complete), context.getString(R.string.split_bookmarks_found, results.size), results, destTreeUri)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_split_bookmarks_failed))
            }
        }
        }
    }


    // =============================================================================================
    // [FEATURE: Delete Pages] (FEATURES_REGISTRY Android §2: Page Studio & Organization)
    // =============================================================================================
    fun deletePages(context: Context, sourceUri: Uri, destUri: Uri, pageRange: String) {
        tryAdmitOperation {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                PdfManipulator.deletePages(context, sourceUri, destUri, pageRange)
                recordHistoryAsync(destUri, com.pdfchemy.app.utils.FileUtils.getFileName(context, destUri) ?: context.getString(R.string.history_unknown), context.getString(R.string.history_organize))
                refreshHistory()
                _uiState.value = UiState.Success(context.getString(R.string.success_pages_deleted), context.getString(R.string.success_pages_removed), listOf(destUri))
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_delete_pages_failed))
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Extract Images from PDF] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun extractImagesFromPdf(pdfUri: Uri, outputDirectory: androidx.documentfile.provider.DocumentFile, context: Context, onComplete: (Int, Int) -> Unit) {
        tryAdmitOperation(onReject = { onComplete(0, 1) }) {
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch(Dispatchers.IO) {
            var extractedCount = 0
            var errorCount = 0
            var temporaryFrames: File? = null
            var completed = false
            val createdOutputs = mutableListOf<DocumentFile>()
            try {
                val tempZip = File.createTempFile("images_", ".frames", context.cacheDir)
                temporaryFrames = tempZip
                val resultJson = com.pdfchemy.app.logic.PdfGateway.executeEngine(
                    context, "IMAGE_EXTRACT_FRAMED", pdfUri, Uri.fromFile(tempZip), "{}"
                )

                java.io.DataInputStream(FileInputStream(tempZip)).use { input ->
                    var total = 0L
                    while (true) {
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        val size = input.readInt()
                        if (size == -1) break
                        require(size in 1..16 * 1024 * 1024 && extractedCount < com.pdfchemy.app.security.SecurityLimits.MAX_OUTPUT_FILES)
                        total += size
                        require(total <= com.pdfchemy.app.security.SecurityLimits.MAX_OUTPUT_BYTES)
                        val newFile = com.pdfchemy.app.logic.OutputPolicy.createCopy(outputDirectory, "image/jpeg", "image_${extractedCount + 1}.jpg") ?: error("Cannot create image output")
                        createdOutputs.add(newFile)
                        val handle = com.pdfchemy.app.security.PublicationCoordinator.acquire(listOf(newFile.uri), size.toLong())
                        val cancelHook = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                            if (cause != null) handle.abort()
                        }
                        try {
                            requireNotNull(context.contentResolver.openOutputStream(newFile.uri, "wt")) { "Cannot open image output" }.use { output ->
                                handle.registerStream(output).use {
                                    val writer = com.pdfchemy.app.jail.CancellableProviderWriter.create(output)
                                    val buffer = ByteArray(8192)
                                    var remaining = size
                                    while (remaining > 0) {
                                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                                        val read = minOf(remaining, buffer.size)
                                        input.readFully(buffer, 0, read)
                                        writer.write(buffer, read)
                                        remaining -= read
                                    }
                                }
                            }
                        } finally {
                            cancelHook?.dispose()
                            handle.close()
                        }
                        extractedCount++
                    }
                }
                tempZip.delete()
                createdOutputs.forEach { com.pdfchemy.app.logic.OutputPolicy.markPublished(it.uri) }
                completed = true

                withContext(Dispatchers.Main) {
                    if (extractedCount > 0) {
                        recordCompletedOpportunity("extract_images", createdOutputs.map { it.uri })
                    }
                    recordHistoryAsync(outputDirectory.uri, context.getString(R.string.history_extracted_images_folder), context.getString(R.string.history_extract_images))
                    refreshHistory()
                    onComplete(extractedCount, errorCount)
                    _uiState.value = UiState.Idle
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLogger.e("Exception in MainViewModel", e)
                withContext(Dispatchers.Main) {
                    onComplete(0, errorCount + 1)
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                }
            } finally {
                temporaryFrames?.delete()
                if (!completed) {
                    createdOutputs.forEach { doc ->
                        val deleted = com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(doc)
                        if (!deleted && runCatching { doc.delete() }.getOrDefault(false)) {
                            com.pdfchemy.app.logic.OutputPolicy.markPublished(doc.uri)
                        }
                    }
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Rotate Pages] (FEATURES_REGISTRY Android §2: Page Studio & Organization)
    // =============================================================================================
    fun rotatePdf(context: Context, sourceUri: Uri, destUri: Uri, degrees: Int, pageRange: String = "") {
        tryAdmitOperation {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
                try {
                    PdfManipulator.rotatePdf(context, sourceUri, destUri, degrees, pageRange)
                    withContext(Dispatchers.Main) {
                        recordHistoryAsync(destUri, context.getString(R.string.history_rotated_pdf), context.getString(R.string.history_rotate_pdf))
                        refreshHistory()
                        _uiState.value = UiState.Success(context.getString(R.string.success_title), context.getString(R.string.success_doc_saved), listOf(destUri))
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    AppLogger.e("Exception in MainViewModel", e)
                    withContext(Dispatchers.Main) {
                        _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    }
                }
            }
        }
    }

    // =============================================================================================
    // [FEATURE: Extract Plain Text from PDF] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun extractTextFromPdf(context: Context, sourceUri: Uri, destUri: Uri) {
        tryAdmitOperation(onReject = { com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri) }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
                try {
                    val success = PdfTextExtractor.extractText(context, sourceUri, destUri)
                    withContext(Dispatchers.Main) {
                        if (success) {
                            markOutputPublished(destUri)
                            recordHistoryAsync(destUri, context.getString(R.string.history_extracted_text), context.getString(R.string.history_pdf_to_text))
                            refreshHistory()
                            _uiState.value = UiState.Success(context.getString(R.string.success_title), context.getString(R.string.success_doc_saved), listOf(destUri))
                        } else {
                            com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                            _uiState.value = UiState.Error(context.getString(R.string.msg_error_unknown))
                        }
                    }
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    AppLogger.e("Exception in MainViewModel", e)
                    com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                    withContext(Dispatchers.Main) {
                        _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    }
                }
            }
        }
    }

    // =============================================================================================
    // [FEATURE: Image Compressor & Batch Image Studio] (FEATURES_REGISTRY Android §1: Compression)
    // =============================================================================================
    fun compressImage(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        quality: Int,
        format: ImageOutputFormat,
        maxDimension: Int,
        stripExif: Boolean,
        onResult: (ImageCompressionResult) -> Unit
    ) {
        tryAdmitOperation(onReject = {
            onResult(ImageCompressionResult(false, 0L, 0L, 0, 0, "", context.getString(R.string.error_operation_in_progress)))
        }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val result = ImageCompressor.compressImage(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    quality = quality,
                    targetFormat = format,
                    maxDimension = maxDimension,
                    stripExif = stripExif
                )
                withContext(Dispatchers.Main) {
                    if (result.success) {
                        recordCompletedOpportunity("compress_image", listOf(destUri))
                        markOutputPublished(destUri)
                        com.pdfchemy.app.logic.OutputPolicy.markPublished(destUri)
                        recordHistoryAsync(
                            destUri,
                            context.getString(R.string.history_compressed_image),
                            context.getString(R.string.menu_compress_image)
                        )
                        refreshHistory()
                        _uiState.value = UiState.Idle
                    } else {
                        _uiState.value = UiState.Error(result.error ?: context.getString(R.string.error))
                    }
                    onResult(result)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLogger.e("Exception in compressImage", e)
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_image_compression_failed))
                    onResult(
                        ImageCompressionResult(
                            success = false,
                            originalSize = 0L,
                            compressedSize = 0L,
                            width = 0,
                            height = 0,
                            format = "",
                            error = e.message
                        )
                    )
                }
            }
        }
        }
    }

    fun compressImageToTargetSize(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        targetSizeBytes: Long,
        format: ImageOutputFormat,
        stripExif: Boolean,
        onResult: (ImageCompressionResult) -> Unit
    ) {
        tryAdmitOperation(onReject = {
            onResult(ImageCompressionResult(false, 0L, 0L, 0, 0, "", context.getString(R.string.error_operation_in_progress)))
        }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val result = ImageCompressor.compressToTargetSize(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    targetSizeBytes = targetSizeBytes,
                    targetFormat = format,
                    stripExif = stripExif
                )
                withContext(Dispatchers.Main) {
                    if (result.success) {
                        recordCompletedOpportunity("compress_image", listOf(destUri))
                        markOutputPublished(destUri)
                        com.pdfchemy.app.logic.OutputPolicy.markPublished(destUri)
                        recordHistoryAsync(
                            destUri,
                            context.getString(R.string.history_compressed_image),
                            context.getString(R.string.menu_compress_image)
                        )
                        refreshHistory()
                        _uiState.value = UiState.Idle
                    } else {
                        _uiState.value = UiState.Error(result.error ?: context.getString(R.string.error))
                    }
                    onResult(result)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                AppLogger.e("Exception in compressImageToTargetSize", e)
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_target_compression_failed))
                    onResult(
                        ImageCompressionResult(
                            success = false,
                            originalSize = 0L,
                            compressedSize = 0L,
                            width = 0,
                            height = 0,
                            format = "",
                            error = e.message
                        )
                    )
                }
            }
        }
        }
    }

    fun compressBatchImages(
        context: Context,
        sourceUris: List<Uri>,
        outputDirectory: DocumentFile,
        quality: Int,
        format: ImageOutputFormat,
        maxDimension: Int,
        stripExif: Boolean,
        onComplete: (BatchImageCompressionResult) -> Unit
    ) {
        tryAdmitOperation(onReject = {
            onComplete(
                BatchImageCompressionResult(
                    totalCount = 0,
                    successCount = 0,
                    failureCount = 0,
                    totalOriginalBytes = 0L,
                    totalCompressedBytes = 0L,
                    outputUris = emptyList(),
                    errors = listOf(context.getString(R.string.error_operation_in_progress))
                )
            )
        }) {
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val outputUris = Collections.synchronizedList(mutableListOf<Uri>())
                val errors = Collections.synchronizedList(mutableListOf<String>())
                val totalOriginalBytes = AtomicLong(0L)
                val totalCompressedBytes = AtomicLong(0L)
                val successCount = AtomicInteger(0)
                val failureCount = AtomicInteger(0)
                val completedCount = AtomicInteger(0)
                val semaphore = Semaphore(1)

                coroutineScope {
                    sourceUris.mapIndexed { index, uri ->
                        launch(Dispatchers.IO) {
                            semaphore.withPermit {
                                val fileName = com.pdfchemy.app.utils.FileUtils.getFileName(context, uri) ?: "image_${index + 1}.jpg"
                                val baseName = fileName.substringBeforeLast(".")
                                val resolvedFormat = if (format == ImageOutputFormat.ORIGINAL) {
                                    ImageCompressor.resolveOutputFormat(format, ImageCompressor.analyzeImage(context, uri).mimeType)
                                } else format
                                val ext = resolvedFormat.extension
                                val mime = resolvedFormat.mimeType

                                val originalSize = ImageCompressor.getUriFileSize(context, uri)
                                totalOriginalBytes.addAndGet(originalSize)

                                val targetFile = com.pdfchemy.app.logic.OutputPolicy.createCopy(outputDirectory, mime, "${baseName}_compressed.$ext")
                                addPendingOutputUri(targetFile.uri)
                                val result = try { ImageCompressor.compressImage(
                                    context = context,
                                    sourceUri = uri,
                                    destUri = targetFile.uri,
                                    quality = quality,
                                    targetFormat = resolvedFormat,
                                    maxDimension = maxDimension,
                                    stripExif = stripExif
                                ) } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    runCatching { targetFile.delete() }
                                    removePendingOutputUri(targetFile.uri)
                                    throw cancelled
                                }

                                if (result.success) {
                                    markOutputPublished(targetFile.uri)
                                    successCount.incrementAndGet()
                                    totalCompressedBytes.addAndGet(result.compressedSize)
                                    outputUris.add(targetFile.uri)
                                } else {
                                    failureCount.incrementAndGet()
                                    errors.add("$fileName: ${result.error ?: context.getString(R.string.error_compression_failed_short)}")
                                    targetFile.delete()
                                    removePendingOutputUri(targetFile.uri)
                                }

                                val done = completedCount.incrementAndGet()
                                withContext(Dispatchers.Main) {
                                    _uiState.value = UiState.BatchProcessing(done, sourceUris.size, fileName, completed = done)
                                }
                            }
                        }
                    }.joinAll()
                }

                val batchResult = BatchImageCompressionResult(
                    totalCount = sourceUris.size,
                    successCount = successCount.get(),
                    failureCount = failureCount.get(),
                    totalOriginalBytes = totalOriginalBytes.get(),
                    totalCompressedBytes = totalCompressedBytes.get(),
                    outputUris = ArrayList(outputUris),
                    errors = ArrayList(errors)
                )

                withContext(Dispatchers.Main) {
                    if (outputUris.isNotEmpty()) {
                        recordCompletedOpportunity("compress_images_batch", ArrayList(outputUris))
                        recordHistoryAsync(
                            outputDirectory.uri,
                            context.getString(R.string.history_compressed_images_folder),
                            context.getString(R.string.menu_compress_image)
                        )
                        refreshHistory()
                    }
                    _uiState.value = UiState.Idle
                    onComplete(batchResult)
                }
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _uiState.value = UiState.Error(error.message ?: context.getString(R.string.msg_error_unknown))
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Visual PDF Editor] (FEATURES_REGISTRY Android §4: Form Filling & Document Editing)
    // =============================================================================================
    fun exportEditedPdf(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        modifications: Map<Int, com.pdfchemy.app.logic.PageModification>,
        onCancelled: () -> Unit = {},
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(false) }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            val result = com.pdfchemy.app.logic.PdfEditor.exportModifiedPdf(
                context = context,
                sourceUri = sourceUri,
                destUri = destUri,
                modifications = modifications
            )
            withContext(Dispatchers.Main) {
                if (result.isSuccess) {
                    recordCompletedOpportunity("export_edited_pdf", listOf(destUri))
                    markOutputPublished(destUri)
                    com.pdfchemy.app.logic.OutputPolicy.markPublished(destUri)
                    recordHistoryAsync(
                        destUri,
                        context.getString(R.string.history_edited_pdf),
                        context.getString(R.string.menu_edit_pdf)
                    )
                    refreshHistory()
                    _uiState.value = UiState.Idle
                    onComplete(true)
                } else {
                    val errorMsg = result.exceptionOrNull()?.message ?: context.getString(R.string.error)
                    _uiState.value = UiState.Error(errorMsg)
                    onComplete(false)
                }
            }
            }.also { job ->
                job.invokeOnCompletion { cause ->
                    if (cause is kotlinx.coroutines.CancellationException) {
                        viewModelScope.launch { onCancelled() }
                    }
                }
            }
        }
    }

    // =============================================================================================
    // [FEATURE: Encrypt / Password Protect] (FEATURES_REGISTRY Android §5: Security, Privacy & Compliance)
    // =============================================================================================
    fun protectPdf(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        userPassword: String,
        ownerPassword: String = userPassword,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(false) }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                com.pdfchemy.app.logic.PdfManipulator.protectPdf(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    userPassword = userPassword,
                    ownerPassword = ownerPassword
                )
                withContext(Dispatchers.Main) {
                    recordHistoryAsync(
                        destUri,
                        context.getString(R.string.history_protected_pdf),
                        context.getString(R.string.menu_protect_pdf)
                    )
                    refreshHistory()
                    _uiState.value = UiState.Success(
                        context.getString(R.string.title_protect_success),
                        context.getString(R.string.desc_protect_success),
                        listOf(destUri)
                    )
                    onComplete(true)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Decrypt / Unlock PDF] (FEATURES_REGISTRY Android §5: Security, Privacy & Compliance)
    // =============================================================================================
    fun unlockPdf(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        password: String,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(false) }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                com.pdfchemy.app.logic.PdfManipulator.unlockPdf(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    password = password
                )
                withContext(Dispatchers.Main) {
                    recordHistoryAsync(
                        destUri,
                        context.getString(R.string.history_unlocked_pdf),
                        context.getString(R.string.menu_unlock_pdf)
                    )
                    refreshHistory()
                    _uiState.value = UiState.Success(
                        context.getString(R.string.title_unlock_success),
                        context.getString(R.string.desc_unlock_success),
                        listOf(destUri)
                    )
                    onComplete(true)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.error_invalid_password))
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: PDF to High-Res Images] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun convertPdfToImages(
        context: Context,
        sourceUri: Uri,
        outputDirectory: androidx.documentfile.provider.DocumentFile,
        baseName: String,
        formatName: String = "JPEG",
        quality: Int = 90,
        targetWidth: Int = 1440,
        onComplete: (List<Uri>) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(emptyList()) }) {
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val uris = com.pdfchemy.app.logic.PdfManipulator.convertPdfToImages(
                    context = context,
                    sourceUri = sourceUri,
                    outputDirectory = outputDirectory,
                    baseName = baseName,
                    formatName = formatName,
                    quality = quality,
                    targetWidth = targetWidth
                )
                withContext(Dispatchers.Main) {
                    if (uris.isNotEmpty()) {
                        recordHistoryAsync(
                            outputDirectory.uri,
                            context.getString(R.string.history_pdf_to_images_folder),
                            context.getString(R.string.menu_pdf_to_images)
                        )
                        refreshHistory()
                    }
                    _uiState.value = UiState.Success(
                        context.getString(R.string.title_pdf_to_images_success),
                        context.getString(R.string.desc_pdf_to_images_success, uris.size),
                        uris
                    )
                    onComplete(uris)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(emptyList())
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: AcroForm Interactive Filler] (FEATURES_REGISTRY Android §4: Form Filling & Editing)
    // =============================================================================================
    fun fillAndSaveForm(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        fieldValues: Map<String, String>,
        flatten: Boolean = false,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(false) }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val success = com.pdfchemy.app.logic.AcroFormEngine.fillAndSaveForm(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    fieldData = fieldValues,
                    flatten = flatten
                )
                withContext(Dispatchers.Main) {
                    if (success) {
                        recordHistoryAsync(
                            destUri,
                            context.getString(R.string.history_filled_form),
                            context.getString(R.string.menu_fill_form)
                        )
                        refreshHistory()
                        _uiState.value = UiState.Success(
                            context.getString(R.string.title_form_save_success),
                            context.getString(R.string.desc_form_save_success),
                            listOf(destUri)
                        )
                    } else {
                        _uiState.value = UiState.Error(context.getString(R.string.error_form_save_failed))
                    }
                    onComplete(success)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: On-Device OCR] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun createSearchablePdf(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        options: com.pdfchemy.app.jail.OcrOptions = com.pdfchemy.app.jail.OcrOptions(),
        onProgress: (current: Int, total: Int) -> Unit = { _, _ -> },
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(false) }) {
            val progressTicket = ocrProgressRequests.begin()
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing(R.string.ocr_processing_generic)
            activeJob = viewModelScope.launch {
            try {
                val result = com.pdfchemy.app.logic.PdfOcrEngine.createSearchablePdf(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    options = options,
                    onProgress = { current, total ->
                        viewModelScope.launch(Dispatchers.Main) {
                            if (ocrProgressRequests.isCurrent(progressTicket)) {
                                _uiState.value = UiState.Processing(R.string.ocr_processing_generic, current, total)
                                onProgress(current, total)
                            }
                        }
                    },
                    onSaving = {
                        viewModelScope.launch(Dispatchers.Main) {
                            if (ocrProgressRequests.isCurrent(progressTicket)) _uiState.value = UiState.Processing(R.string.ocr_saving_pdf)
                        }
                    }
                )
                withContext(Dispatchers.Main) {
                    if (!ocrProgressRequests.isCurrent(progressTicket)) return@withContext
                    ocrProgressRequests.invalidate()
                    if (result != null) {
                        recordHistoryAsync(
                            destUri,
                            context.getString(R.string.history_searchable_ocr_pdf),
                            context.getString(R.string.menu_ocr_pdf)
                        )
                        refreshHistory()
                        _uiState.value = UiState.Success(
                            context.getString(R.string.title_ocr_success),
                            context.getString(R.string.desc_ocr_success, result.recognized, result.existing,
                                result.noText, result.skipped),
                            listOf(destUri)
                        )
                    } else {
                        _uiState.value = UiState.Error(context.getString(R.string.error_ocr_failed))
                    }
                    onComplete(result != null)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                withContext(Dispatchers.Main) {
                    if (!ocrProgressRequests.isCurrent(progressTicket)) return@withContext
                    ocrProgressRequests.invalidate()
                    val message = if (e is com.pdfchemy.app.logic.OcrPageFailure) {
                        ErrorPresentation.ocrPageMessage(context, e)
                    } else context.getString(R.string.error_ocr_failed)
                    _uiState.value = UiState.Error(message, ocrReport = e as? com.pdfchemy.app.logic.OcrPageFailure)
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Permanent Smart Redaction] (FEATURES_REGISTRY Android §5: Security, Privacy & Compliance)
    // =============================================================================================
    fun applyRedactions(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        redactions: List<com.pdfchemy.app.logic.RedactionBox>,
        config: com.pdfchemy.app.logic.RedactionConfig = com.pdfchemy.app.logic.RedactionConfig(),
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        tryAdmitOperation(onReject = { onComplete?.invoke(false) }) {
            try {
                com.pdfchemy.app.security.SourcePreservationPolicy.requireSeparateDestination(context, sourceUri, destUri)
            } catch (e: Exception) {
                _uiState.value = UiState.Error(
                    context.getString(R.string.error_redaction_failed),
                    e.localizedMessage
                )
                onComplete?.invoke(false)
                return@tryAdmitOperation
            }

            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing(R.string.tool_redact)

            activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = com.pdfchemy.app.logic.PdfRedactionEngine.applyRedactions(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    redactions = redactions,
                    config = config
                )
                if (result.isSuccess) {
                    markOutputPublished(destUri)
                    com.pdfchemy.app.logic.OutputPolicy.markPublished(destUri)
                    withContext(Dispatchers.Main) {
                        refreshHistory()
                        _uiState.value = UiState.Success(
                            context.getString(R.string.title_redaction_success),
                            context.getString(R.string.desc_redaction_success, result.getOrThrow()),
                            listOf(destUri)
                        )
                        onComplete?.invoke(true)
                    }
                } else {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
                    }
                    withContext(Dispatchers.Main) {
                        _uiState.value = UiState.Error(
                            context.getString(R.string.error_redaction_failed),
                            result.exceptionOrNull()?.localizedMessage
                        )
                        onComplete?.invoke(false)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
                }
                throw e
            } catch (e: Exception) {
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
                }
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(
                        context.getString(R.string.error_redaction_failed),
                        e.localizedMessage
                    )
                    onComplete?.invoke(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Visual Signer] (FEATURES_REGISTRY Android §4: Form Filling & Document Editing)
    // =============================================================================================
    fun applySignatures(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        signatures: List<com.pdfchemy.app.logic.PlacedSignature>,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(false) }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val success = com.pdfchemy.app.logic.SignatureEngine.applySignatures(
                    context = context,
                    sourceUri = sourceUri,
                    destUri = destUri,
                    signatures = signatures
                )
                withContext(Dispatchers.Main) {
                    if (success) {
                        recordHistoryAsync(
                            destUri,
                            context.getString(R.string.history_signed_pdf),
                            context.getString(R.string.menu_sign_pdf)
                        )
                        refreshHistory()
                        _uiState.value = UiState.Success(
                            context.getString(R.string.title_sign_success),
                            context.getString(R.string.desc_sign_success),
                            listOf(destUri)
                        )
                    } else {
                        _uiState.value = UiState.Error(context.getString(R.string.error_sign_failed))
                    }
                    onComplete(success)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Office Export (Word / Excel / PPTX)] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun exportPdfToOffice(
        context: Context,
        sourceUri: Uri,
        destUri: Uri,
        format: com.pdfchemy.app.logic.OfficeFormat,
        powerPointEditableText: Boolean = false,
        wordRecognizeScans: Boolean = true,
        wordPageImages: Boolean = false,
        presentationGraphics: Boolean = false,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = { onComplete(false) }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            val result = when (format) {
                com.pdfchemy.app.logic.OfficeFormat.WORD -> com.pdfchemy.app.logic.OfficeExportEngine.exportToWord(
                    context, sourceUri, destUri, recognizeScans = wordRecognizeScans, pageImages = wordPageImages
                )
                com.pdfchemy.app.logic.OfficeFormat.EXCEL -> com.pdfchemy.app.logic.OfficeExportEngine.exportToExcel(context, sourceUri, destUri)
                com.pdfchemy.app.logic.OfficeFormat.POWERPOINT -> com.pdfchemy.app.logic.OfficeExportEngine.exportToPowerPoint(
                    context, sourceUri, destUri, editableText = powerPointEditableText,
                    includeGraphics = presentationGraphics
                )
            }
            withContext(Dispatchers.Main) {
                result.onSuccess { report ->
                    recordHistoryAsync(
                        destUri,
                        report.format.displayName,
                        context.getString(R.string.desc_office_export_success, report.pageCount)
                    )
                    refreshHistory()
                    _uiState.value = UiState.Success(
                        context.getString(R.string.title_office_export_success),
                        context.getString(R.string.desc_office_export_success, report.pageCount),
                        listOf(destUri)
                    )
                    onComplete(true)
                }.onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Markdown Studio] (FEATURES_REGISTRY Android §3: Creation & Conversion)
    // =============================================================================================
    fun convertMarkdownToPdf(
        context: Context,
        markdownText: String,
        destUri: Uri,
        documentTitle: String,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = {
            com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
            onComplete(false)
        }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val result = com.pdfchemy.app.logic.MarkdownEngine.markdownToPdf(
                    context = context,
                    markdownText = markdownText,
                    destPdfUri = destUri,
                    documentTitle = documentTitle
                )
                withContext(Dispatchers.Main) {
                    if (result.isSuccess) {
                        markOutputPublished(destUri)
                        recordHistoryAsync(
                            destUri,
                            documentTitle.ifBlank { "Document.pdf" },
                            context.getString(R.string.menu_markdown_studio)
                        )
                        refreshHistory()
                        _uiState.value = UiState.Success(
                            context.getString(R.string.title_md_to_pdf_success),
                            context.getString(R.string.desc_md_to_pdf_success),
                            listOf(destUri)
                        )
                        onComplete(true)
                    } else {
                        com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                        _uiState.value = UiState.Error(
                            context.getString(R.string.error_md_to_pdf_failed),
                            result.exceptionOrNull()?.localizedMessage ?: ""
                        )
                        onComplete(false)
                    }
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(false)
                }
            }
        }
        }
    }

    fun saveMarkdownDocument(
        context: Context,
        markdownText: String,
        destUri: Uri,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = {
            com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destUri)
            onComplete(false)
        }) {
            addPendingOutputUri(destUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                com.pdfchemy.app.logic.TextOutputPublisher.publish(context, destUri) { markdownText }
                val fileName = com.pdfchemy.app.utils.FileUtils.getFileName(context, destUri)
                    ?: context.getString(R.string.menu_markdown_studio)
                withContext(Dispatchers.Main) {
                    markOutputPublished(destUri)
                    recordHistoryAsync(
                        destUri,
                        fileName,
                        context.getString(R.string.menu_markdown_studio)
                    )
                    refreshHistory()
                    _uiState.value = UiState.Success(
                        context.getString(R.string.title_save_md_success),
                        context.getString(R.string.desc_save_md_success),
                        listOf(destUri)
                    )
                    onComplete(true)
                }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destUri, false)
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(
                        context.getString(R.string.error_save_md_failed),
                        e.localizedMessage ?: ""
                    )
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Image Replacer] (FEATURES_REGISTRY Android §4: Form Filling & Document Editing)
    // =============================================================================================
    fun replaceEmbeddedImage(
        context: Context,
        sourcePdfUri: Uri,
        destPdfUri: Uri,
        pageIndex: Int,
        resourceName: String,
        replacementBitmap: Bitmap,
        isLossless: Boolean = true,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = {
            com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destPdfUri)
            onComplete(false)
        }) {
            if (com.pdfchemy.app.security.SourcePreservationPolicy.isSameDocument(context, sourcePdfUri, destPdfUri)) {
                com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destPdfUri)
                _uiState.value = UiState.Error(context.getString(R.string.error_destination_same_as_source))
                onComplete(false)
                return@tryAdmitOperation
            }
            addPendingOutputUri(destPdfUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val result = com.pdfchemy.app.logic.PdfImageReplacerEngine.replaceEmbeddedImage(
                    context,
                    sourcePdfUri,
                    destPdfUri,
                    pageIndex,
                    resourceName,
                    replacementBitmap,
                    isLossless
                )
                withContext(Dispatchers.Main) {
                    result.onSuccess {
                        markOutputPublished(destPdfUri)
                        refreshHistory()
                        _uiState.value = UiState.Success(
                            context.getString(R.string.title_image_replace_success),
                            context.getString(R.string.desc_image_replace_success),
                            listOf(destPdfUri)
                        )
                        onComplete(true)
                    }.onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destPdfUri, false)
                        _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                        onComplete(false)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destPdfUri, false)
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(false)
                }
            }
        }
        }
    }

    // =============================================================================================
    // [FEATURE: Find & Replace Text] (FEATURES_REGISTRY Android §4: Form Filling & Document Editing)
    // =============================================================================================
    fun replaceTextOccurrences(
        context: Context,
        sourcePdfUri: Uri,
        destPdfUri: Uri,
        findText: String,
        replaceText: String,
        matchCase: Boolean,
        onComplete: (Boolean) -> Unit
    ) {
        tryAdmitOperation(onReject = {
            com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destPdfUri)
            onComplete(false)
        }) {
            if (com.pdfchemy.app.security.SourcePreservationPolicy.isSameDocument(context, sourcePdfUri, destPdfUri)) {
                com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, destPdfUri)
                _uiState.value = UiState.Error(context.getString(R.string.error_destination_same_as_source))
                onComplete(false)
                return@tryAdmitOperation
            }
            addPendingOutputUri(destPdfUri)
            _uiState.value = UiState.Processing()
            activeJob = viewModelScope.launch {
            try {
                val result = com.pdfchemy.app.logic.PdfFindAndReplaceEngine.replaceAll(
                    context,
                    sourcePdfUri,
                    destPdfUri,
                    findText,
                    replaceText,
                    matchCase
                )
                withContext(Dispatchers.Main) {
                    result.onSuccess { count ->
                        markOutputPublished(destPdfUri)
                        refreshHistory()
                        _uiState.value = UiState.Success(
                            context.getString(R.string.title_find_replace_success),
                            context.getString(R.string.desc_find_replace_success, count),
                            listOf(destPdfUri)
                        )
                        onComplete(true)
                    }.onFailure { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destPdfUri, false)
                        _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                        onComplete(false)
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.pdfchemy.app.logic.OutputPolicy.finalizeOutput(context, destPdfUri, false)
                withContext(Dispatchers.Main) {
                    _uiState.value = UiState.Error(e.message ?: context.getString(R.string.msg_error_unknown))
                    onComplete(false)
                }
            }
        }
        }
    }

    fun notifyRecoveryWarning(title: String, coverage: String, output: Uri) {
        markOutputPublished(output)
        com.pdfchemy.app.logic.OutputPolicy.markPublished(output)
        _uiState.value = UiState.Warning(title, coverage, listOf(output))
        recordHistoryAsync(output, title, coverage)
    }

    fun notifySuccess(title: String, message: String, outputUri: Uri? = null) {
        if (outputUri != null) {
            recordHistoryAsync(outputUri, title, message)
        }
        refreshHistory()
        if (outputUri != null) {
            markOutputPublished(outputUri)
            com.pdfchemy.app.logic.OutputPolicy.markPublished(outputUri)
        }
        _uiState.value = UiState.Success(title, message, listOfNotNull(outputUri))
    }

    fun notifyError(message: String, technicalDetails: String? = null) {
        _uiState.value = UiState.Error(message, technicalDetails)
    }

    fun showSuccessToast(title: String, message: String, outputUri: Uri? = null) {
        outputUri?.let {
            recordHistoryAsync(it, title, message)
            refreshHistory()
            markOutputPublished(it)
            com.pdfchemy.app.logic.OutputPolicy.markPublished(it)
        }
        _uiState.value = UiState.Success(title, message, listOfNotNull(outputUri))
    }

    fun showErrorToast(title: String, message: String, technicalDetails: String? = null, failedOutputUri: Uri? = null) {
        failedOutputUri?.let { uri ->
            val context = getApplication<Application>()
            com.pdfchemy.app.logic.OutputPolicy.deleteIfFresh(context, uri)
        }
        _uiState.value = UiState.Error(if (message.isBlank()) title else "$title: $message", technicalDetails)
    }
}
