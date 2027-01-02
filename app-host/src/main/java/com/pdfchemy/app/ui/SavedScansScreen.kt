package com.pdfchemy.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.SavedScan
import com.pdfchemy.app.logic.OutputPolicy
import com.pdfchemy.app.logic.SavedScanStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SavedScansScreen(onOpen: (Uri) -> Unit, onBack: () -> Unit) {
    SecureScreenContent()
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val store = remember(context) { SavedScanStore(context) }
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }
    var rename by rememberSaveable { mutableStateOf<String?>(null) }
    var remove by rememberSaveable { mutableStateOf<String?>(null) }
    var exporting by rememberSaveable { mutableStateOf<String?>(null) }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) refresh++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val messages = remember { androidx.compose.material3.SnackbarHostState() }
    fun message(id: Int) {
        scope.launch { messages.showSnackbar(context.getString(id)) }
    }
    val scans by produceState<List<SavedScan>?>(null, store, refresh) {
        try {
            value = store.list()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            message(R.string.error_scan_failed)
        }
    }

    fun perform(action: suspend () -> Unit) {
        busy = true
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message(R.string.error_scan_failed)
            } finally {
                busy = false
                refresh++
            }
        }
    }

    val export = rememberPreferredDocumentCreator("application/pdf") { target ->
        val id = exporting
        exporting = null
        if (target != null) perform {
            try {
                store.export(requireNotNull(id), target)
                message(R.string.success_doc_saved)
            } finally {
                // Publication retires freshness. Never remove an accepted copy on a late cancellation.
                withContext(NonCancellable + Dispatchers.IO) { OutputPolicy.deleteIfFresh(context, target) }
            }
        }
    }

    scans?.firstOrNull { it.id == rename }?.let { scan ->
        var name by remember(scan.id) { mutableStateOf(scan.name.dropLast(4)) }
        val safeName = runCatching { SavedScanStore.pdfName(name) }.getOrNull()
        val invalid = safeName == null || scans.orEmpty().any { it.id != scan.id && it.name.equals(safeName, true) }
        AlertDialog(
            onDismissRequest = { rename = null },
            title = { Text(stringResource(R.string.scan_rename)) },
            text = {
                OutlinedTextField(
                    value = name, onValueChange = { name = it.take(124) }, singleLine = true,
                    label = { Text(stringResource(R.string.label_file_name)) }, isError = invalid
                )
            },
            confirmButton = {
                TextButton(enabled = !busy && !invalid, onClick = {
                    rename = null
                    perform { store.rename(scan.id, name) }
                }) { Text(stringResource(R.string.save)) }
            },
            dismissButton = { TextButton(onClick = { rename = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }

    scans?.firstOrNull { it.id == remove }?.let { scan ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text(stringResource(R.string.scan_confirm_delete)) },
            text = { Text(scan.name) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    remove = null
                    perform { store.delete(scan.id) }
                }) { Text(stringResource(R.string.desc_delete)) }
            },
            dismissButton = { TextButton(onClick = { remove = null }) { Text(stringResource(R.string.cancel)) } }
        )
    }
    Scaffold(snackbarHost = { androidx.compose.material3.SnackbarHost(messages) }, topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.saved_scans_title)) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                }
            }
        )
    }) { padding ->
        val files = scans
        if (files?.isEmpty() == true) {
            Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.saved_scans_empty))
            }
        } else if (files != null) {
            LazyColumn(Modifier.fillMaxSize().padding(padding)) {
                items(files, key = { it.id }) { file ->
                    var menu by remember { mutableStateOf(false) }
                    ListItem(
                        headlineContent = { Text(file.name) },
                        supportingContent = {
                            val size = android.text.format.Formatter.formatFileSize(context, file.bytes)
                            val date = android.text.format.DateFormat.getDateFormat(context).format(java.util.Date(file.modifiedAt))
                            Text("$date   $size")
                        },
                        trailingContent = {
                            Box {
                                IconButton(enabled = !busy, onClick = { menu = true }) {
                                    Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.desc_more_options))
                                }
                                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                    DropdownMenuItem(text = { Text(stringResource(R.string.scan_rename)) }, onClick = {
                                        menu = false
                                        rename = file.id
                                    })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.btn_export_pdf)) }, onClick = {
                                        menu = false
                                        exporting = file.id
                                        export.launch(file.name)
                                    })
                                    DropdownMenuItem(text = { Text(stringResource(R.string.desc_delete)) }, onClick = {
                                        menu = false
                                        remove = file.id
                                    })
                                }
                            }
                        },
                        modifier = Modifier.clickable(enabled = !busy) { onOpen(file.uri) }
                    )
                }
            }
        }
    }
}
