package com.pdfchemy.app.jail.engines

import android.content.Context
import android.os.ParcelFileDescriptor
import com.pdfchemy.app.logic.FormFieldType
import com.pdfchemy.app.logic.FormFieldInfo
import com.pdfchemy.app.logic.InteractiveFieldSpec
import com.pdfchemy.app.logic.InteractiveFieldRules
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.form.*
import org.json.JSONArray
import org.json.JSONObject
import com.pdfchemy.app.jail.capabilityInput as FileInputStream
import com.pdfchemy.app.jail.boundedFileOutput as FileOutputStream

object AcroFormEngineWorker {

    fun execute(context: Context, sourceFd: ParcelFileDescriptor?, destFd: ParcelFileDescriptor?, paramsJson: String): String {
        return try {
            val params = JSONObject(paramsJson)
            when (params.getString("method")) {
                "hasAcroForm" -> {
                    val result = hasAcroForm(context, sourceFd!!)
                    JSONObject().put("success", true).put("hasAcroForm", result).toString()
                }
                "extractFields" -> {
                    val fields = extractFields(context, sourceFd!!)
                    val arr = JSONArray()
                    for (f in fields) {
                        val obj = JSONObject()
                        obj.put("name", f.name)
                        obj.put("fullyQualifiedName", f.fullyQualifiedName)
                        obj.put("type", f.type.name)
                        obj.put("value", f.value)
                        val opts = JSONArray()
                        for (o in f.possibleOptions) opts.put(o)
                        obj.put("possibleOptions", opts)
                        obj.put("isReadOnly", f.isReadOnly)
                        obj.put("isRequired", f.isRequired)
                        obj.put("pageIndex", f.pageIndex)
                        obj.put("xRatio", f.xRatio.toDouble())
                        obj.put("yRatio", f.yRatio.toDouble())
                        obj.put("widthRatio", f.widthRatio.toDouble())
                        obj.put("heightRatio", f.heightRatio.toDouble())
                        arr.put(obj)
                    }
                    JSONObject().put("success", true).put("fields", arr).toString()
                }
                "fillAndSaveForm" -> {
                    val fieldDataObj = params.getJSONObject("fieldData")
                    val fieldData = mutableMapOf<String, String>()
                    for (key in fieldDataObj.keys()) {
                        fieldData[key] = fieldDataObj.getString(key)
                    }
                    val flatten = params.optBoolean("flatten", false)
                    val success = fillAndSaveForm(context, sourceFd!!, destFd!!, fieldData, flatten)
                    JSONObject().put("success", success).toString()
                }
                "createAcroFormWithFields" -> {
                    val fieldsArr = params.getJSONArray("fields")
                    val fields = mutableListOf<InteractiveFieldSpec>()
                    for (i in 0 until fieldsArr.length()) {
                        val obj = fieldsArr.getJSONObject(i)
                        val optsArr = obj.getJSONArray("options")
                        val opts = mutableListOf<String>()
                        for (j in 0 until optsArr.length()) opts.add(optsArr.getString(j))
                        fields.add(InteractiveFieldSpec(
                            pageIndex = obj.getInt("pageIndex"),
                            name = obj.getString("name"),
                            type = FormFieldType.valueOf(obj.getString("type")),
                            xRatio = obj.getDouble("xRatio").toFloat(),
                            yRatio = obj.getDouble("yRatio").toFloat(),
                            widthRatio = obj.getDouble("widthRatio").toFloat(),
                            heightRatio = obj.getDouble("heightRatio").toFloat(),
                            defaultValue = obj.getString("defaultValue"),
                            options = opts
                        ))
                    }
                    val success = createAcroFormWithFields(context, sourceFd!!, destFd!!, fields)
                    JSONObject().put("success", success).toString()
                }
                else -> JSONObject().put("error", "Unknown method").toString()
            }
        } catch (e: Exception) {
            JSONObject().put("error", e.message).toString()
        }
    }

    private fun hasAcroForm(context: Context, sourceFd: ParcelFileDescriptor): Boolean {
        PDFBoxResourceLoader.init(context)
        var doc: PDDocument? = null
        return try {
            FileInputStream(sourceFd.fileDescriptor).use { stream ->
                doc = PDDocument.load(stream, com.pdfchemy.app.jail.JailMemory.settings())
                doc?.documentCatalog?.acroForm != null
            }
        } catch (e: Exception) {
            false
        } finally {
            doc?.close()
        }
    }

