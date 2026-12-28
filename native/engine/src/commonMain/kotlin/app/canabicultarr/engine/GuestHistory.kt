package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.AddEntry
import kotlin.uuid.Uuid

private const val HISTORY_PAGE_SIZE = 50

private fun WorkspaceController.historySite(device: String) =
    db.guestHistoryQueries.historySite(device, now).executeAsOneOrNull()

// sharedPlants returns a positive revision only for a grant on this specific device and plant.
private fun WorkspaceController.historyPlant(device: String, site: String, plant: String) =
    db.sharingQueries.sharedPlants(device, site, plant, 1L, 1L, 0L).executeAsOneOrNull()
        ?.takeIf { it.id == plant && it.revision > 0 }

internal fun WorkspaceController.canReadHistory(device: String, plant: String): Boolean {
    val site = historySite(device) ?: return false
    return historyPlant(device, site, plant) != null
}

// Do not inherit new host variables by default. In particular, keep private strain notes, links,
// manual reminders and the structured details of past actions out of guest previews.
private val previewKeys = setOf(
    "plant", "id", "ref", "created", "stage", "stageSince", "stageDays", "harvestWeightGrams",
    "nextReminder", "nextDue", "site", "room", "zone", "location", "strain", "genetics",
    "seedType", "triploid", "f1", "thc", "cbd", "yield", "parents", "aroma", "effects", "date", "time",
)

private fun WorkspaceController.guestVariables(
    site: String, device: String, plantId: String, event: String = "", note: String = "",
): Map<String, String?> {
    val grant = historyPlant(device, site, plantId) ?: missing()
    val plant = plants.get(plantId).copy(nextReminder = grant.label, nextDueAt = grant.due_at)
    return templateValues(plant, includeAction = false).mapValues { (key, value) -> value.takeIf { key in previewKeys } } +
        mapOf("event" to event, "note" to note)
}

internal fun WorkspaceController.guestTemplateOptions(): List<Option> =
    q.presets("templates", "", 100, 0).executeAsList().map {
        Option(it.id + ":" + digest(it.body).take(24), name = it.name)
    }

internal fun WorkspaceController.guestComment(
    site: String, device: String, plant: String, key: String, event: String, note: String,
): String {
    if (key.isEmpty()) return listOf(event, note).filter(String::isNotBlank).joinToString("\n")
    val template = q.preset(key.substringBefore(':'), "templates").executeAsOneOrNull() ?: missing()
    if (key != template.id + ":" + digest(template.body).take(24)) throw LocalFailure(409, "batchChanged")
    val text = template.body.expand(guestVariables(site, device, plant, event, note)) ?: invalid("templateTooLong")
    return listOfNotNull(event.takeUnless { "{event}" in template.body }, text, note.takeUnless { "{note}" in template.body })
        .filter(String::isNotBlank).joinToString("\n").validName(2000) ?: invalid("templateTooLong")
}

private fun WorkspaceController.guestNote(site: String, device: String, attachment: String?): Panel {
    historyPlant(device, site, id) ?: missing()
    val templates = guestTemplateOptions()
    val events = presetOptions("eventTypes")
    val fields = buildList {
        if (templates.isNotEmpty()) add(choice("template", "chooseTemplate", templates))
        if (events.isNotEmpty()) add(choice("type", "eventTypes", events))
        add(Field("note", "entryTitle", "notes"))
    }
    val previews = if (templates.isEmpty()) emptyList() else listOf(link("templatePreviews", "guestTemplatePreviews", id))
    return form("useTemplate", fields, plants.get(id).title(), previews) { values ->
        val event = events.find { it.value == values["type"] }?.name.orEmpty()
        val comment = guestComment(site, device, id, values["template"].orEmpty(), event, values.getValue("note"))
        val saved = store.addEntry(AddEntry(id, comment), null)
        if (attachment != null) records.linkPlantFile(id, attachment, saved.data.single().id)
    }
}

private fun WorkspaceController.guestPreviews(site: String, device: String): Panel {
    val variables = guestVariables(site, device, id)
    val plant = plants.get(id)
    val templates = q.presets("templates", term, limit, offset).executeAsList()
    return paged("templatePreviews", plant.title(), templates.map {
        val text = it.body.expand(variables)
        if (text == null) Row("templateTooLong", it.name, warning = true) else Row(name = it.name, detail = text)
    }, listOf(Row("templateHelp")))
}

internal fun WorkspaceController.guestHistory(
    site: String, device: String, privileges: Set<GuestPrivilege> = emptySet(), attachment: String? = null,
): RecordResult? {
    val plantTimeline = when (request.screen) {
        "guestJournal", "guestJournalPeriods" -> false
        "guestPlantHistory", "guestPlantHistoryPeriods", "guestTemplatePreviews", "guestUseTemplate" -> true
        else -> return null
    }
    validateRequest()
    if (historySite(device) != site) missing()
    if (request.screen == "guestUseTemplate") {
        if (request.page != 1 || request.search.isNotEmpty()) invalid()
        return result(guestNote(site, device, attachment))
    }
    if (request.save || request.page > 10000) invalid()
    if (request.screen == "guestTemplatePreviews") return result(guestPreviews(site, device))
    val scope = if (plantTimeline) id.substringBefore(':') else ""
    val subject = if (plantTimeline) {
        if (Uuid.parseOrNull(scope)?.toString() != scope) invalid()
        val plant = historyPlant(device, site, scope) ?: missing()
        (plant.name ?: plant.strain) + " #" + scope.take(8)
    } else siteName(site)
    if (request.screen.endsWith("Periods")) return RecordResult(200, panel = historyPeriods(subject))
    val period = historyPeriod(scope)
    val start = (request.page - 1L) * HISTORY_PAGE_SIZE
    val count = HISTORY_PAGE_SIZE + 1L
    val queries = db.guestHistoryQueries
    val panel = if (!plantTimeline) {
        val rows = queries.guestSiteNotes(site, period.start, period.end, term, count, start).executeAsList().map {
            Row(name = it.title, detail = it.body, at = it.occurred_at)
        }
        Panel(if (id == scope) "serverJournal" else period.title, subject, rows, searchable = true)
    } else {
        val editable = GuestPrivilege.CORRECTIONS in privileges
        val rows = queries.guestPlantEvents(scope, period.start, period.end, term, count, start).executeAsList().map {
            Row(if (it.stage.isEmpty()) "noteBody" else "stageSince", detail = it.caption,
                at = it.occurred_at, badge = it.stage,
                screen = if (editable && it.event_id.isNotEmpty()) "guestEntryReview" else "",
                id = if (editable) it.event_id else "")
        }
        val stages = rows.take(HISTORY_PAGE_SIZE).mapTo(mutableSetOf()) { it.badge }
        Panel(if (id == scope) "plantHistory" else period.title, subject, rows, searchable = true,
            stageNames = catalog.names.filterKeys { it in stages }, stageIcons = catalog.icons.filterKeys { it in stages })
    }
    checkCancelled()
    return RecordResult(200, hasNext = panel.rows.size > HISTORY_PAGE_SIZE,
        panel = panel.copy(rows = panel.rows.take(HISTORY_PAGE_SIZE)))
}
