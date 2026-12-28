package app.canabicultarr.engine

import app.canabicultarr.db.Workspace_preset

private data class DefinitionEditor(val edit: String, val add: String, val remove: String)
private val definitions = mapOf(
    "templates" to DefinitionEditor("template", "newTemplate", "deleteTemplate"),
    "careTypes" to DefinitionEditor("careType", "newCareType", "retireCareType"),
    "eventTypes" to DefinitionEditor("eventType", "newEventType", "deleteEventType"),
    "measureTypes" to DefinitionEditor("measureType", "newMeasureType", "deleteMeasureType"),
)

private fun definitionScreen(local: String) = "guestOwn" + local.replaceFirstChar { it.uppercaseChar() }
private val actions = definitions.flatMap { (category, editor) ->
    listOf(editor.edit, editor.add, editor.remove).map { definitionScreen(it) to (category to it) }
}.toMap()

// A local edit returns control to the owner even when it preserves the preset ID.
private fun Workspace_preset.signature() = digest("$id\u0000$kind\u0000$name\u0000$body").take(32)

internal fun WorkspaceController.guestDefinitions(kind: String, site: String, author: String?): Panel {
    val editor = definitions.getValue(kind)
    val presets = q.presets(kind, term, limit, offset).executeAsList()
    val ownership = if (author == null || presets.isEmpty()) emptyMap()
        else db.guestPermissionsQueries.owned(author, presets.map { it.id }).executeAsList().associate { it.preset_id to it.signature }
    val links = if (author == null) emptyList() else listOf(
        link(if (kind == "templates") "newTemplate" else "newType", definitionScreen(editor.add)),
        Row("guestPresetHint"),
    )
    return paged(kind, site, presets.map {
        val row = when (kind) {
            "templates" -> Row(name = it.name, screen = "guestTemplate", id = it.id)
            "measureTypes" -> measurementTypeRow(it.name, it.body)
            else -> Row(name = it.name)
        }
        val signature = ownership[it.id]
        if (signature == null || signature != it.signature()) row
        else row.copy(screen = definitionScreen(editor.edit), id = "${it.id}:$signature")
    }, links)
}

/** A host authorizes contributions, never general catalog administration. */
internal fun WorkspaceController.guestPresetEditor(device: String): RecordResult? {
    val (kind, local) = actions[request.screen] ?: return null
    val editor = definitions.getValue(kind)
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    val grants = db.guestPermissionsQueries
    val key = id.substringBefore(':')
    val creation = local == editor.add
    if (creation) {
        if (id.isNotEmpty()) invalid()
        if (grants.countOwned(device).executeAsOne() >= 100) invalid("guestPresetLimit")
    } else {
        val definition = q.preset(key, kind).executeAsOneOrNull() ?: missing()
        val signature = grants.owned(device, listOf(key)).executeAsOneOrNull()?.signature ?: missing()
        if (id != "$key:$signature" || signature != definition.signature()) throw LocalFailure(409, "batchChanged")
        if (kind == "measureTypes" && db.measurementTypesQueries.inUse(key).executeAsOne()) invalid("measurementInUse")
        if (kind == "careTypes" && db.careTypesQueries.aliases(key, 1).executeAsOneOrNull() != null) missing()
    }
    // A guest may not clear or redirect an existing host alias by creating a new name.
    val name = request.values["name"]?.label()?.lowercase()
    if (name != null && kind == "careTypes" && q.otherPreset("careAlias", name, "").executeAsOne()) invalid("careTypeMerged")
    val scoped = request.copy(screen = local, id = key)
    val output = WorkspaceController(db, scoped, now, plants, store, checkCancelled).execute()
    val panel = output.panel
    if (panel == null) {
        if (local != editor.remove) {
            val current = grants.byName(kind, name ?: invalid()).executeAsOne()
            grants.author(current.id, device, current.signature())
        }
        return output
    }
    val rows = panel.rows.mapNotNull {
        when (it.screen) {
            "" -> it
            editor.remove -> it.copy(screen = definitionScreen(editor.remove), id = id)
            else -> null
        }
    }
    return output.copy(panel = panel.copy(rows = rows + Row("guestPresetHint")))
}
