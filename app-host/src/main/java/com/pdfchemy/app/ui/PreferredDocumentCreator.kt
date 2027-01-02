package com.pdfchemy.app.ui

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.core.net.toUri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.documentfile.provider.DocumentFile
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.DestinationProvenance
import com.pdfchemy.app.logic.OutputDestination
import com.pdfchemy.app.logic.OutputPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DocumentCreateLauncher(private val action: (String) -> Unit) {
    fun launch(name: String) = action(name)
}

// Display names can repeat. Each dialog needs its own identity and edit buffer.
private class CopyPrompt(val folder: Uri, initialName: String) {
    var name by mutableStateOf(initialName)
}

/** Output creator tracking explicit provenance: fresh copy vs existing/unknown destination. */
@Composable
fun rememberPreferredDocumentDestinationCreator(
    mimeType: String,
    onResult: (OutputDestination?) -> Unit
): DocumentCreateLauncher {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val currentResult by rememberUpdatedState(onResult)
    val prefs = remember { context.getSharedPreferences("shrinkpdf_settings", Context.MODE_PRIVATE) }
    var prompt by remember { mutableStateOf<CopyPrompt?>(null) }
    var working by remember { mutableStateOf(false) }
    var pickerName by remember { mutableStateOf("Document.pdf") }
    // ACTION_CREATE_DOCUMENT can return an existing document. A folder grant
    // lets this host create and prove ownership of a separate, uniquely named copy.
    val systemPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) {
            working = false
            currentResult(null)
        } else scope.launch(Dispatchers.Main.immediate) {
            var created: DocumentFile? = null
            var handedOff = false
            try {
                val uri = withContext(Dispatchers.IO) {
                    OutputPolicy.createCopy(checkNotNull(DocumentFile.fromTreeUri(context, tree)), mimeType, pickerName)
                        .also { created = it }.uri
                }
                currentResult(OutputDestination(uri, DestinationProvenance.FRESH_COPY))
                handedOff = true
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Toast.makeText(context, context.getString(R.string.error_create_output_folder), Toast.LENGTH_LONG).show()
                currentResult(null)
            } finally {
                if (!handedOff) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                    created?.let { OutputPolicy.deleteIfFresh(context, it.uri) }
                }
                working = false
            }
        }
    }
    fun chooseFolder(name: String) {
        pickerName = name
        working = true
        try {
            systemPicker.launch(null)
        } catch (_: android.content.ActivityNotFoundException) {
            working = false
            Toast.makeText(context, R.string.error_create_output_folder, Toast.LENGTH_LONG).show()
            currentResult(null)
        }
    }
    val current = prompt
    if (current != null) {
        fun canRespond() = scope.isActive && prompt === current && !working
        AlertDialog(
            onDismissRequest = { if (canRespond()) { prompt = null; currentResult(null) } },
            title = { Text(stringResource(R.string.dialog_save_copy_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.dialog_save_copy_desc))
                    OutlinedTextField(current.name, { if (canRespond()) current.name = it }, label = { Text(stringResource(R.string.label_file_name)) }, singleLine = true, enabled = !working)
                    if (working) LinearProgressIndicator()
                }
            },
            confirmButton = {
                TextButton(enabled = !working && current.name.isNotBlank(), onClick = {
                    if (!canRespond() || current.name.isBlank()) return@TextButton
                    working = true
                    scope.launch(Dispatchers.Main.immediate) {
                        val name = OutputPolicy.safeName(current.name)
                        var created: DocumentFile? = null
                        var handedOff = false
                        try {
                            val result = withContext(Dispatchers.IO) {
                                runCatching {
                                    OutputPolicy.createCopy(checkNotNull(DocumentFile.fromTreeUri(context, current.folder)), mimeType, name)
                                        .also { created = it }.uri
                                }
                            }
                            working = false
                            prompt = null
                            if (result.isSuccess) {
                                currentResult(OutputDestination(result.getOrThrow(), DestinationProvenance.FRESH_COPY))
                                handedOff = true
                            } else {
                                result.exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
                                Toast.makeText(context, context.getString(R.string.error_saved_folder_unavailable), Toast.LENGTH_LONG).show()
                                chooseFolder(name)
                            }
                        } finally {
                            // Only a fresh copy created here is ours to remove before callback ownership.
                            if (!handedOff) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                                created?.let {
                                    cleanupPreferredDocumentCopy(context, it)
                                }
                            }
                        }
                    }
                }) { Text(stringResource(R.string.action_save_copy)) }
            },
            dismissButton = {
                TextButton(enabled = !working, onClick = {
                    if (!canRespond()) return@TextButton
                    prompt = null
                    chooseFolder(OutputPolicy.safeName(current.name))
                }) { Text(stringResource(R.string.action_choose_folder)) }
            }
        )
    }
    return DocumentCreateLauncher { name ->
        if (scope.isActive && prompt == null && !working) {
            val stored = prefs.getString(OutputPolicy.DIRECTORY_KEY, null)
            if (stored == null) chooseFolder(OutputPolicy.safeName(name))
            else prompt = CopyPrompt(stored.toUri(), OutputPolicy.safeName(name))
        }
    }
}

/** Existing tool callbacks own writing/cleanup; delegates to destination creator preserving proven freshness. */
@Composable
fun rememberPreferredDocumentCreator(mimeType: String, onResult: (Uri?) -> Unit): DocumentCreateLauncher =
    rememberPreferredDocumentDestinationCreator(mimeType) { onResult(it?.uri) }

/** Creation cleanup must respect publication/operation ownership, including late cancellation. */
internal fun cleanupPreferredDocumentCopy(context: Context, created: DocumentFile) {
    OutputPolicy.deleteIfFresh(context, created.uri)
}
