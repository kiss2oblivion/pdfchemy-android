package com.pdfchemy.app.ui

import android.net.Uri
import androidx.compose.runtime.*
import com.pdfchemy.app.logic.EditorSession
import com.pdfchemy.app.utils.DocumentStager

/** One screen entry. Never serialize private annotations or signatures to saved state. */
internal class QuickFillDraft(val entry: Uri?) : AutoCloseable {
    class Ready(
        val snapshot: DocumentStager.StagedLease,
        val borrowed: Uri?,
        val pages: Int
    ) {
        val session = EditorSession()
        val uri get() = snapshot.document.uri
        fun close() = snapshot.discard(borrowed)
    }

    var ready by mutableStateOf<Ready?>(null)
        private set
    var page by mutableIntStateOf(0)
    class Save(val document: Ready) {
        var destination: Uri? = null
    }

    var save by mutableStateOf<Save?>(null)
    var pendingExit by mutableStateOf<DraftExit?>(null)
    val exit = DocumentDraftExit()

    fun replace(candidate: Ready) {
        val previous = ready
        page = 0
        ready = candidate
        if (previous?.uri == candidate.uri) previous.snapshot.close() else previous?.close()
    }

    fun finish(owner: Save, success: Boolean): DraftExit? {
        if (save !== owner) return null
        save = null
        return exit.finishSave(success && ready === owner.document)
    }

    override fun close() {
        save = null
        pendingExit = null
        exit.finishSave(false)
        ready?.close()
        ready = null
    }
}
