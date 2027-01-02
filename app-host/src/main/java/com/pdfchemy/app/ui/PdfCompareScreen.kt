package com.pdfchemy.app.ui

import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.DocumentDiffSummary
import com.pdfchemy.app.logic.PdfDiffEngine
import com.pdfchemy.app.logic.VisualDiffStatus
import com.pdfchemy.app.utils.FileUtils
import com.pdfchemy.app.logic.DocumentActions
import com.pdfchemy.app.logic.StagedSelectionOwner
import com.pdfchemy.app.utils.ResourceTransferOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

enum class CompareViewMode {
    VISUAL_OVERLAY,
    TEXT_CHANGES
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfCompareScreen(
    viewModel: MainViewModel,
    onBack: () -> Unit
) {
    SecureScreenContent()
    androidx.activity.compose.BackHandler { onBack() }
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()

    val continuityUri by viewModel.continuityDocumentUri.collectAsState()
    var doc1Uri by remember { mutableStateOf<Uri?>(continuityUri) }
    var doc2Uri by remember { mutableStateOf<Uri?>(null) }

    var diffSummary by remember { mutableStateOf<DocumentDiffSummary?>(null) }
    var isComparing by remember { mutableStateOf(false) }
    var currentPageIndex by remember { mutableIntStateOf(0) }
    var viewMode by remember { mutableStateOf(CompareViewMode.VISUAL_OVERLAY) }

    var firstRange by rememberSaveable { mutableStateOf("") }
    var secondRange by rememberSaveable { mutableStateOf("") }
    var comparisonError by remember { mutableStateOf<String?>(null) }
    var comparisonJob by remember { mutableStateOf<Job?>(null) }
    var isSharing by remember { mutableStateOf(false) }
    val selectedSources = remember { StagedSelectionOwner() }
    val currentDiffSummary by rememberUpdatedState(diffSummary)
    DisposableEffect(Unit) {
        selectedSources.retainOnly(listOfNotNull(doc1Uri, doc2Uri))
        onDispose {
            selectedSources.close()
            currentDiffSummary?.recyclePreviews()
        }
    }

    fun runComparison(u1: Uri, u2: Uri) {
        if (isComparing) return
        diffSummary?.recyclePreviews()
        diffSummary = null
        comparisonError = null
        isComparing = true
        val range1 = firstRange
        val range2 = secondRange
        comparisonJob = coroutineScope.launch {
            try {
                ResourceTransferOwner<DocumentDiffSummary>(DocumentDiffSummary::recyclePreviews).use { owner ->
                    diffSummary = withContext(Dispatchers.IO) {
                        PdfDiffEngine.compareDocuments(context, u1, u2, range1, range2).also(owner::stage)
                    }
                    owner.commit()
                }
                currentPageIndex = 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: PdfDiffEngine.InvalidPageRange) {
                comparisonError = context.getString(R.string.compare_invalid_range, error.documentNumber, error.pageCount)
            } catch (error: Exception) {
                comparisonError = if (error is PdfDiffEngine.ComparisonRangeTooLarge) {
                    context.getString(R.string.compare_range_limit, PdfDiffEngine.MAX_PAGES_PER_DOCUMENT)
                } else context.getString(R.string.compare_error)
            } finally {
                isComparing = false
            }
        }
    }

    val doc1PickerLauncher = rememberVanguardPdfPicker { uri ->
        doc1Uri = uri
        firstRange = ""
        comparisonError = null
        selectedSources.retainOnly(listOfNotNull(doc1Uri, doc2Uri))
    }

    val doc2PickerLauncher = rememberVanguardPdfPicker { uri ->
        doc2Uri = uri
        secondRange = ""
        comparisonError = null
        selectedSources.retainOnly(listOfNotNull(doc1Uri, doc2Uri))
    }

    fun shareReport(summary: DocumentDiffSummary) {
        if (isSharing) return
        isSharing = true
        val original = doc1Uri
        val revised = doc2Uri
        coroutineScope.launch {
            try {
                ResourceTransferOwner<java.io.File>({ it.delete() }).use { owner ->
                    val report = withContext(Dispatchers.IO) {
                        val file = java.io.File.createTempFile("compare_", ".txt", context.cacheDir)
                        owner.stage(file)
                        val coroutine = kotlinx.coroutines.currentCoroutineContext()
                        file.bufferedWriter().use { writer ->
                            PdfDiffEngine.writeReport(
                                writer, summary,
                                original?.let { FileUtils.getFileName(context, it) }.orEmpty(),
                                revised?.let { FileUtils.getFileName(context, it) }.orEmpty()
                            ) { coroutine.ensureActive() }
                        }
                        file
                    }
                    DocumentActions.shareAsync(context, Uri.fromFile(report), "PDF comparison.txt")
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                viewModel.notifyError(context.getString(R.string.compare_report_error))
            } finally {
                isSharing = false
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.menu_compare_pdfs), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                    }
                },
                actions = {
                    if (doc1Uri != null && doc2Uri != null && !isComparing) {
                        IconButton(
                            onClick = {
                                val u1 = doc2Uri!!
                                val u2 = doc1Uri!!
                                doc1Uri = u1
                                doc2Uri = u2
                                val originalRange = firstRange
                                firstRange = secondRange
                                secondRange = originalRange
                                comparisonError = null
                                if (diffSummary != null) runComparison(u1, u2)
                            }
                        ) {
                            Icon(Icons.Rounded.SwapHoriz, contentDescription = stringResource(R.string.desc_swap_compare_pdfs))
                        }
                    }
                    if (diffSummary != null && !isComparing) {
                        IconButton(
                            onClick = { diffSummary?.let(::shareReport) },
                            enabled = !isSharing
                        ) {
                            Icon(Icons.Rounded.Share, contentDescription = stringResource(R.string.compare_share_report))
                        }
                        IconButton(
                            onClick = {
                                diffSummary?.recyclePreviews()
                                diffSummary = null
                            }
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = stringResource(R.string.desc_select_different_pdfs))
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
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (diffSummary == null) {
                // PDF Selection Cards (Original vs Modified)
                Card(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp)
                    ) {
                        Text(stringResource(R.string.compare_headline), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text(
                            stringResource(R.string.compare_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            // Doc 1 (Original)
                            OutlinedCard(
                                modifier = Modifier.weight(1f).clickable(enabled = !isComparing) { doc1PickerLauncher.launch(arrayOf("application/pdf")) },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp).fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        if (doc1Uri != null) Icons.Rounded.CheckCircle else Icons.Rounded.UploadFile,
                                        contentDescription = null,
                                        tint = if (doc1Uri != null) MaterialTheme.colorScheme.primary else Color.Gray
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        doc1Uri?.let { FileUtils.getFileName(context, it) } ?: stringResource(R.string.select_original_pdf),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2
                                    )
                                }
                            }

                            // Doc 2 (Modified)
                            OutlinedCard(
                                modifier = Modifier.weight(1f).clickable(enabled = !isComparing) { doc2PickerLauncher.launch(arrayOf("application/pdf")) },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp).fillMaxWidth(),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    Icon(
                                        if (doc2Uri != null) Icons.Rounded.CheckCircle else Icons.Rounded.UploadFile,
                                        contentDescription = null,
                                        tint = if (doc2Uri != null) MaterialTheme.colorScheme.secondary else Color.Gray
                                    )
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        doc2Uri?.let { FileUtils.getFileName(context, it) } ?: stringResource(R.string.select_modified_pdf),
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Bold,
                                        textAlign = TextAlign.Center,
                                        maxLines = 2
                                    )
                                }
                            }
                        }

                        if (doc1Uri != null && doc2Uri != null) {
                            OutlinedTextField(
                                value = firstRange,
                                onValueChange = { if (it.length <= 25) firstRange = it },
                                label = { Text(stringResource(R.string.compare_original_range)) },
                                placeholder = { Text(stringResource(R.string.compare_range_placeholder)) },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                enabled = !isComparing
                            )
                            OutlinedTextField(
                                value = secondRange,
                                onValueChange = { if (it.length <= 25) secondRange = it },
                                label = { Text(stringResource(R.string.compare_revised_range)) },
                                placeholder = { Text(stringResource(R.string.compare_range_placeholder)) },
                                supportingText = {
                                    Text(stringResource(R.string.compare_range_limit, PdfDiffEngine.MAX_PAGES_PER_DOCUMENT))
                                },
                                modifier = Modifier.fillMaxWidth(),
                                singleLine = true,
                                enabled = !isComparing
                            )
                            comparisonError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                            if (isComparing) {
                                CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.5.dp)
                                Text(stringResource(R.string.comparing_documents_progress))
                                TextButton(onClick = { comparisonJob?.cancel() }) { Text(stringResource(R.string.cancel)) }
                            } else {
                                Button(onClick = {
                                    val first = doc1Uri ?: return@Button
                                    val second = doc2Uri ?: return@Button
                                    runComparison(first, second)
                                }) { Text(stringResource(R.string.menu_compare_pdfs)) }
                            }
                        }
                    }
                }
            } else {
                val summary = diffSummary!!
                val currentDiff = summary.pageDiffs.getOrNull(currentPageIndex)

                // Comparison Summary Header
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.compare_results_title),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                stringResource(R.string.compare_summary_counts, summary.modifiedPages, summary.identicalPages),
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (summary.inconclusivePages > 0) {
                                Text(
                                    stringResource(R.string.compare_inconclusive_count, summary.inconclusivePages),
                                    fontSize = 12.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        // View Mode Toggle
                        SingleChoiceSegmentedButtonRow {
                            SegmentedButton(
                                selected = viewMode == CompareViewMode.VISUAL_OVERLAY,
                                onClick = { viewMode = CompareViewMode.VISUAL_OVERLAY },
                                shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
                            ) {
                                Icon(Icons.Rounded.Layers, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                            SegmentedButton(
                                selected = viewMode == CompareViewMode.TEXT_CHANGES,
                                onClick = { viewMode = CompareViewMode.TEXT_CHANGES },
                                shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
                            ) {
                                Icon(Icons.Rounded.Difference, contentDescription = null, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }

                Text(stringResource(R.string.compare_scope), style = MaterialTheme.typography.bodySmall)
                if (currentDiff?.geometryChanged == true) {
                    Text(stringResource(R.string.compare_geometry_changed), fontWeight = FontWeight.Bold)
                }
                if (currentDiff?.reordered == true) {
                    Text(stringResource(R.string.compare_order_changed), fontWeight = FontWeight.Bold)
                }

                // Comparison Content View
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                        .border(1.dp, Color.Gray.copy(alpha = 0.2f), RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    if (viewMode == CompareViewMode.VISUAL_OVERLAY) {
                        val dbmp = currentDiff?.diffBitmap
                        if (dbmp != null) {
                            Image(
                                bitmap = dbmp.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Fit
                            )
                        } else {
                            val message = if (currentDiff?.visualDiffStatus == VisualDiffStatus.UNKNOWN) {
                                R.string.visual_diff_unknown
                            } else {
                                R.string.visual_diff_preview_unavailable
                            }
                            Text(stringResource(message), color = Color.Gray)
                        }
                    } else {
                        if (currentDiff == null || currentDiff.textAddedLines.isEmpty() && currentDiff.textRemovedLines.isEmpty()) {
                            Text(stringResource(R.string.no_text_changes_detected), color = Color.Gray)
                        } else key(currentPageIndex) {
                            LazyColumn(
                                modifier = Modifier.fillMaxSize().padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (currentDiff.textShownAsBlock) {
                                    item {
                                        Text(stringResource(R.string.compare_text_block_notice), color = Color.DarkGray)
                                    }
                                }
                                if (currentDiff.textAddedLines.isNotEmpty()) {
                                    item { Text(stringResource(R.string.label_added_lines), fontWeight = FontWeight.Bold, color = Color(0xFF2E7D32)) }
                                    items(currentDiff.textAddedLines) { line ->
                                        Text("+ $line", color = Color(0xFF1B5E20), modifier = Modifier.background(Color(0xFFE8F5E9)).padding(4.dp).fillMaxWidth())
                                    }
                                }
                                if (currentDiff.textRemovedLines.isNotEmpty()) {
                                    item { Text(stringResource(R.string.label_removed_lines), fontWeight = FontWeight.Bold, color = Color(0xFFC62828)) }
                                    items(currentDiff.textRemovedLines) { line ->
                                        Text("- $line", color = Color(0xFFB71C1C), modifier = Modifier.background(Color(0xFFFFEBEE)).padding(4.dp).fillMaxWidth())
                                    }
                                }
                            }
                        }
                    }
                }

                // Page Navigation Bar
                var showPageJumpDialog by remember { mutableStateOf(false) }
                if (showPageJumpDialog && summary.pageDiffs.size > 1) {
                    PageJumpDialog(
                        currentPageZeroBased = currentPageIndex,
                        totalPages = summary.pageDiffs.size,
                        onDismiss = { showPageJumpDialog = false },
                        onJumpToPage = { targetZeroBased ->
                            currentPageIndex = targetZeroBased.coerceIn(0, summary.pageDiffs.size - 1)
                            showPageJumpDialog = false
                        }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { if (currentPageIndex > 0) currentPageIndex-- },
                        enabled = currentPageIndex > 0
                    ) {
                        Icon(Icons.Rounded.ChevronLeft, contentDescription = stringResource(R.string.action_prev_page))
                    }

                    Text(
                        if (currentDiff?.alignmentLabel?.isNotBlank() == true) {
                            "${currentPageIndex + 1} / ${summary.pageDiffs.size} • ${currentDiff.alignmentLabel}"
                        } else {
                            "${currentPageIndex + 1} / ${summary.pageDiffs.size}"
                        },
                        fontWeight = FontWeight.Bold,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = summary.pageDiffs.size > 1) { showPageJumpDialog = true }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    )

                    IconButton(
                        onClick = { if (currentPageIndex < summary.pageDiffs.size - 1) currentPageIndex++ },
                        enabled = currentPageIndex < summary.pageDiffs.size - 1
                    ) {
                        Icon(Icons.Rounded.ChevronRight, contentDescription = stringResource(R.string.action_next_page))
                    }
                }
            }
        }
    }
}
