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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.SavedScan
import com.pdfchemy.app.logic.SavedScanStore

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SavedScansScreen(onOpen: (Uri) -> Unit, onBack: () -> Unit) {
    SecureScreenContent()
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    val store = remember(context) { SavedScanStore(context) }
    val scans by produceState<List<SavedScan>?>(null, store) { value = store.list() }
    Scaffold(topBar = {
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
                items(files, key = { it.uri.toString() }) { file ->
                    ListItem(
                        headlineContent = { Text(file.name) },
                        modifier = Modifier.clickable { onOpen(file.uri) }
                    )
                }
            }
        }
    }
}