    private fun extractFields(context: Context, sourceFd: ParcelFileDescriptor): List<FormFieldInfo> {
        PDFBoxResourceLoader.init(context)
        var doc: PDDocument? = null
        val result = mutableListOf<FormFieldInfo>()
        try {
            FileInputStream(sourceFd.fileDescriptor).use { stream ->
                doc = PDDocument.load(stream, com.pdfchemy.app.jail.JailMemory.settings())
                val acroForm = doc?.documentCatalog?.acroForm ?: return emptyList()

                for (field in acroForm.fieldTree) {
                    if (result.size >= JailQuotas.MAX_FORM_FIELDS) {
                        break // Enforce quota limit
                    }
                    val type = when (field) {
                        is PDCheckBox -> FormFieldType.CHECKBOX
                        is PDRadioButton -> FormFieldType.RADIO
                        is PDComboBox -> FormFieldType.CHOICE
                        is PDListBox -> FormFieldType.CHOICE
                        is PDSignatureField -> FormFieldType.SIGNATURE
                        is PDTextField -> FormFieldType.TEXT
                        else -> FormFieldType.OTHER
                    }
                    val options = if (field is PDChoice) {
                        field.optionsDisplayValues.ifEmpty { field.options }
                    } else emptyList()

                    val widget = field.widgets.firstOrNull()
                    var pageIdx = 0
                    var xRatio = 0.05f
                    var yRatio = 0.05f
                    var wRatio = 0.4f
                    var hRatio = 0.04f

                    if (widget != null) {
                        var p = widget.page
                        if (p == null) {
                            for ((idx, page) in doc!!.pages.withIndex()) {
                                if (page.annotations.any { it.cosObject == widget.cosObject }) {
                                    p = page
                                    pageIdx = idx
                                    break
                                }
                            }
                        } else {
                            val foundIdx = doc!!.pages.indexOf(p)
                            if (foundIdx >= 0) pageIdx = foundIdx
                        }

                        val pageBox = p?.cropBox ?: p?.mediaBox ?: PDRectangle.A4
                        val pw = pageBox.width.coerceAtLeast(1f)
                        val ph = pageBox.height.coerceAtLeast(1f)
                        val rect = widget.rectangle
                        if (rect != null && rect.width > 0 && rect.height > 0) {
                            val left = ((rect.lowerLeftX - pageBox.lowerLeftX) / pw).coerceIn(0f, 1f)
                            val top = ((pageBox.upperRightY - rect.upperRightY) / ph).coerceIn(0f, 1f)
                            val right = ((rect.upperRightX - pageBox.lowerLeftX) / pw).coerceIn(left, 1f)
                            val bottom = ((pageBox.upperRightY - rect.lowerLeftY) / ph).coerceIn(top, 1f)
                            val width = right - left
                            val height = bottom - top
                            when (((p?.rotation ?: 0) % 360 + 360) % 360) {
                                90 -> { xRatio = 1f - bottom; yRatio = left; wRatio = height; hRatio = width }
                                180 -> { xRatio = 1f - right; yRatio = 1f - bottom; wRatio = width; hRatio = height }
                                270 -> { xRatio = top; yRatio = 1f - right; wRatio = height; hRatio = width }
                                else -> { xRatio = left; yRatio = top; wRatio = width; hRatio = height }
                            }
                        }
                    }

                    result.add(
                        FormFieldInfo(
                            name = field.partialName ?: "",
                            fullyQualifiedName = field.fullyQualifiedName ?: "",
                            type = type,
                            value = field.valueAsString ?: "",
                            possibleOptions = options,
                            isReadOnly = field.isReadOnly,
                            isRequired = field.isRequired,
                            pageIndex = pageIdx,
                            xRatio = xRatio,
                            yRatio = yRatio,
                            widthRatio = wRatio,
                            heightRatio = hRatio
                        )
                    )
                }
            }
        } catch (e: Exception) {
            com.pdfchemy.app.jail.AppLogger.e("Failed to extract AcroForm fields: ${e.message}", e)
        } finally {
            doc?.close()
        }
        return result
    }

