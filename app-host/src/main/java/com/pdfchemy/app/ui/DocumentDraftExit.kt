package com.pdfchemy.app.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.pdfchemy.app.R

internal enum class DraftExit { BACK, OPEN_FILE }

internal class DocumentDraftExit {
    private class Prompt(val action: DraftExit)
    private var prompt by mutableStateOf<Prompt?>(null)
    private var afterSave: DraftExit? = null

    fun request(action: DraftExit, dirty: Boolean, proceed: (DraftExit) -> Unit) {
        if (prompt != null || afterSave != null) return
        if (dirty) prompt = Prompt(action) else proceed(action)
    }

    fun finishSave(success: Boolean): DraftExit? {
        val action = afterSave
        afterSave = null
        return action.takeIf { success }
    }

    @Composable
    fun Confirm(onSave: () -> Unit, proceed: (DraftExit) -> Unit) {
        val current = prompt ?: return
        fun consume(): Boolean {
            if (prompt !== current) return false
            prompt = null
            return true
        }
        AlertDialog(
            onDismissRequest = { consume() },
            title = { Text(stringResource(R.string.dialog_unsaved_title)) },
            text = { Text(stringResource(R.string.dialog_unsaved_message)) },
            confirmButton = {
                Button(onClick = {
                    if (consume()) {
                        afterSave = current.action
                        onSave()
                    }
                }) { Text(stringResource(R.string.dialog_unsaved_save)) }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        if (consume()) proceed(current.action)
                    }) { Text(stringResource(R.string.dialog_unsaved_discard), color = MaterialTheme.colorScheme.error) }
                    TextButton(onClick = { consume() }) { Text(stringResource(R.string.dialog_unsaved_continue)) }
                }
            }
        )
    }
}
