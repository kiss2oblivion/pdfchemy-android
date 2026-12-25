package com.pdfchemy.app.ui

import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.snapshots.SnapshotStateList
import com.pdfchemy.app.logic.FormFieldType
import com.pdfchemy.app.logic.InteractiveFieldRules
import com.pdfchemy.app.logic.InteractiveFieldSpec

/** Bundle-safe form state; restored values pass the same validation as newly authored fields. */
object FormBuilderState {
    fun encode(fields: List<InteractiveFieldSpec>): ArrayList<Any> {
        val encoded = ArrayList<Any>()
        fields.forEach { field ->
            encoded.add(arrayListOf(
                field.pageIndex,
                field.name,
                field.type.name,
                field.xRatio,
                field.yRatio,
                field.widthRatio,
                field.heightRatio,
                field.defaultValue,
                ArrayList(field.options)
            ))
        }
        return encoded
    }

    fun decode(saved: List<*>): List<InteractiveFieldSpec> {
        val fields = saved.map { value ->
            val row = requireNotNull(value as? List<*>) { "Invalid saved form field" }
            require(row.size == 9) { "Invalid saved form field" }
            val options = requireNotNull(row[8] as? List<*>).map {
                requireNotNull(it as? String) { "Invalid saved field option" }
            }
            InteractiveFieldSpec(
                pageIndex = requireNotNull(row[0] as? Int) { "Invalid saved field page" },
                name = requireNotNull(row[1] as? String) { "Invalid saved field name" },
                type = FormFieldType.valueOf(requireNotNull(row[2] as? String)),
                xRatio = savedFloat(row[3]),
                yRatio = savedFloat(row[4]),
                widthRatio = savedFloat(row[5]),
                heightRatio = savedFloat(row[6]),
                defaultValue = requireNotNull(row[7] as? String) { "Invalid saved field value" },
                options = options
            )
        }
        InteractiveFieldRules.requireValid(fields)
        return fields
    }

    val snapshotSaver: Saver<SnapshotStateList<InteractiveFieldSpec>, ArrayList<Any>> = Saver(
        save = { encode(it) },
        restore = { mutableStateListOf<InteractiveFieldSpec>().also { restored -> restored.addAll(decode(it)) } }
    )

    private fun savedFloat(value: Any?): Float = when (value) {
        is Float -> value
        is Double -> value.toFloat()
        else -> throw IllegalArgumentException("Invalid saved field geometry")
    }
}