    private fun fillAndSaveForm(
        context: Context,
        sourceFd: ParcelFileDescriptor,
        destFd: ParcelFileDescriptor,
        fieldData: Map<String, String>,
        flatten: Boolean = false
    ): Boolean {
        PDFBoxResourceLoader.init(context)
        var doc: PDDocument? = null
        return try {
            FileInputStream(sourceFd.fileDescriptor).use { inStream ->
                doc = PDDocument.load(inStream, com.pdfchemy.app.jail.JailMemory.settings())
                val catalog = doc?.documentCatalog ?: return false
                val acroForm = catalog.acroForm ?: return false

                for ((fqn, value) in fieldData) {
                    val field = acroForm.getField(fqn)
                    if (field != null && !field.isReadOnly) {
                        try {
                            if (field is PDCheckBox) {
                                if (value.equals("Yes", ignoreCase = true) || value.equals("true", ignoreCase = true) || value == "1") {
                                    field.check()
                                } else {
                                    field.unCheck()
                                }
                            } else {
                                setFieldValueSafely(field, value)
                            }
                        } catch (e: Exception) {
                            com.pdfchemy.app.jail.AppLogger.w("Could not set field ${fqn} to ${value}: ${e.message}")
                        }
                    }
                }

                if (flatten) {
                    acroForm.flatten()
                } else {
                    acroForm.setNeedAppearances(true)
                    acroForm.cosObject.setBoolean(COSName.NEED_APPEARANCES, true)
                }

                com.pdfchemy.app.jail.boundedFileOutput(destFd.fileDescriptor).use { outStream ->
                    doc?.save(outStream)
                }
                true
            }
        } catch (e: Exception) {
            com.pdfchemy.app.jail.AppLogger.e("Failed to fill AcroForm: ${e.message}", e)
            false
        } finally {
            doc?.close()
        }
    }

