package com.pdfchemy.app.ui

import android.net.Uri
import android.util.Log
import androidx.compose.ui.semantics.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.ComposeTestRule
import com.pdfchemy.app.utils.DocumentStager
import java.io.File

internal fun ComposeTestRule.evidence(step: String, vararg sources: File) {
    if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("identityTrace") != "true") return
    Log.i("UiEvidence", "step=$step")
    val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.app.Application>()
    val files = File(ctx.cacheDir, "staged").canonicalFile.listFiles().orEmpty()
    val staged = files.mapNotNull { DocumentStager.stagedFor(Uri.fromFile(it)) }
    Log.i("UiEvidence", "snapshots=${staged.size} candidates=${files.size}")
    staged.distinct().forEachIndexed { index, snapshot ->
        val src = DocumentStager.originalSourceFor(snapshot.uri)
        val slot = sources.indexOfFirst { Uri.fromFile(it) == src }
        val display = DocumentStager.displayName(snapshot.uri)
        Log.i("UiEvidence", "snapshot=$index source=$slot titleMatches=${display != null && display == sources.getOrNull(slot)?.name} id=${System.identityHashCode(snapshot)}")
    }
    fun visit(node: SemanticsNode, level: Int) {
        val c = node.config
        val txt = c.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text
        val title = sources.indexOfFirst { it.name == txt }
        val kind = when {
            title >= 0 -> "title$title"
            txt == null -> "-"
            txt == ctx.getString(com.pdfchemy.app.R.string.reader_page_indicator, 1, 3) -> "current1"
            txt == ctx.getString(com.pdfchemy.app.R.string.reader_page_indicator, 2, 3) -> "current2"
            txt == ctx.getString(com.pdfchemy.app.R.string.reader_page_indicator, 3, 3) -> "current3"
            txt == "Nested chapter" -> "nested"
            txt == "Chapter" -> "chapter"
            txt == "Section" -> "section"
            txt == "Part" -> "part"
            txt == "First document" -> "body0"
            txt == "Second document" -> "body1"
            txt == ctx.getString(com.pdfchemy.app.R.string.dialog_unsaved_discard) -> "discard"
            txt == ctx.getString(com.pdfchemy.app.R.string.save) -> "save"
            txt.startsWith("snapshot_") -> "snapshotName"
            else -> "text"
        }
        val keys = c.map { it.key.name }.joinToString(",")
        Log.i("UiEvidence", "d=$level id=${node.id} $kind ${node.boundsInRoot} $keys")
        node.children.forEach { visit(it,level+1) }
    }
    onAllNodes(isRoot(), useUnmergedTree = true).fetchSemanticsNodes().forEach { visit(it,0) }
}