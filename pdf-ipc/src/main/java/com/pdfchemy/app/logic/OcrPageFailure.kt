package com.pdfchemy.app.logic

import com.pdfchemy.app.jail.OcrOptions
import com.pdfchemy.app.security.SecurityLimits

/**
 * Terminal OCR failure only. Never an OperationContract or a publication receipt.
 * S = outside the selection, U = not processed, F = the one failed source page.
 * A/E/N record work completed in memory before aborting the whole operation.
 */
class OcrPageFailure private constructor(val outcomes: String) : IllegalStateException("OCR page failed") {
    val pageNumber = outcomes.indexOf('F') + 1
    val failed = outcomes.count { it == 'F' }
    val unprocessed = outcomes.count { it == 'U' }
    val recognized = outcomes.count { it == 'A' }
    val existing = outcomes.count { it == 'E' }
    val noText = outcomes.count { it == 'N' }
    val skipped = outcomes.count { it == 'S' }

    companion object {
        const val CODE = 422

        fun validated(outcomes: String, options: OcrOptions): OcrPageFailure {
            require(outcomes.length in 1..SecurityLimits.MAX_OUTPUT_FILES)
            val requested = options.selectedPages(outcomes.length)
            require(outcomes.indices.filter { outcomes[it] != 'S' } == requested)
            require(outcomes.count { it == 'F' } == 1)
            val active = outcomes.filterNot { it == 'S' }
            val index = active.indexOf('F')
            // Geometry preflight may fail before any processing starts. Once
            // processing begins, only a contiguous selected prefix can be done.
            val done = active.take(index)
            require(done.all { it in "AEN" } || done.all { it == 'U' })
            require(active.drop(index + 1).all { it == 'U' })
            return OcrPageFailure(outcomes)
        }
    }
}