    private fun createAcroFormWithFields(
        context: Context,
        sourceFd: ParcelFileDescriptor,
        destFd: ParcelFileDescriptor,
        fields: List<InteractiveFieldSpec>
    ): Boolean {
        PDFBoxResourceLoader.init(context)
        var doc: PDDocument? = null
        return try {
            InteractiveFieldRules.requireValid(fields)
            FileInputStream(sourceFd.fileDescriptor).use { inStream ->
                doc = PDDocument.load(inStream, com.pdfchemy.app.jail.JailMemory.settings())
                val document = doc ?: return false
                val catalog = document.documentCatalog
                var acroForm = catalog.acroForm
                if (acroForm == null) {
                    acroForm = PDAcroForm(document)
                    catalog.acroForm = acroForm
                }

                var dr = acroForm.defaultResources
                if (dr == null) {
                    dr = PDResources()
                    acroForm.defaultResources = dr
                }
                val helvName = COSName.getPDFName("Helv")
                dr.put(helvName, PDType1Font.HELVETICA)
                acroForm.defaultAppearance = "/Helv 12 Tf 0 g"

                val pageCount = document.numberOfPages
                val radioGroups = mutableMapOf<String, PDRadioButton>()
                for (spec in fields) {
                    require(spec.pageIndex in 0 until pageCount) { "Invalid field page" }
                    val page = document.getPage(spec.pageIndex)
                    val cropBox = page.cropBox ?: page.mediaBox
                    val pw = cropBox.width
                    val ph = cropBox.height
                    val rot = ((page.rotation % 360) + 360) % 360

                    val rect = when (rot) {
                        90 -> {
                            val x = cropBox.lowerLeftX + spec.yRatio.coerceIn(0f, 1f) * pw
                            val y = cropBox.lowerLeftY + spec.xRatio.coerceIn(0f, 1f) * ph
                            val w = spec.heightRatio.coerceIn(0.01f, 1f) * pw
                            val h = spec.widthRatio.coerceIn(0.01f, 1f) * ph
                            PDRectangle(x, y, w, h)
                        }
                        180 -> {
                            val x = cropBox.lowerLeftX + pw - (spec.xRatio.coerceIn(0f, 1f) + spec.widthRatio.coerceIn(0.01f, 1f)) * pw
                            val y = cropBox.lowerLeftY + spec.yRatio.coerceIn(0f, 1f) * ph
                            val w = spec.widthRatio.coerceIn(0.01f, 1f) * pw
                            val h = spec.heightRatio.coerceIn(0.01f, 1f) * ph
                            PDRectangle(x, y, w, h)
                        }
                        270 -> {
                            val x = cropBox.lowerLeftX + pw - (spec.yRatio.coerceIn(0f, 1f) + spec.heightRatio.coerceIn(0.01f, 1f)) * pw
                            val y = cropBox.lowerLeftY + ph - (spec.xRatio.coerceIn(0f, 1f) + spec.widthRatio.coerceIn(0.01f, 1f)) * ph
                            val w = spec.heightRatio.coerceIn(0.01f, 1f) * pw
                            val h = spec.widthRatio.coerceIn(0.01f, 1f) * ph
                            PDRectangle(x, y, w, h)
                        }
                        else -> {
                            val x = cropBox.lowerLeftX + (spec.xRatio.coerceIn(0f, 1f) * pw)
                            val w = (spec.widthRatio.coerceIn(0.01f, 1f) * pw)
                            val h = (spec.heightRatio.coerceIn(0.01f, 1f) * ph)
                            val y = cropBox.lowerLeftY + (ph - (spec.yRatio.coerceIn(0f, 1f) + spec.heightRatio.coerceIn(0.01f, 1f)) * ph)
                            PDRectangle(x, y, w, h)
                        }
                    }

                    when (spec.type) {
                        FormFieldType.CHECKBOX -> {
                            val cb = PDCheckBox(acroForm)
                            cb.partialName = spec.name.trim()
                            val widget = cb.widgets.firstOrNull() ?: PDAnnotationWidget().also {
                                cb.widgets = listOf(it)
                            }
                            widget.rectangle = rect
                            widget.page = page
                            widget.isPrinted = true
                            page.annotations.add(widget)
                            if (spec.defaultValue.equals("Yes", true) || spec.defaultValue.equals("true", true) || spec.defaultValue.equals("1", true)) {
                                cb.check()
                            } else {
                                cb.unCheck()
                            }
                            acroForm.fields.add(cb)
                        }
                        FormFieldType.CHOICE -> {
                            val combo = PDComboBox(acroForm)
                            combo.partialName = spec.name.trim()
                            combo.defaultAppearance = "/Helv 12 Tf 0 g"
                            if (spec.options.isNotEmpty()) {
                                combo.options = spec.options
                            }
                            val widget = combo.widgets.firstOrNull() ?: PDAnnotationWidget().also {
                                combo.widgets = listOf(it)
                            }
                            widget.rectangle = rect
                            widget.page = page
                            widget.isPrinted = true
                            page.annotations.add(widget)
                            if (spec.defaultValue.isNotBlank()) {
                                setFieldValueSafely(combo, spec.defaultValue)
                            } else if (spec.options.isNotEmpty()) {
                                setFieldValueSafely(combo, spec.options.first())
                            }
                            acroForm.fields.add(combo)
                        }
                        FormFieldType.RADIO -> {
                            val groupName = spec.name.trim()
                            val exportValue = spec.options.single()
                            val radio = radioGroups.getOrPut(groupName) {
                                PDRadioButton(acroForm).also { group ->
                                    group.partialName = groupName
                                    group.exportValues = fields.filter {
                                        it.type == FormFieldType.RADIO && it.name.trim() == groupName
                                    }.map { it.options.single() }
                                    // A terminal field without /Kids is its own widget in PDFBox.
                                    // Start with an explicit empty list so the field dictionary is
                                    // never accidentally reused as its first radio-button widget.
                                    group.widgets = emptyList()
                                    acroForm.fields.add(group)
                                }
                            }
                            val widget = PDAnnotationWidget()
                            radio.widgets = radio.widgets + widget
                            widget.rectangle = rect
                            widget.page = page
                            widget.isPrinted = true
                            page.annotations.add(widget)
                            setRadioWidgetAppearance(document, widget, exportValue, spec.defaultValue == exportValue)
                        }
                        FormFieldType.SIGNATURE -> {
                            val sig = PDSignatureField(acroForm)
                            sig.partialName = spec.name.trim()
                            val widget = sig.widgets.firstOrNull() ?: PDAnnotationWidget().also {
                                sig.widgets = listOf(it)
                            }
                            widget.rectangle = rect
                            widget.page = page
                            widget.isPrinted = true
                            page.annotations.add(widget)
                            acroForm.fields.add(sig)
                        }
                        else -> {
                            val tf = PDTextField(acroForm)
                            tf.partialName = spec.name.trim()
                            tf.defaultAppearance = "/Helv 12 Tf 0 g"
                            val widget = tf.widgets.firstOrNull() ?: PDAnnotationWidget().also {
                                tf.widgets = listOf(it)
                            }
                            widget.rectangle = rect
                            widget.page = page
                            widget.isPrinted = true
                            page.annotations.add(widget)
                            if (spec.defaultValue.isNotBlank()) {
                                setFieldValueSafely(tf, spec.defaultValue)
                            }
                            acroForm.fields.add(tf)
                        }
                    }
                }

                for ((groupName, radio) in radioGroups) {
                    val selected = fields.firstOrNull {
                        it.type == FormFieldType.RADIO && it.name.trim() == groupName && it.defaultValue.isNotEmpty()
                    }?.options?.single()
                    radio.cosObject.setItem(COSName.V, COSName.getPDFName(selected ?: "Off"))
                    radio.defaultValue = selected ?: "Off"
                }
                acroForm.setNeedAppearances(true)
                acroForm.cosObject.setBoolean(COSName.NEED_APPEARANCES, true)

                com.pdfchemy.app.jail.boundedFileOutput(destFd.fileDescriptor).use { outStream ->
                    document.save(outStream)
                }
                true
            }
        } catch (e: Exception) {
            com.pdfchemy.app.jail.AppLogger.e("Failed to create AcroForm fields: ${e.message}", e)
            false
        } finally {
            doc?.close()
        }
    }

