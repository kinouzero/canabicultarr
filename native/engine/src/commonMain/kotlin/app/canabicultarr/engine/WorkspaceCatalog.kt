package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.AddEntry
import kotlin.time.Instant

internal fun WorkspaceController.locations(): Panel {
    val locations = db.locationEditQueries
    fun room(key: String) = q.room(key).executeAsOneOrNull() ?: missing()
    fun zone() = q.zone(id).executeAsOneOrNull() ?: missing()
    fun editor(isRoom: Boolean, parent: String, current: String? = null): Panel {
        val subject = if (isRoom) siteName(parent) else room(parent).name
        return form(request.screen, listOf(nameField(current.orEmpty())), subject) { values ->
            val name = values.getValue("name").label()
            val key = name.lowercase()
            with(db.dashboardQueries) {
                val existing = if (isRoom) findRoom(parent, key) else findZone(parent, key)
                val match = existing.executeAsOneOrNull()
                if (match != null && (current == null || match != id)) invalid("locationTaken")
                when {
                    current == null && isRoom -> insertRoom(idForRecord(), parent, name, key)
                    current == null -> insertZone(idForRecord(), parent, name, key)
                    isRoom -> locations.renameRoom(name, key, id)
                    else -> locations.renameZone(name, key, id)
                }
            }
        }
    }
    when (request.screen) {
        "newRoom" -> return editor(true, id)
        "newZone" -> return editor(false, id)
        "editRoom" -> return room(id).let { editor(true, it.site_id, it.name) }
        "editZone" -> return zone().let { editor(false, it.room_id, it.name) }
        "locations" -> {
            val site = siteName()
            val rows = if (term.isEmpty()) q.sitePlaces(id, term, limit, offset).executeAsList().map {
                Row("room", it.name, it.count.toString(), badge = "zonesList", screen = "room", id = it.id)
            } else db.stagePlanQueries.availableTargets(id, term, limit, offset).executeAsList().map {
                val target = if (it.zone_id == null) "room" else "zone"
                Row(target, placeName(it.room, it.zone), screen = target, id = it.zone_id ?: it.room_id)
            }
            return paged("locations", site, rows, locationCoverRows("site") + listOf(
                link("placeChannels", "siteChannels", id), link("assignEquipment", "assignSite", id),
                link("sitePhotos", "sitePhotos", id), link("newRoom", "newRoom", id), link("sitePlants", "sitePlants", id),
            ))
        }
        "room" -> return paged("zonesList", room(id).name, q.zones(id, term, limit, offset).executeAsList().map {
            Row("zone", it.name, screen = "zone", id = it.id)
        }, locationCoverRows("room") + listOf(
            link("placeChannels", "roomChannels", id), link("assignEquipment", "assignRoom", id),
            link("roomPhotos", "roomPhotos", id), link("editRoom", "editRoom", id),
            link("newZone", "newZone", id), link("unassignedPlants", "roomPlants", id),
        ))
    }
    val place = if (request.screen == "zone") zone() else null
    val parent = if (request.screen == "sitePlants") null else room(place?.room_id ?: id)
    val subject = if (parent == null) siteName() else placeName(parent.name, place?.name)
    val rows = locations.plantsAt(parent?.site_id ?: id, parent?.name, place?.name, term.removePrefix("#"), limit, offset)
        .executeAsList().map {
            Row(name = it.title + " #" + it.id.take(8), detail = if (it.title == it.strain_name) "" else it.strain_name,
                badge = it.stage, screen = "plant", id = it.id)
        }
    return paged("plants", subject, rows, if (place == null) emptyList() else locationCoverRows("zone") + listOf(
        link("placeChannels", "zoneChannels", id), link("assignEquipment", "assignZone", id),
        link("zonePhotos", "zonePhotos", id), link("editZone", "editZone", id),
    ))
}

private val historyWindows = listOf("7", "30", "90", "all")

internal fun WorkspaceController.historyPeriods(subject: String): Panel {
    if (request.save || request.page != 1 || request.search.isNotEmpty() || ':' in id) invalid()
    val prefix = if (id.isEmpty()) "" else "$id:"
    val screen = request.screen.removeSuffix("Periods")
    return Panel("choosePeriod", subject, historyWindows.map { key ->
        link(reportPeriod(key).title, screen, "$prefix$key:$now")
    })
}

// Hold both boundaries steady when the user searches or turns a page.
internal fun WorkspaceController.historyPeriod(scope: String): ReportPeriod {
    if (id == scope) return reportPeriod("all")
    val suffix = if (scope.isEmpty()) id else id.removePrefix("$scope:")
    val key = suffix.substringBefore(':')
    val end = suffix.substringAfter(':', "").toLongOrNull() ?: invalid()
    if (key !in historyWindows || end !in 1..now || suffix != "$key:$end") invalid()
    val period = reportPeriod(key)
    val start = if (key == "all") 0L else (period.start - (now - end)).coerceAtLeast(0L)
    return period.copy(start = start, end = end)
}

