package com.pdfchemy.app.ui

import com.pdfchemy.app.logic.FormFieldType
import com.pdfchemy.app.logic.InteractiveFieldSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FormBuilderStateTest {
    @Test
    fun authoredFieldsSurviveSaveAndRestoreWithoutLosingRadioSemantics() {
        val fields = listOf(
            InteractiveFieldSpec(0, "name", FormFieldType.TEXT, .1f, .2f, .5f, .08f, "Alice"),
            InteractiveFieldSpec(1, "delivery", FormFieldType.RADIO, .2f, .3f, .06f, .04f, "email", listOf("email")),
            InteractiveFieldSpec(1, "delivery", FormFieldType.RADIO, .2f, .4f, .06f, .04f, "", listOf("sms"))
        )

        val restored = FormBuilderState.decode(FormBuilderState.encode(fields))

        assertEquals(fields, restored)
    }

    @Test
    fun corruptOrInvalidSavedFieldsAreRejected() {
        val duplicate = InteractiveFieldSpec(0, "duplicate")
        assertTrue(runCatching { FormBuilderState.decode(FormBuilderState.encode(listOf(duplicate, duplicate))) }.isFailure)
        assertTrue(runCatching { FormBuilderState.decode(listOf(listOf(0, "broken"))) }.isFailure)
        assertTrue(runCatching {
            FormBuilderState.decode(FormBuilderState.encode(listOf(duplicate.copy(widthRatio = Float.NaN))))
        }.isFailure)
    }
}