    private fun setRadioWidgetAppearance(
        document: PDDocument,
        widget: PDAnnotationWidget,
        exportValue: String,
        selected: Boolean
    ) {
        val rect = requireNotNull(widget.rectangle)
        val width = rect.width.coerceAtLeast(1f)
        val height = rect.height.coerceAtLeast(1f)
        fun appearance(on: Boolean): com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream {
            val stream = com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream(document)
            stream.bBox = PDRectangle(width, height)
            stream.resources = PDResources()
            com.tom_roush.pdfbox.pdmodel.PDPageContentStream(document, stream).use { content ->
                val centerX = width / 2f
                val centerY = height / 2f
                val radius = minOf(width, height) * 0.42f
                content.setNonStrokingColor(1f, 1f, 1f)
                radioCircle(content, centerX, centerY, radius)
                content.fill()
                content.setStrokingColor(0.15f, 0.15f, 0.15f)
                content.setLineWidth(maxOf(0.8f, minOf(width, height) * 0.06f))
                radioCircle(content, centerX, centerY, radius)
                content.stroke()
                if (on) {
                    content.setNonStrokingColor(0.1f, 0.32f, 0.65f)
                    radioCircle(content, centerX, centerY, radius * 0.55f)
                    content.fill()
                }
            }
            return stream
        }
        val normal = com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceEntry(COSDictionary())
        (normal.cosObject as COSDictionary).setItem(COSName.OFF, appearance(false))
        (normal.cosObject as COSDictionary).setItem(COSName.getPDFName(exportValue), appearance(true))
        widget.appearance = com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAppearanceDictionary().apply {
            normalAppearance = normal
        }
        widget.setAppearanceState(if (selected) exportValue else "Off")
    }

    private fun radioCircle(content: com.tom_roush.pdfbox.pdmodel.PDPageContentStream, x: Float, y: Float, radius: Float) {
        val control = radius * 0.5522848f
        content.moveTo(x + radius, y)
        content.curveTo(x + radius, y + control, x + control, y + radius, x, y + radius)
        content.curveTo(x - control, y + radius, x - radius, y + control, x - radius, y)
        content.curveTo(x - radius, y - control, x - control, y - radius, x, y - radius)
        content.curveTo(x + control, y - radius, x + radius, y - control, x + radius, y)
        content.closePath()
    }

    internal fun setFieldValueSafely(field: PDField, value: String) {
        try {
            field.setValue(value)
        } catch (_: IllegalArgumentException) {
            field.setValue(SignatureEngineWorker.sanitizeForWinAnsi(value))
        }
    }
}