internal fun WorkspaceController.history(): Panel {
    val scope = id.substringBefore(':')
    val plant = if (request.screen.startsWith("plantHistory")) plants.get(scope) else null
    val subject = plant?.title() ?: siteName(scope)
    if (request.screen.endsWith("Periods")) return historyPeriods(subject)
    val period = historyPeriod(scope)
    return paged(if (id == scope) "journal" else period.title, subject,
        q.history(plant?.id, plant?.siteId ?: scope, period.start, period.end, term, limit, offset).executeAsList().map {
            Row(name = it.coalesce, detail = it.note.orEmpty(), at = it.occurred_at,
                screen = if (it.can_review == 1L) "entryReview" else "", id = it.id)
        })
}

internal fun nameField(name: String = "") = Field("name", "workspaceName", value = name, required = true)

internal fun WorkspaceController.presetOptions(kind: String) =
    q.presets(kind, "", 100, 0).executeAsList().map { Option(it.id, name = it.name) }

internal fun WorkspaceController.presets(kind: String, edit: String, create: String, add: String): Panel {
    if (request.screen == kind) return paged(kind, "", q.presets(kind, term, limit, offset).executeAsList().map {
        Row(name = it.name, detail = it.body, screen = edit, id = it.id)
    }, listOf(link(add, create)))
    val item = if (request.screen == edit) q.preset(id, kind).executeAsOneOrNull() ?: missing() else null
    val template = kind == "templates"
    val fields = buildList {
        add(nameField(item?.name.orEmpty()))
        if (template) add(Field("body", "templateText", "notes", item?.body.orEmpty(), required = true))
    }
    val rows = when {
        template -> if (item == null) templateHelp else templateHelp + link("deleteTemplate", "deleteTemplate", id)
        kind == "eventTypes" && item != null -> listOf(link("deleteEventType", "deleteEventType", id))
        kind == "careTypes" -> careTypeActions(item?.id)
        else -> emptyList()
    }
    return form(if (item == null) add else "edit", fields, rows = rows) { values ->
        val name = values.getValue("name").label(if (kind == "careTypes") 80 else 120)
        val key = name.lowercase()
        val body = if (template) values.getValue("body").label(1600) else ""
        if (q.otherPreset(kind, key, item?.id.orEmpty()).executeAsOne()) invalid("workspaceDuplicate")
        when {
            kind == "careTypes" -> saveCareType(item?.name, name, key)
            item == null -> q.insertPreset(idForRecord(), kind, name, key, body)
            else -> q.editPreset(name, key, body, item.id, kind)
        }
    }
}

internal fun WorkspaceController.deletePreset(kind: String): Panel {
    val item = q.preset(id, kind).executeAsOneOrNull() ?: missing()
    return form(request.screen, listOf(Field("confirm", "guestConfirm", "toggle", "false")),
        item.name, listOf(Row("deletePresetHint", warning = true)), action = request.screen) { values ->
        if (values["confirm"] != "true") invalid()
        // The journal stores the rendered note, so removing its source never rewrites history.
        q.deleteJournalPreset(item.id, kind)
    }
}

private val templateGroups = mapOf(
    "templatePlant" to listOf("plant", "id", "ref", "created", "stage", "stageSince", "stageDays", "harvestWeightGrams", "nextReminder", "nextDue"),
    "templateLocation" to listOf("site", "room", "zone", "location"),
    "templateStrain" to listOf("strain", "genetics", "seedType", "triploid", "f1", "thc", "cbd", "yield",
        "parents", "aroma", "effects", "strainNotes", "link"),
    "templateJournal" to listOf("date", "time", "event", "note"),
    "templateLastAction" to listOf("actionDate", "actionType", "actionName", "maintenance", "liters", "fertilizer", "weightGrams"),
)

private val templateHelp = listOf(Row("templateHelp")) + templateGroups.map { (label, keys) ->
    Row(label, detail = keys.joinToString("  ") { "{$it}" })
}

private fun Long.utcDate() = Instant.fromEpochMilliseconds(this).toString().substringBefore('T')

