package com.pdfchemy.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.PdfRepairEngine
import com.pdfchemy.app.logic.RepairDiagnostic
import com.pdfchemy.app.logic.RepairResult
import com.pdfchemy.app.utils.FileUtils
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RepairPdfScreen(
    viewModel: MainViewModel,
    initialUri: Uri? = null,
    onBack: () -> Unit
) {
    SecureScreenContent()
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    BackHandler { onBack() }

    val continuityUri by viewModel.continuityDocumentUri.collectAsState()
    val effectiveInitialUri = initialUri ?: continuityUri
    var selectedPdfUri by remember(effectiveInitialUri) { mutableStateOf<Uri?>(effectiveInitialUri) }
    var diagnostic by remember { mutableStateOf<RepairDiagnostic?>(null) }
    var isDiagnosing by remember { mutableStateOf(false) }
    var diagnosisFailed by remember { mutableStateOf(false) }
    var isProcessing by remember { mutableStateOf(false) }
    var repairResult by remember { mutableStateOf<RepairResult?>(null) }
    var repairedUri by remember { mutableStateOf<Uri?>(null) }

    LaunchedEffect(selectedPdfUri) {
        val uri = selectedPdfUri
        diagnostic = null
        diagnosisFailed = false
        repairResult = null
        repairedUri = null
        if (uri != null) {
            isDiagnosing = true
            val result = PdfRepairEngine.diagnosePdf(context, uri)
            isDiagnosing = false
            if (result.isSuccess) {
                diagnostic = result.getOrThrow()
            } else {
                diagnosisFailed = true
            }
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            if (uri != selectedPdfUri && !isProcessing) selectedPdfUri = uri
        }
    }

    fun coverage(result: RepairResult) = context.getString(
        R.string.repair_check_counts, result.readable, result.damaged, result.failed, result.unverified, result.missing
    )

    val saveFileLauncher = rememberPreferredDocumentCreator("application/pdf") { destUri ->
        val source = selectedPdfUri
        if (destUri != null && source != null && !isProcessing) {
            isProcessing = true
            coroutineScope.launch {
                val result = PdfRepairEngine.repairPdf(
                    context = context,
                    sourcePdfUri = source,
                    destPdfUri = destUri
                )
                isProcessing = false

                if (result.isSuccess) {
                    val repaired = result.getOrThrow()
                    if (source == selectedPdfUri) {
                        repairResult = repaired
                        repairedUri = destUri
                    }
                    if (repaired.partial) {
                        viewModel.notifyRecoveryWarning(context.getString(R.string.repair_partial), coverage(repaired), destUri)
                    } else {
                        viewModel.notifySuccess(context.getString(R.string.repair_reopened), coverage(repaired), destUri)
                    }
                } else {
                    viewModel.showErrorToast(
                        context.getString(R.string.error_repair_failed),
                        result.exceptionOrNull()?.localizedMessage ?: "",
                        failedOutputUri = destUri
                    )
                }
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.menu_repair_pdf), fontWeight = FontWeight.Bold) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                    }
                },
                actions = {
                    val diag = diagnostic
                    if (diag != null) {
                        IconButton(
                            onClick = {
                                val summary = buildString {
                                    appendLine("PDF Header: ${if (diag.hasValidHeader) "Valid (%PDF-)" else "Corrupted / Missing"}")
                                    appendLine("EOF Marker: ${if (diag.hasValidEof) "Valid (%%EOF)" else "Truncated / Missing"}")
                                    appendLine("Pages in original page tree ${diag.recoveredPages}")
                                    appendLine("Page Tree: ${if (diag.pageTreeReadable) "Readable" else "Not readable before normalization"}")
                                    if (diag.issueSummary.isNotBlank()) {
                                        appendLine("Issues: ${diag.issueSummary}")
                                    }
                                    append("Stages: ${diag.stageSummary}")
                                }.trim()
                                val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                                clipboard?.setPrimaryClip(android.content.ClipData.newPlainText("PDF Repair Diagnostic", summary))
                                android.widget.Toast.makeText(context, context.getString(R.string.msg_diagnostic_report_copied), android.widget.Toast.LENGTH_SHORT).show()
                            }
                        ) {
                            Icon(Icons.Rounded.ContentCopy, contentDescription = stringResource(R.string.desc_copy_diagnostic_report))
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Explanatory Banner
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f))
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Rounded.Build,
                        contentDescription = null,
                        modifier = Modifier.size(36.dp),
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.repair_headline),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = stringResource(R.string.repair_subtitle),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // File selection
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { filePickerLauncher.launch(arrayOf("application/pdf", "application/octet-stream", "*/*")) },
                shape = RoundedCornerShape(12.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(Icons.Rounded.PictureAsPdf, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selectedPdfUri?.let { FileUtils.getFileName(context, it) } ?: stringResource(R.string.select_corrupted_pdf),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (selectedPdfUri != null) stringResource(R.string.tap_to_change_file) else stringResource(R.string.tap_to_browse),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(Icons.Rounded.FolderOpen, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                }
            }

            // Diagnostic Results
            if (isDiagnosing) {
                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Row(
                        modifier = Modifier.padding(16.dp).fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(stringResource(R.string.diagnosing_document), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            } else if (diagnosisFailed) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            stringResource(R.string.diagnosis_failed_title),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            stringResource(R.string.diagnosis_failed_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            } else if (diagnostic != null) {
                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(stringResource(R.string.label_diagnostic_report), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.label_pdf_header), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (diagnostic?.hasValidHeader == true) "Valid (%PDF-)" else "Corrupted / Missing",
                                fontWeight = FontWeight.Bold,
                                color = if (diagnostic?.hasValidHeader == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.label_eof_marker), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (diagnostic?.hasValidEof == true) "Valid (%%EOF)" else "Truncated / Missing",
                                fontWeight = FontWeight.Bold,
                                color = if (diagnostic?.hasValidEof == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.label_recovered_pages), style = MaterialTheme.typography.bodyMedium)
                            Text("${diagnostic?.recoveredPages ?: 0}", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        }

                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(stringResource(R.string.repair_page_tree), style = MaterialTheme.typography.bodyMedium)
                            Text(
                                stringResource(if (diagnostic?.pageTreeReadable == true) R.string.repair_stage_readable else R.string.repair_stage_not_readable),
                                fontWeight = FontWeight.Bold,
                                color = if (diagnostic?.pageTreeReadable == true) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }

                        if (!diagnostic?.stageSummary.isNullOrBlank()) {
                            Text(
                                text = stringResource(R.string.repair_stages, diagnostic?.stageSummary.orEmpty()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        if (!diagnostic?.issueSummary.isNullOrBlank()) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            Text(
                                text = stringResource(R.string.repair_issues_summary, diagnostic?.issueSummary.orEmpty()),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            repairResult?.let { repaired ->
                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(if (repaired.partial) R.string.repair_partial else R.string.repair_reopened),
                            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(coverage(repaired))
                        Text(stringResource(R.string.repair_scope), style = MaterialTheme.typography.bodySmall)
                        repaired.pageChecks.forEachIndexed { index, status ->
                            if (status != 'U') {
                                val label = when (status) {
                                    'R' -> R.string.repair_readable_page
                                    'D' -> R.string.repair_damaged_page
                                    else -> R.string.repair_failed_page
                                }
                                Text(stringResource(label, index + 1), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Text(stringResource(R.string.repair_before_after_pages, repaired.sourcePages, repaired.recoveredPages))
                        Text(
                            stringResource(
                                R.string.repair_applied_stages,
                                if (repaired.headerRestored) stringResource(R.string.repair_stage_header_restored) else stringResource(R.string.repair_stage_header_preserved),
                                if (repaired.eofRestored) stringResource(R.string.repair_stage_eof_restored) else stringResource(R.string.repair_stage_eof_preserved)
                            ),
                            style = MaterialTheme.typography.bodySmall
                        )
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(R.string.repair_preview_before), style = MaterialTheme.typography.labelMedium)
                                PdfPagePreview(selectedPdfUri!!, 0, Modifier.fillMaxWidth().height(150.dp))
                            }
                            Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(stringResource(R.string.repair_preview_after), style = MaterialTheme.typography.labelMedium)
                                PdfPagePreview(repairedUri!!, 0, Modifier.fillMaxWidth().height(150.dp))
                            }
                        }
                        OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.repair_done))
                        }
                    }
                }
            }

            // Repair & Save Action Button
            Button(
                onClick = {
                    saveFileLauncher.launch(com.pdfchemy.app.logic.FileUtil.generateSuggestedName(context, selectedPdfUri, "repaired"))
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 52.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                enabled = !isProcessing && !isDiagnosing && selectedPdfUri != null && diagnostic != null && repairResult == null
            ) {
                if (isProcessing) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), color = MaterialTheme.colorScheme.onPrimary)
                } else {
                    Icon(Icons.Rounded.Build, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.btn_repair_and_rebuild),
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
