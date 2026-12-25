package com.pdfchemy.app.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InteractiveFieldRulesTest {
    private val field = InteractiveFieldSpec(
        pageIndex = 0, name = "field", xRatio = 0.2f, yRatio = 0.2f,
        widthRatio = 0.2f, heightRatio = 0.1f
    )

    @Test
    fun movementSnapsAndStaysInsidePage() {
        val moved = InteractiveFieldRules.move(field, 0.034f, -0.04f)
        assertEquals(0.23f, moved.xRatio, 0.0001f)
        assertEquals(0.16f, moved.yRatio, 0.0001f)
        val clamped = InteractiveFieldRules.move(field, 10f, -10f)
        assertEquals(0.8f, clamped.xRatio, 0.0001f)
        assertEquals(0f, clamped.yRatio, 0.0001f)
    }

    @Test
    fun resizeEnforcesMinimumAndPageEdge() {
        val enlarged = InteractiveFieldRules.resizeFromBottomRight(field, 0.5f, 0.2f)
        assertEquals(0.7f, enlarged.widthRatio, 0.0001f)
        assertEquals(0.3f, enlarged.heightRatio, 0.0001f)
        val shrunk = InteractiveFieldRules.resizeFromBottomRight(field, -10f, -10f)
        assertEquals(InteractiveFieldRules.MIN_SIZE, shrunk.widthRatio)
        assertEquals(InteractiveFieldRules.MIN_SIZE, shrunk.heightRatio)
        val beyondEdge = InteractiveFieldRules.resizeFromBottomRight(field, 10f, 10f)
        assertEquals(0.8f, beyondEdge.widthRatio, 0.0001f)
        assertEquals(0.8f, beyondEdge.heightRatio, 0.0001f)
    }

    @Test
    fun percentageGeometryProvidesKeyboardAlternative() {
        val updated = InteractiveFieldRules.withPercentageGeometry(field, 95f, 90f, 20f, 20f)
        assertEquals(0.8f, updated.xRatio, 0.0001f)
        assertEquals(0.8f, updated.yRatio, 0.0001f)
        assertEquals(0.2f, updated.widthRatio, 0.0001f)
        assertEquals(0.2f, updated.heightRatio, 0.0001f)
    }

    @Test
    fun radioGroupsPermitSharedNamesButRequireDistinctExportValues() {
        val first = field.copy(name = "delivery", type = FormFieldType.RADIO, options = listOf("email"), defaultValue = "email")
        val second = field.copy(name = "delivery", type = FormFieldType.RADIO, options = listOf("sms"), yRatio = 0.4f)
        InteractiveFieldRules.requireValid(listOf(first, second))
        assertTrue(runCatching {
            InteractiveFieldRules.requireValid(listOf(first, second.copy(options = listOf("email"))))
        }.isFailure)
        assertTrue(runCatching {
            InteractiveFieldRules.requireValid(listOf(first, second.copy(defaultValue = "sms")))
        }.isFailure)
    }

    @Test
    fun nonRadioNamesAndRadioGroupCollisionsAreRejected() {
        assertTrue(runCatching { InteractiveFieldRules.requireValid(listOf(field, field)) }.isFailure)
        val radio = field.copy(name = "field", type = FormFieldType.RADIO, options = listOf("on"))
        assertTrue(runCatching { InteractiveFieldRules.requireValid(listOf(field, radio)) }.isFailure)
        assertEquals("field_2", InteractiveFieldRules.uniqueName("field", listOf(field)))
        assertEquals("email_2", InteractiveFieldRules.uniqueRadioValue("email", "delivery", listOf(radio.copy(name = "delivery", options = listOf("email")))))
    }
}