internal fun WorkspaceController.templateValues(
    plant: Plant, includeAction: Boolean, event: String = "", note: String = "",
): Map<String, String?> {
    val site = siteName(plant.siteId)
    val traits = plant.traits
    val last = if (includeAction) {
        db.templateValuesQueries.lastTemplateAction(plant.id, ::localEntry).executeAsOneOrNull()
    } else null
    val action = last?.action
    val care = last?.care
    val watering = care?.kind == "wateringWithFertilizer" || care?.kind == "wateringPlain"
    return mapOf(
        "plant" to (plant.name ?: plant.strain), "id" to plant.id, "ref" to "#" + plant.id.take(8),
        "created" to plant.createdAt.utcDate(), "stage" to (catalog.names[plant.stage] ?: plant.stage),
        "stageSince" to plant.stageStartedAt?.utcDate(),
        "harvestWeightGrams" to records.latestHarvestWeight(plant.id).executeAsOneOrNull(),
        "stageDays" to plant.stageStartedAt?.let { ((now - it).coerceAtLeast(0) / STAGE_DAY_MS).toString() },
        "nextReminder" to plant.nextReminder, "nextDue" to plant.nextDueAt?.utcDate(),
        "site" to site, "room" to plant.room, "zone" to plant.zone,
        "location" to listOfNotNull(site, plant.room, plant.zone).joinToString(" › "),
        "strain" to plant.strain, "genetics" to traits.classification, "seedType" to traits.seedType,
        "triploid" to traits.isTriploid.toString(), "f1" to traits.isF1.toString(),
        "thc" to traits.thc, "cbd" to traits.cbd, "yield" to traits.theoreticalYield,
        "parents" to traits.lineage, "aroma" to traits.aroma, "effects" to traits.reportedEffects,
        "strainNotes" to traits.notes, "link" to traits.sourceUrl,
        "date" to now.utcDate(), "time" to Instant.fromEpochMilliseconds(now).toString().substringAfter('T').take(5),
        "event" to event, "note" to note, "actionDate" to last?.occurredAt?.utcDate(),
        "actionType" to (care?.kind ?: action?.kind), "actionName" to (care?.title ?: action?.name),
        "maintenance" to (if (care?.kind == "maintenance") care.detail else action?.maintenance),
        "liters" to (if (watering) care.detail else action?.liters),
        "fertilizer" to (if (watering) (care.kind == "wateringWithFertilizer").toString() else action?.withFertilizer?.toString()),
        "weightGrams" to action?.weightGrams,
    )
}

private val templateVariable = Regex("""\{([a-zA-Z][a-zA-Z0-9]*)\}""")
private fun String.usesAction() = templateGroups.getValue("templateLastAction").any { "{$it}" in this }

// Expand once, without interpreting braces from plant data. Bound temporary storage even for repeated long fields.
internal fun String.expand(fields: Map<String, String?>): String? {
    val text = StringBuilder()
    var start = 0
    for (match in templateVariable.findAll(this)) {
        val key = match.groupValues[1]
        text.appendRange(this, start, match.range.first)
        text.append(if (key in fields) fields[key].orEmpty() else match.value)
        if (text.length > 4000) return null
        start = match.range.last + 1
    }
    text.appendRange(this, start, length)
    val result = text.toString().trim()
    return if (result.isEmpty()) "" else result.validName(2000)
}

internal fun WorkspaceController.templates(): Panel {
    if (request.screen !in setOf("useTemplate", "templatePreviews")) {
        return presets("templates", "template", "newTemplate", "newTemplate")
    }
    val plant = plants.get(id)
    if (request.screen == "templatePreviews") {
        val templates = q.presets("templates", term, limit, offset).executeAsList()
        val fields = templateValues(plant, templates.any { it.body.usesAction() })
        return paged("templatePreviews", plant.title(), templates.map {
            val text = it.body.expand(fields)
            if (text == null) Row("templateTooLong", it.name, warning = true) else Row(name = it.name, detail = text)
        }, listOf(Row("templatePreviewHint")))
    }
    val templates = presetOptions("templates")
    val previews = if (templates.isEmpty()) emptyList() else listOf(link("templatePreviews", "templatePreviews", id))
    return form("useTemplate", listOf(
        choice("template", "chooseTemplate", templates),
        choice("type", "eventTypes", presetOptions("eventTypes")),
        Field("note", "entryTitle", "notes"),
    ), plant.title(), previews) { values ->
        fun preset(key: String, kind: String) = values[key]?.takeIf { it.isNotEmpty() }?.let {
            q.preset(it, kind).executeAsOneOrNull() ?: missing()
        }
        val template = preset("template", "templates")?.body.orEmpty()
        val event = preset("type", "eventTypes")?.name.orEmpty()
        val note = values.getValue("note")
        if (note.length > 4000) invalid("templateTooLong")
        val body = if (template.isEmpty()) "" else template.expand(templateValues(plant, template.usesAction(), event, note))
            ?: invalid("templateTooLong")
        val text = listOfNotNull(event.takeUnless { "{event}" in template }, body, note.takeUnless { "{note}" in template })
            .filter { it.isNotBlank() }.joinToString("\n")
        if (text.isEmpty()) invalid("invalidName")
        store.addEntry(AddEntry(id, text.validName(2000) ?: invalid("templateTooLong")), null)
    }
}
