package com.pdfchemy.app.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.navigationBarsIgnoringVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.pdfchemy.app.R
import com.pdfchemy.app.logic.OutlineBookmark
import com.pdfchemy.app.logic.ReaderNavigation
import com.pdfchemy.app.logic.TextMatchOccurrence
import com.pdfchemy.app.sandbox.NativeRendererCoordinator
import com.pdfchemy.app.utils.ResourceTransferOwner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ReaderNavigationSheet(
    savedPages: Set<Int>,
    outline: List<OutlineBookmark>,
    currentPage: Int,
    canSavePage: Boolean,
    onDismiss: () -> Unit,
    onToggleSavedPage: () -> Unit,
    onSelectPage: (Int) -> Unit
) {
    val outlineRows = remember(outline) { ReaderNavigation.flattenOutline(outline) }
    val orderedPages = remember(savedPages) { savedPages.sorted() }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.70f),
            // The modal window extends under the system bar even when the Reader is immersive.
            contentPadding = PaddingValues(
                bottom = 16.dp + WindowInsets.navigationBarsIgnoringVisibility.asPaddingValues().calculateBottomPadding()
            )
        ) {
            item {
                Text(
                    stringResource(R.string.reader_navigation_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }
                )
                Button(
                    onClick = onToggleSavedPage,
                    enabled = canSavePage,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Text(
                        stringResource(
                            if (currentPage in savedPages) R.string.reader_remove_saved_page else R.string.reader_save_page
                        )
                    )
                }
                ReaderSheetHeading(R.string.reader_saved_pages)
                if (savedPages.isEmpty()) ReaderSheetMessage(R.string.reader_no_saved_pages)
            }
            items(orderedPages, key = { "saved-$it" }) { page ->
                ListItem(
                    headlineContent = { Text(stringResource(R.string.reader_page_content_desc, page + 1)) },
                    modifier = Modifier.clickable { onSelectPage(page) }
                        .semantics { selected = page == currentPage }
                )
            }
            item {
                ReaderSheetHeading(R.string.reader_toc_title)
                if (outlineRows.isEmpty()) ReaderSheetMessage(R.string.reader_toc_empty)
            }
            items(outlineRows) { row ->
                ListItem(
                    headlineContent = {
                        Text(row.bookmark.title, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    supportingContent = {
                        Text(stringResource(R.string.reader_page_content_desc, row.bookmark.pageNumber))
                    },
                    modifier = Modifier
                        .clickable { onSelectPage(row.bookmark.pageNumber - 1) }
                        .padding(start = (row.depth.coerceAtMost(6) * 12).dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderSearchResultsSheet(
    matches: List<TextMatchOccurrence>,
    selectedIndex: Int,
    onDismiss: () -> Unit,
    onSelectMatch: (Int) -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.70f),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            item { ReaderSheetHeading(R.string.reader_search_results) }
            itemsIndexed(matches) { index, match ->
                val isSelected = index == selectedIndex
                ListItem(
                    headlineContent = {
                        Text(stringResource(R.string.reader_page_content_desc, match.pageIndex + 1))
                    },
                    supportingContent = {
                        Text(match.snippet, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    },
                    colors = ListItemDefaults.colors(
                        containerColor = if (isSelected) MaterialTheme.colorScheme.secondaryContainer
                        else MaterialTheme.colorScheme.surface
                    ),
                    modifier = Modifier.clickable { onSelectMatch(index) }
                        .semantics { selected = isSelected }
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReaderThumbnailSheet(
    uri: Uri,
    pageCount: Int,
    currentPage: Int,
    onDismiss: () -> Unit,
    onEnterPageNumber: () -> Unit,
    onSelectPage: (Int) -> Unit
) {
    val gridState = rememberLazyGridState(initialFirstVisibleItemIndex = currentPage.coerceIn(0, pageCount - 1))
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.reader_page_thumbnails),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f).semantics { heading() }
            )
            TextButton(onClick = onEnterPageNumber) {
                Text(stringResource(R.string.reader_go_to_page))
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 84.dp),
            state = gridState,
            modifier = Modifier.fillMaxWidth().heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.61f),
            contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(count = pageCount, key = { it }) { page ->
                val isCurrent = page == currentPage
                Card(
                    onClick = { onSelectPage(page) },
                    modifier = Modifier.semantics { selected = isCurrent },
                    colors = CardDefaults.cardColors(
                        containerColor = if (isCurrent) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainer
                    )
                ) {
                    ReaderPageThumbnail(uri, page)
                    Text(
                        stringResource(R.string.reader_page_content_desc, page + 1),
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun ReaderPageThumbnail(uri: Uri, page: Int) {
    val context = LocalContext.current
    val owner = remember(uri, page) { ResourceTransferOwner<Bitmap> { it.recycle() } }
    var bitmap by remember(uri, page) { mutableStateOf<Bitmap?>(null) }
    var loading by remember(uri, page) { mutableStateOf(true) }
    DisposableEffect(owner) {
        onDispose {
            owner.close()
            bitmap?.recycle()
        }
    }
    LaunchedEffect(owner) {
        var rendered: Bitmap? = null
        try {
            rendered = NativeRendererCoordinator.renderUriToBitmap(context, uri, page, 192, transferOwner = owner)
            ensureActive()
            bitmap = rendered
            rendered = null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A failed preview leaves the numbered page available for navigation.
        } finally {
            rendered?.recycle()
            loading = false
        }
    }
    Box(
        modifier = Modifier.fillMaxWidth().aspectRatio(0.75f).padding(4.dp),
        contentAlignment = Alignment.Center
    ) {
        val preview = bitmap
        when {
            preview != null -> Image(
                bitmap = preview.asImageBitmap(),
                contentDescription = null,
                modifier = Modifier.fillMaxSize().testTag("reader-thumbnail-$page")
            )
            loading -> CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else -> Icon(Icons.Rounded.Description, contentDescription = null)
        }
    }
}

@Composable
private fun ReaderSheetHeading(label: Int) {
    Text(
        stringResource(label),
        style = MaterialTheme.typography.titleMedium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() }
    )
}

@Composable
private fun ReaderSheetMessage(label: Int) {
    Text(
        stringResource(label),
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
    )
}
