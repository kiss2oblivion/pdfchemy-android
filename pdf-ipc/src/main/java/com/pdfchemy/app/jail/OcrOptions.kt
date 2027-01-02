package com.pdfchemy.app.jail

import com.pdfchemy.app.logic.OcrLanguage
import com.pdfchemy.app.security.SecurityLimits
import org.json.JSONObject

/** Validated OCR settings shared by the host and isolated worker. */
data class OcrOptions(
    val language: String = DEFAULT_LANGUAGE,
    val pageRange: String = "",
    val renderScale: Float = DEFAULT_RENDER_SCALE,
    val includeMixedPages: Boolean = false
) {
    init {
        require(language in SUPPORTED_LANGUAGES) { "Unsupported OCR language" }
        require(pageRange.length <= 128) { "OCR page range is too long" }
        require(renderScale in ALLOWED_RENDER_SCALES) { "Unsupported OCR render quality" }
    }

    /** Returns sorted zero-based page indices; malformed or out-of-bounds input fails closed. */
    fun selectedPages(totalPages: Int): List<Int> {
        require(totalPages in 1..SecurityLimits.MAX_OUTPUT_FILES) { "Invalid OCR page count" }
        if (pageRange.isBlank()) return List(totalPages) { it }

        val selected = BooleanArray(totalPages)
        pageRange.split(',').forEach { rawPart ->
            val part = rawPart.trim()
            require(part.isNotEmpty()) { "Empty OCR page-range component" }
            val bounds = part.split('-')
            require(bounds.size <= 2) { "Invalid OCR page range" }
            val start = bounds[0].trim().toIntOrNull()
            val end = if (bounds.size == 2) bounds[1].trim().toIntOrNull() else start
            require(start != null && end != null && start in 1..totalPages && end in 1..totalPages && start <= end) {
                "OCR page range is outside the document"
            }
            for (page in start..end) selected[page - 1] = true
        }
        return selected.indices.filter { selected[it] }
    }

    fun toJson(): String = JSONObject()
        .put("language", language)
        .put("pageRange", pageRange)
        .put("renderScale", renderScale.toDouble())
        .put("includeMixedPages", includeMixedPages)
        .toString()

    companion object {
        const val DEFAULT_LANGUAGE = "eng"
        const val DEFAULT_RENDER_SCALE = 2f
        val SUPPORTED_LANGUAGES: Set<String> = OcrLanguage.entries.map(OcrLanguage::model).toSet()
        val ALLOWED_RENDER_SCALES = setOf(1f, 1.5f, 2f, 3f)

        fun fromJson(paramsJson: String): OcrOptions {
            SecurityLimits.enforceStringLength(paramsJson, SecurityLimits.MAX_PARAMS_JSON_BYTES, "OCR request")
            val json = JSONObject(paramsJson.ifBlank { "{}" })
            return OcrOptions(
                language = json.optString("language", DEFAULT_LANGUAGE),
                pageRange = json.optString("pageRange", ""),
                renderScale = json.optDouble("renderScale", DEFAULT_RENDER_SCALE.toDouble()).toFloat(),
                includeMixedPages = if (json.has("includeMixedPages")) {
                    requireNotNull(json.get("includeMixedPages") as? Boolean) { "Invalid OCR mode" }
                } else false
            )
        }
    }
}
