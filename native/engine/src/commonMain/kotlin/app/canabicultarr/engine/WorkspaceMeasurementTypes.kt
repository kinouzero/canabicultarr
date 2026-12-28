package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.db.Workspace_preset
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private val natures = listOf(
    Option("other", "serverOther"), Option("temperature", "temperature"), Option("air_humidity", "air_humidity"),
    Option("substrate_moisture", "serverMoisture"), Option("illuminance", "illuminance"),
    Option("carbon_dioxide", "serverCarbon"), Option("ph", "ph"), Option("conductivity", "conductivity"),
    Option("pressure", "serverPressure"), Option("power", "power"), Option("energy", "serverEnergy"),
    Option("water_level", "serverLevel"), Option("battery", "battery"), Option("binary", "serverBinary"),
)
private val measurementCode = Regex("[a-z][a-z0-9_]{0,49}")
private val reservedCodes = measurementKinds.map { it.lowercase() }.toSet()

@Serializable
internal data class MeasurementDefinition(val code: String, val nature: String, val unit: String, val decimals: Int) {
    val label get() = natures.first { it.value == nature }.label
    val caption get() = listOf(code, unit).filter(String::isNotEmpty).joinToString(" · ")

    fun error(): String? = when {
        !measurementCode.matches(code) || code in reservedCodes -> "measurementCodeInvalid"
        natures.none { it.value == nature } || decimals !in 0..6 -> "invalidWorkspace"
        nature == "substrate_moisture" && unit != "%" -> "measurementMoistureUnit"
        unit.isNotEmpty() && (unit.validName(24) != unit || unit.any(Char::isISOControl)) -> "invalidName"
        else -> null
    }
}

// A name-only type from an existing profile has no predefined unit or precision.
private fun definition(body: String): MeasurementDefinition? {
    if (body.isEmpty() || body.length > 512) return null
    val value = try {
        Json.decodeFromString<MeasurementDefinition>(body)
    } catch (_: IllegalArgumentException) {
        return null
    }
    return value.takeIf { it.error() == null && Json.encodeToString(it) == body }
}

internal fun validMeasurementType(body: String) = body.isEmpty() || definition(body) != null

private inline fun ProfileDatabase.eachMeasurementType(checkCancelled: () -> Unit, visit: (String, String) -> Unit) {
    var cursor = ""
    do {
        checkCancelled()
        val rows = measurementTypesQueries.definitions(cursor).executeAsList()
        for (row in rows) {
            visit(row.id, row.body)
            cursor = row.id
        }
    } while (rows.size == 100)
}

internal fun ProfileDatabase.validMeasurementTypes(checkCancelled: () -> Unit): Boolean {
    val codes = mutableSetOf<String>()
    val units = mutableMapOf<String, String>()
    eachMeasurementType(checkCancelled) { id, body ->
        val type = definition(body) ?: return false
        if (!codes.add(type.code)) return false
        if (type.unit.isNotEmpty()) units[id] = type.unit
    }
    if (units.isEmpty()) return true
    var cursor = ""
    do {
        checkCancelled()
        val rows = measurementTypesQueries.channelUnits(cursor).executeAsList()
        for (row in rows) {
            val expected = units[row.kind]
            if (expected != null && row.unit != expected) return false
            cursor = row.id
        }
    } while (rows.size == 100)
    return true
}

internal data class CustomMeasurement(val name: String, val definition: MeasurementDefinition?)

internal fun ProfileDatabase.customMeasurements(kinds: List<String>): Map<String, CustomMeasurement> {
    val custom = kinds.filterNot { it in measurementKinds }.distinct()
    if (custom.isEmpty()) return emptyMap()
    return measurementTypesQueries.byKind(custom).executeAsList().associate {
        it.id to CustomMeasurement(it.name, definition(it.body))
    }
}

private fun Workspace_preset.channelOption(): Option {
    val unit = definition(body)?.unit.orEmpty()
    return Option(id, name = if (unit.isEmpty()) name else "$name ($unit)")
}

internal fun WorkspaceController.channelKinds(selected: String? = null): List<Option> {
    if (selected == null) return labels(*measurementKinds.toTypedArray()) +
        q.presets("measureTypes", "", 100, 0).executeAsList().map { it.channelOption() }
    if (selected in measurementKinds) return labels(selected)
    val type = q.preset(selected, "measureTypes").executeAsOneOrNull() ?: missing()
    return listOf(type.channelOption())
}

