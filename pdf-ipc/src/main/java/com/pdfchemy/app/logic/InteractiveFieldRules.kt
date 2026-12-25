package com.pdfchemy.app.logic

import com.pdfchemy.app.security.SecurityLimits
import kotlin.math.round

/** Shared form-authoring geometry and validation; ratios are in displayed page coordinates. */
object InteractiveFieldRules {
    const val SNAP = 0.01f
    const val MIN_SIZE = 0.02f

    fun move(field: InteractiveFieldSpec, deltaX: Float, deltaY: Float): InteractiveFieldSpec {
        require(deltaX.isFinite() && deltaY.isFinite()) { "Invalid field movement" }
        return field.copy(
            xRatio = snap(field.xRatio + deltaX).coerceIn(0f, 1f - field.widthRatio),
            yRatio = snap(field.yRatio + deltaY).coerceIn(0f, 1f - field.heightRatio)
        )
    }

    fun resizeFromBottomRight(field: InteractiveFieldSpec, deltaX: Float, deltaY: Float): InteractiveFieldSpec {
        require(deltaX.isFinite() && deltaY.isFinite()) { "Invalid field resize" }
        return field.copy(
            widthRatio = snap(field.widthRatio + deltaX).coerceIn(MIN_SIZE, 1f - field.xRatio),
            heightRatio = snap(field.heightRatio + deltaY).coerceIn(MIN_SIZE, 1f - field.yRatio)
        )
    }

    fun duplicate(field: InteractiveFieldSpec, name: String): InteractiveFieldSpec = field.copy(
        name = name,
        xRatio = (field.xRatio + SNAP * 2).coerceIn(0f, 1f - field.widthRatio),
        yRatio = (field.yRatio + SNAP * 2).coerceIn(0f, 1f - field.heightRatio),
        defaultValue = if (field.type == FormFieldType.RADIO) "" else field.defaultValue
    )

    fun withPercentageGeometry(field: InteractiveFieldSpec, x: Float, y: Float, width: Float, height: Float): InteractiveFieldSpec {
        require(listOf(x, y, width, height).all { it.isFinite() }) { "Invalid field geometry" }
        val safeWidth = (width / 100f).coerceIn(MIN_SIZE, 1f)
        val safeHeight = (height / 100f).coerceIn(MIN_SIZE, 1f)
        return field.copy(
            xRatio = (x / 100f).coerceIn(0f, 1f - safeWidth),
            yRatio = (y / 100f).coerceIn(0f, 1f - safeHeight),
            widthRatio = safeWidth,
            heightRatio = safeHeight
        )
    }

    fun uniqueName(base: String, fields: List<InteractiveFieldSpec>): String {
        val clean = base.trim().ifEmpty { "field" }
        val names = fields.mapTo(mutableSetOf()) { it.name }
        if (clean !in names) return clean
        var suffix = 2
        while ("${clean}_$suffix" in names) suffix++
        return "${clean}_$suffix"
    }

    fun uniqueRadioValue(base: String, groupName: String, fields: List<InteractiveFieldSpec>): String {
        val clean = base.trim().ifEmpty { "Option" }
        val values = fields.filter { it.type == FormFieldType.RADIO && it.name.trim() == groupName.trim() }
            .mapTo(mutableSetOf()) { it.options.singleOrNull() }
        if (clean !in values) return clean
        var suffix = 2
        while ("${clean}_$suffix" in values) suffix++
        return "${clean}_$suffix"
    }

    fun requireValid(fields: List<InteractiveFieldSpec>) {
        SecurityLimits.enforceItemCount(fields.size, SecurityLimits.MAX_FORM_FIELDS, "Form fields")
        val nonRadioNames = mutableSetOf<String>()
        val radioGroups = fields.filter { it.type == FormFieldType.RADIO }.groupBy { it.name.trim() }
        for (field in fields) {
            val name = field.name.trim()
            require(name.isNotEmpty() && name.length <= 256) { "Field names must be nonempty and at most 256 characters" }
            require(field.pageIndex >= 0) { "Invalid field page" }
            require(listOf(field.xRatio, field.yRatio, field.widthRatio, field.heightRatio).all { it.isFinite() }) {
                "Invalid field geometry"
            }
            require(field.xRatio >= 0f && field.yRatio >= 0f &&
                field.widthRatio >= MIN_SIZE && field.heightRatio >= MIN_SIZE &&
                field.xRatio + field.widthRatio <= 1.0001f && field.yRatio + field.heightRatio <= 1.0001f) {
                "Field geometry must remain inside its page"
            }
            require(field.defaultValue.length <= SecurityLimits.MAX_METADATA_LENGTH && field.options.size <= 100) {
                "Field value or option quota exceeded"
            }
            require(field.options.all { it.isNotBlank() && it.length <= SecurityLimits.MAX_METADATA_LENGTH }) {
                "Field options must be nonempty"
            }
            if (field.type == FormFieldType.RADIO) {
                require(!nonRadioNames.contains(name)) { "Radio group names must not collide with other field types" }
                require(field.options.size == 1) { "Each radio widget needs exactly one export value" }
                require(field.defaultValue.isEmpty() || field.defaultValue == field.options[0]) {
                    "A radio widget can only select its own export value"
                }
            } else {
                require(!radioGroups.containsKey(name)) { "Field names must not collide with a radio group" }
                require(nonRadioNames.add(name)) { "Non-radio field names must be unique" }
            }
        }
        for ((name, widgets) in radioGroups) {
            require(name.isNotEmpty()) { "Radio group name missing" }
            require(!nonRadioNames.contains(name)) { "Radio group names must not collide with other field types" }
            require(widgets.map { it.options.single() }.distinct().size == widgets.size) {
                "Radio export values must be unique within a group"
            }
            require(widgets.count { it.defaultValue.isNotEmpty() } <= 1) {
                "A radio group can have at most one default selection"
            }
        }
    }

    private fun snap(value: Float): Float = round(value / SNAP) * SNAP
}
