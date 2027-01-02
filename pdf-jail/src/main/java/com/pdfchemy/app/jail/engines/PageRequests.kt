package com.pdfchemy.app.jail.engines

import com.pdfchemy.app.security.SecurityLimits
import org.json.JSONArray
import org.json.JSONObject

/** All indices are zero-based after admission. Only a null source represents an explicit blank. */
internal data class PageEdit(val source: Int?, val degrees: Int = 0)

internal object PageRequests {
    private fun integer(value: Any): Int {
        require(value is Int) { "A page number or angle must be an integer" }
        return value
    }

    private fun turn(value: Any): Int {
        val angle = integer(value)
        require(angle % 90 == 0) { "Rotation must be a whole number of quarter turns" }
        return Math.floorMod(angle, 360)
    }

    private fun validate(count: Int, edits: List<PageEdit>): List<PageEdit> {
        require(count in 1..SecurityLimits.MAX_PAGE_COUNT && edits.size in 1..SecurityLimits.MAX_PAGE_COUNT)
        require(edits.all { it.source == null || it.source in 0 until count }) { "Invalid page index" }
        return edits
    }

    fun organize(count: Int, params: JSONObject): List<PageEdit> {
        val array = params.getJSONArray("actions")
        require(array.length() in 1..SecurityLimits.MAX_PAGE_COUNT)
        return validate(count, List(array.length()) { i ->
            val item = array.getJSONObject(i)
            val blank = if (item.has("isBlank")) item.get("isBlank") as Boolean else false
            require(blank != item.has("originalPageIndex")) { "Choose an original page or an explicit blank" }
            val index = if (blank) null else integer(item.get("originalPageIndex"))
            val rotation = if (item.has("rotationDegrees")) turn(item.get("rotationDegrees")) else 0
            PageEdit(index, rotation)
        })
    }

    private fun pages(value: String, count: Int): List<Int> {
        require(value.isNotBlank()) { "Missing page selection" }
        val values = value.split(',')
        require(values.size <= SecurityLimits.MAX_PAGE_COUNT)
        return values.map { text ->
            val page = requireNotNull(text.trim().toIntOrNull()) { "Invalid page selection" }
            require(page in 1..count) { "Page out of range" }
            page - 1
        }
    }

    fun split(count: Int, params: JSONObject, targets: Int): List<List<PageEdit>> {
        require(targets in 1..SecurityLimits.MAX_BATCH_FDS)
        require(params.has("multiGroups") != params.has("pagesToKeep")) { "Ambiguous split request" }
        if (params.has("pagesToKeep")) {
            val indices = pages(params.get("pagesToKeep") as String, count)
            require(indices.size == targets)
            return indices.map { listOf(PageEdit(it)) }
        }
        val groups = JSONArray(params.get("multiGroups") as String)
        require(groups.length() == targets)
        var budget = SecurityLimits.MAX_PAGE_COUNT
        return List(targets) { i ->
            val group = groups.getJSONArray(i)
            require(group.length() in 1..budget) { "Invalid or excessive split group" }
            budget -= group.length()
            validate(count, List(group.length()) { j -> PageEdit(integer(group.get(j))) })
        }
    }

    fun delete(count: Int, params: JSONObject): List<PageEdit> {
        val removed = pages(params.get("pagesToDelete") as String, count).toSet()
        return validate(count, (0 until count).filterNot { it in removed }.map { PageEdit(it) })
    }

    fun rotate(count: Int, params: JSONObject): List<PageEdit> {
        val delta = turn(params.get("degrees"))
        val selected = if (params.has("pagesToRotate")) pages(params.get("pagesToRotate") as String, count).toSet() else null
        return validate(count, List(count) { PageEdit(it, if (selected == null || it in selected) delta else 0) })
    }
}