internal fun WorkspaceController.channelTypePicker(subject: String): Panel {
    val standard = if (request.page == 1 && term.isEmpty()) {
        measurementKinds.map { kind -> link(kind, "newChannel", "$id:$kind") }
    } else emptyList()
    val custom = q.presets("measureTypes", term, limit, offset).executeAsList().map { type ->
        measurementTypeRow(type.name, type.body).copy(screen = "newChannel", id = "$id:" + type.id)
    }
    return paged("measurementKind", subject, custom, standard)
}

internal fun WorkspaceController.channelUnit(kind: String, entered: String): String {
    val required = if (kind in measurementKinds) "" else {
        val preset = q.preset(kind, "measureTypes").executeAsOneOrNull() ?: invalid()
        if (preset.body.isEmpty()) "" else definition(preset.body)?.unit ?: invalid()
    }
    if (required.isNotEmpty() && entered.isNotEmpty() && required != entered) invalid("measurementUnitMismatch")
    return entered.ifEmpty { required }.label(24)
}

internal fun measurementTypeRow(name: String, body: String): Row {
    val type = definition(body) ?: return Row(name = name)
    val sample = listOf(0L.formattedStock(type.decimals), type.unit).filter(String::isNotEmpty).joinToString(" ")
    return Row(name = name, detail = type.code + " · " + sample, badge = type.label)
}

internal fun WorkspaceController.measurementTypes(): Panel {
    val kind = "measureTypes"
    if (request.screen == kind) return paged(kind, "", q.presets(kind, term, limit, offset).executeAsList().map {
        measurementTypeRow(it.name, it.body).copy(screen = "measureType", id = it.id)
    }, if (request.page == 1 && term.isEmpty()) listOf(link("newType", "newMeasureType")) else emptyList())

    val create = request.screen == "newMeasureType"
    val item = if (create) null else q.preset(id, kind).executeAsOneOrNull() ?: missing()
    val queries = db.measurementTypesQueries
    val used = !create && queries.inUse(id).executeAsOne()
    if (request.screen == "deleteMeasureType") {
        if (used) invalid("measurementInUse")
        return form(request.screen, listOf(Field("confirm", "guestConfirm", "toggle", "false")),
            checkNotNull(item).name, action = request.screen) { values ->
            if (values["confirm"] != "true") invalid()
            queries.removeUnused(id)
        }
    }

    val type = item?.let { definition(it.body) }
    val fields = buildList {
        add(nameField(item?.name.orEmpty()))
        if (!used) {
            add(Field("code", "serverCode", value = type?.code.orEmpty(), required = type != null))
            add(choice("nature", "measurementNature", natures, type?.nature ?: "other", true))
            add(Field("unit", "unit", value = type?.unit.orEmpty()))
            add(choice("decimal_places", "decimalPlaces", (0..6).map { Option(it.toString(), name = it.toString()) },
                type?.decimals?.toString() ?: "3", true))
        }
    }
    val rows = buildList {
        if (used) {
            if (type != null) {
                add(Row("measurementNature", type.caption, badge = type.label))
                add(Row("decimalPlaces", type.decimals.toString()))
            }
            add(Row("measurementInUse"))
        } else if (!create) add(link("deleteMeasureType", "deleteMeasureType", id))
    }
    return form(if (create) "newType" else "edit", fields, rows = rows) { values ->
        val name = values.getValue("name").label()
        val key = name.lowercase()
        if (q.otherPreset(kind, key, item?.id.orEmpty()).executeAsOne()) invalid("workspaceDuplicate")
        val record = item?.id ?: idForRecord()
        val body = if (used) checkNotNull(item).body else {
            val code = values.getValue("code").lowercase().ifEmpty { "measure_" + record.replace("-", "") }
            val next = MeasurementDefinition(code, values.getValue("nature"), values.getValue("unit"),
                values.getValue("decimal_places").toInt())
            next.error()?.let { invalid(it) }
            db.eachMeasurementType(checkCancelled) { other, body ->
                if (other != record && definition(body)?.code == code) invalid("measurementCodeInvalid")
            }
            Json.encodeToString(next)
        }
        if (create) q.insertPreset(record, kind, name, key, body)
        else q.editPreset(name, key, body, record, kind)
    }
}
