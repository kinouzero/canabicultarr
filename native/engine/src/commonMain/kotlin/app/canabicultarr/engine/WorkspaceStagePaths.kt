package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.RecordStage

internal fun WorkspaceController.availablePaths(plant: Plant): List<Row> {
    val current = Row(label = "currentStage", badge = plant.stage)
    if (plant.stage !in catalog.configurable) return listOf(current)
    val paths = db.stagePathsQueries.paths(plant.stage, "", limit, offset).executeAsList()
    if (paths.isEmpty()) return listOf(current)
    val entry = records.stagesWithDeadlines(plant.id, 1, 0, ::Stage).executeAsOne()
    return paged("stageActions", "", paths.map {
        Row(name = it.name, badge = it.target, screen = "applyStagePath", id = "${plant.id}:${entry.id}:${it.id}")
    }, links = listOf(current), search = false).rows
}

internal fun WorkspaceController.stagePaths(): Panel {
    val paths = db.stagePathsQueries
    if (request.screen == "applyStagePath") {
        val parts = id.split(':')
        if (parts.size != 3) invalid()
        val (plantId, entryId, pathId) = parts
        val plant = plants.get(plantId)
        val current = records.stagesWithDeadlines(plantId, 1, 0, ::Stage).executeAsOneOrNull() ?: missing()
        val path = paths.path(pathId).executeAsOneOrNull() ?: invalid("stagePathChanged")
        if (entryId != current.id || current.stage != path.source) invalid("stagePathChanged")
        if (q.origin(plantId).executeAsOneOrNull()?.mother == 1L) invalid("motherHeld")
        val requireWeight = path.requires_harvest_weight == 1L || needsHarvestWeight(current.stage, path.target)
        val fields = if (requireWeight) listOf(harvestWeightField(required = true)) else emptyList()
        return form("stageActions", fields, plant.title(), listOf(
            Row(label = "currentStage", badge = current.stage),
            Row(label = "stagePathName", name = path.name),
            Row(label = "nextStageTarget", badge = path.target),
        ), "applyStagePath") {
            val change = RecordStage(plantId, path.target, harvestWeightGrams = it["harvestWeightGrams"])
            val result = store.changeStage(change, requireWeight)
            paths.labelEntry(path.name, result.data.single().id)
        }
    }

    if (request.screen == "stagePaths") {
        if (id !in catalog.configurable) invalid()
        val rows = paths.paths(id, term, limit, offset).executeAsList().map {
            Row(name = it.name, detail = it.position.toString(), badge = it.target, screen = "stagePath", id = it.id)
        }
        return paged("stagePaths", "", rows, listOf(link("newStagePath", "newStagePath", id)))
    }

    val path = if (request.screen == "newStagePath") null else
        paths.path(id).executeAsOneOrNull() ?: invalid("stagePathChanged")
    val source = path?.source ?: id
    if (source !in catalog.configurable) invalid()
    val from = Row(label = "currentStage", badge = source)
    if (request.screen == "deleteStagePath") {
        val existing = checkNotNull(path)
        return form("deleteStagePath", emptyList(), existing.name, listOf(
            from, Row(label = "nextStageTarget", badge = existing.target), Row(label = "stagePathDeleteHint"),
        ), "deleteStagePath") { paths.deletePath(existing.id) }
    }
    val rows = buildList {
        add(from)
        if (source == "curing") add(Row(label = "curingWeightHint"))
        if (path != null) add(link("deleteStagePath", "deleteStagePath", path.id))
    }
    return form(request.screen, listOf(
        Field("name", "stagePathName", value = path?.name.orEmpty(), required = true),
        choice("target", "nextStageTarget", catalog.except(source), path?.target, true),
        Field("order", "stagePathOrder", "number", (path?.position ?: 1L).toString(), required = true),
        Field("requiresHarvestWeight", "requiresHarvestWeight", "toggle", (path?.requires_harvest_weight == 1L).toString()),
    ), rows = rows) { values ->
        val name = values.getValue("name").label()
        val target = values.getValue("target")
        val position = values.getValue("order").toLongOrNull()?.takeIf { it in 1..9999 } ?: invalid("stagePathOrderInvalid")
        val key = name.lowercase()
        if (paths.nameTaken(source, key, path?.id.orEmpty()).executeAsOne()) invalid("workspaceDuplicate")
        // A confirmation opened before an edit must never run a different action.
        if (path != null) paths.deletePath(path.id)
        val requireWeight = values.getValue("requiresHarvestWeight") == "true"
        paths.insertPath(idForRecord(), source, target, name, key, position, if (requireWeight) 1 else 0)
    }
}
