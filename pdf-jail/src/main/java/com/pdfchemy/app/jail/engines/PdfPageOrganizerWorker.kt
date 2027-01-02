package com.pdfchemy.app.jail.engines

import android.os.ParcelFileDescriptor
import org.json.JSONObject

object PdfPageOrganizerWorker {
    suspend fun reorganizePages(sourceFd: ParcelFileDescriptor, destFd: ParcelFileDescriptor, paramsJson: String): String =
        PageRewrite.write(sourceFd, listOf(destFd)) { count ->
            listOf(PageRequests.organize(count, JSONObject(paramsJson)))
        }
}
