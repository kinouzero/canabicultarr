package app.canabicultarr.engine

import app.canabicultarr.db.CurrentPot
import app.canabicultarr.db.PotSources
import app.canabicultarr.db.Pots
import app.canabicultarr.db.RepottingQueries
import app.canabicultarr.db.Substrates
import app.canabicultarr.engine.RecordRequest.AddEntry
import app.canabicultarr.engine.RecordRequest.RecordStage

// Leave room for the seven standard fields in the 24-field workspace contract.
internal const val MAX_SUBSTRATES = 16

internal fun canRepot(stage: String) = stage in setOf("sowing", "cutting", "germination", "growth", "flowering") ||
    stage.startsWith(LOCAL_STAGE_PREFIX)

internal fun WorkspaceController.potCapacity(): Panel {
    val item = records.item(id, ::StockItem).executeAsOneOrNull() ?: missing()
    val settings = q.itemSettings(id).executeAsOneOrNull() ?: missing()
    if (settings.kind != "stockPot") invalid()
    if (item.decimals != 0L) invalid("potWhole")
    return form("potCapacity", listOf(
        Field("liters", "potCapacityLiters", "number", settings.capacity_ml?.decimalAmount().orEmpty(), required = true),
    ), item.name) { values ->
        db.repottingQueries.setCapacity(values.getValue("liters").careUnits(), id)
    }
}

internal fun WorkspaceController.stageSubstrates(): Panel {
    val pot = db.repottingQueries
    val stage = id.substringBefore(':')
    if (stage !in catalog.configurable || !canRepot(stage)) invalid("stageChanged")
    val rows = listOf(Row(label = "substrateDefaultsHint", badge = stage))
    if (request.screen == "stageSubstrates") {
        val items = pot.substrates(stage, term, limit, offset).executeAsList()
        return paged("stageSubstrates", "", items.map {
            Row(name = it.caption(), detail = it.defaultAmount().takeIf(String::isNotEmpty)?.plus(" " + it.unit).orEmpty(),
                screen = "stageSubstrate", id = "$stage:${it.id}")
        }, rows)
    }
    val itemId = id.substringAfter(':', "")
    if (q.itemSettings(itemId).executeAsOneOrNull()?.kind != "stockSoil") invalid()
    val item = records.item(itemId, ::StockItem).executeAsOne()
    val precision = item.decimals.toInt()
    val preset = pot.substrate(stage, itemId).executeAsOneOrNull()
    return form("stageSubstrates", listOf(
        Field("quantity", "substrateQuantity", "number", preset?.formattedStock(precision).orEmpty()),
    ), item.choice().name, rows) { values ->
        val value = values.getValue("quantity")
        if (value.isEmpty()) pot.removeSubstrate(stage, itemId) else {
            if (preset == null && pot.presetCount(stage).executeAsOne() >= MAX_SUBSTRATES) invalid("substrateLimit")
            pot.setSubstrate(stage, itemId, value.stockUnits(precision, wholeDigits = 19))
        }
    }
}

private fun Substrates.defaultAmount() = units?.formattedStock(decimals.toInt()).orEmpty()
private fun Substrates.caption() = "$name · ${balance.formattedStock(decimals.toInt())} $unit"
internal fun RepottingQueries.currentPot(plant: String) = currentPot(listOf(plant))
internal fun CurrentPot.caption() = "$name · ${checkNotNull(capacity_ml).decimalAmount()} L"
private fun CurrentPot.row() = Row("currentPot", name = caption())

private fun WorkspaceController.repotId(plant: Plant): String {
    val stage = records.stagesWithDeadlines(plant.id, 1, 0, ::Stage).executeAsOne()
    val latest = db.repottingQueries.lastEvent(plant.id).executeAsOneOrNull().orEmpty()
    return "${plant.id}:${stage.id}:$latest"
}

internal fun Plant.canManagePot(current: CurrentPot?) =
    canRepot(stage) || (current != null && stage != "planned" && stage != "archived")

// Plant, stage entry, last repot entry, inventory item, stock place and capacity.
internal const val POT_CHANGE_ID_LENGTH = 5 * 36 + 5 + 10

private fun PotSources.selection() = "$id:$place_id:$capacity_ml"

private fun PotSources.row() = Row(
    "serverTakePot", name = name,
    detail = listOfNotNull(
        checkNotNull(capacity_ml).decimalAmount() + " L", place_name.ifEmpty { null }, "×$units",
    ).joinToString(" · "),
    badge = if (place_id == UNASSIGNED_STOCK) "stockUnassigned" else "",
)

private fun previousPotChoice() = choice("previous", "previousPot", listOf(
    Option("return", "returnPot"), Option("discard", "discardPot"),
))

internal fun WorkspaceController.plantPots(): Panel {
    val plant = plants.get(id.substringBefore(':'))
    val query = db.repottingQueries
    val current = query.currentPot(plant.id).executeAsOneOrNull()
    val key = repotId(plant)
    if (request.screen == "plantPots") {
        if (id != plant.id || !plant.canManagePot(current)) invalid()
        val rows = if (!canRepot(plant.stage)) emptyList() else {
            query.potSources("", "", term, limit, offset).executeAsList().map {
                it.row().copy(screen = "changePot", id = "$key:" + it.selection())
            }
        }
        val links = buildList {
            if (request.page == 1 && term.isEmpty() && current != null) {
                add(Row("serverReturnPot", name = current.caption(), screen = "changePot", id = "$key:return"))
            }
            if (request.page == 1 && rows.isEmpty() && canRepot(plant.stage)) {
                add(Row(if (term.isEmpty()) "potSetupHint" else "noMatchingPots"))
            }
        }
        return paged(if (current == null) "serverAssignPot" else "serverPlantPots", plant.title(),
            rows, links, search = canRepot(plant.stage))
    }

    if (!id.startsWith("$key:")) throw LocalFailure(409, "repotChanged")
    if (!plant.canManagePot(current) || request.page != 1 || term.isNotEmpty()) invalid()
    val selection = id.removePrefix("$key:")
    val source = if (selection == "return") {
        if (current == null) invalid()
        null
    } else {
        val parts = selection.split(':')
        if (!canRepot(plant.stage) || parts.size != 3 || parts.any { it.isBlank() }) invalid()
        query.potSources(parts[0], parts[1], "", 1, 0).executeAsOneOrNull()
            ?.takeIf { it.selection() == selection } ?: throw LocalFailure(409, "potStockChanged")
    }
    val rows = listOfNotNull(current?.row(), source?.row(), Row("potOnlyHint", badge = plant.stage))
    val fields = buildList {
        if (source != null && current != null) add(previousPotChoice().copy(required = true))
        add(Field("confirm", "potStockConfirm", "toggle", "false"))
    }
    val action = if (source == null) "serverReturnPot" else "serverChangePot"
    return form(action, fields, plant.title(), rows) { values ->
        if (values["confirm"] != "true") invalid("invalidWorkspace")
        val disposition = when {
            source == null -> "return"
            current == null -> null
            else -> values.getValue("previous")
        }
        val model = source?.let { Pots(it.id, it.name, it.balance, checkNotNull(it.capacity_ml)) }
        postRepot(plant, model, current, disposition, emptyList(), emptyMap(), source?.place_id)
    }
}

internal fun WorkspaceController.repotRows(plant: Plant, guest: Boolean = false): List<Row> = buildList {
    val current = db.repottingQueries.currentPot(plant.id).executeAsOneOrNull()
    if (current != null) add(current.row())
    if (canRepot(plant.stage)) add(link("repot", if (guest) "guestRepot" else "repot", repotId(plant)))
    else if (current != null && (guest || request.screen == "plant")) {
        add(link("returnOnly", if (guest) "guestReturnPot" else "returnPot", repotId(plant)))
    }
}

internal data class GuestRepotStock(val pots: List<Pots>, val substrates: List<Substrates>)

internal fun WorkspaceController.guestRepotStock(plant: Plant, device: String, managed: Set<String>): GuestRepotStock? {
    if (managed.isEmpty() || db.guestHistoryQueries.historySite(device, now).executeAsOneOrNull() != plant.siteId) return null
    val current = db.repottingQueries.currentPot(plant.id).executeAsOneOrNull()
    if (current == null && !canRepot(plant.stage)) return null
    val allowed = db.sharingQueries.sharedItems(device, ::StockItem).executeAsList()
        .filter { it.id in managed && it.supportsStockSync() }.map { it.id }
    // Discarding an old pot changes its assignment without creating a stock movement.
    if (allowed.isEmpty() || (current != null && current.id !in allowed)) return null
    val queries = db.guestRepotQueries
    val pots = queries.guestPots(allowed, ::Pots).executeAsList()
    val substrates = queries.guestSubstrates(plant.stage, allowed, ::Substrates).executeAsList()
    if (current == null && pots.isEmpty() && substrates.isEmpty()) return null
    return GuestRepotStock(pots, substrates)
}

internal fun WorkspaceController.repot(guest: GuestRepotStock? = null): Panel {
    val plant = plants.get(id.substringBefore(':'))
    if (id != repotId(plant)) throw LocalFailure(409, "repotChanged")
    val pot = db.repottingQueries
    val previous = pot.currentPot(plant.id).executeAsOneOrNull()
    if (request.screen == "returnPot") {
        if (previous == null || canRepot(plant.stage)) invalid()
        val fields = if (guest == null) emptyList() else listOf(Field("confirm", "guestConfirm", "toggle", "false"))
        return form("returnOnly", fields, plant.title(), listOf(previous.row()), "returnPot") {
            if (guest != null && it["confirm"] != "true") invalid()
            postRepot(plant, null, previous, "return", emptyList(), emptyMap())
        }
    }
    if (!canRepot(plant.stage)) invalid()
    val pots = guest?.pots ?: pot.pots().executeAsList()
    val substrates = guest?.substrates ?: pot.substrates(plant.stage, "", MAX_SUBSTRATES + 101L, 0).executeAsList()
    val (defaults, extras) = substrates.partition { it.units != null }
    val rows = buildList {
        add(Row(label = "currentStage", badge = plant.stage))
        previous?.let { add(it.row()) }
        if (pots.isEmpty()) add(Row(label = "potSetupHint"))
        if (defaults.isNotEmpty()) add(Row(label = "repotDefaultsHint"))
        if (pots.size > 100 || extras.size > 100) add(Row(label = "careItemLimit"))
    }
    val fields = buildList {
        add(Field("caption", "batchCaption", required = true))
        if (q.origin(plant.id).executeAsOneOrNull()?.mother != 1L) {
            add(choice("stage", "repotStage", catalog.except(plant.stage).filter { canRepot(it.value) }))
        }
        val models = pots.take(100).map {
            Option(it.id, name = "${it.name} · ${it.capacity_ml.decimalAmount()} L · ×${it.balance}")
        }
        val remove = if (previous == null) emptyList() else listOf(Option("remove", "returnOnly"))
        if (models.isNotEmpty() || previous != null) add(choice("pot", "newPot", models + remove))
        if (previous != null) add(previousPotChoice())
        for (item in defaults) {
            add(Field("soil:${item.id}", "substrateQuantity", "number", item.defaultAmount(), subject = item.caption()))
        }
        if (extras.isNotEmpty()) {
            add(choice("soil", "stockSoil", extras.take(100).map { Option(it.id, name = it.caption()) }))
            add(Field("quantity", "substrateQuantity", "number"))
        }
        add(Field("note", "careComment", "notes"))
    }
    return form("repot", fields, plant.title(), rows, "repot") { values ->
        val model = values["pot"].orEmpty()
        val disposition = values["previous"]?.ifEmpty { null }
        if ((previous != null && model.isNotEmpty()) != (disposition != null) ||
            (model == "remove" && disposition != "return")
        ) invalid("repotDisposition")
        val extra = values["soil"].orEmpty()
        if (extra.isEmpty() != values["quantity"].isNullOrEmpty()) invalid("substratePair")
        val used = substrates.mapNotNull { item ->
            val field = if (item.id == extra) "quantity" else "soil:${item.id}"
            val amount = values[field]?.ifEmpty { null } ?: return@mapNotNull null
            item to amount.stockUnits(item.decimals.toInt(), wholeDigits = 19)
        }
        if (model.isEmpty() && used.isEmpty()) invalid("repotEmpty")
        postRepot(plant, pots.find { it.id == model }, previous, disposition, used, values)
    }
}

// The workspace transaction also covers the journal, allocations and optional stage change.
private fun WorkspaceController.postRepot(
    plant: Plant, model: Pots?, previous: CurrentPot?, disposition: String?,
    used: List<Pair<Substrates, Long>>, values: Map<String, String>, source: String? = null,
) {
    val note = buildList {
        values["caption"]?.let { add(it.label()) }
        if (disposition != null) {
            val symbol = if (disposition == "return") "↩" else "✕"
            add("$symbol ${checkNotNull(previous).caption()}")
        }
        if (model != null) add("→ ${model.name} · ${model.capacity_ml.decimalAmount()} L")
        for ((item, units) in used) add("${item.name} · ${units.formattedStock(item.decimals.toInt())} ${item.unit}")
        values["note"]?.takeIf(String::isNotEmpty)?.let { add(it) }
    }.joinToString("\n")
    val event = store.addEntry(AddEntry(plant.id, note), null).data.single()
    val place = when (source) {
        null -> model?.let { StockPlaces(db, it.id, it.balance).unitSource() }
        UNASSIGNED_STOCK -> null
        else -> source
    }
    val issue = model?.let {
        store.move(it.id, it.balance, -1, selected = place ?: UNASSIGNED_STOCK).data.single().id
    }
    val receipt = if (disposition == "return") {
        val old = checkNotNull(previous)
        // The new pot may be another unit of the same model.
        val balance = records.item(old.id, ::StockItem).executeAsOne().balance
        store.move(old.id, balance, 1, selected = old.place_id ?: UNASSIGNED_STOCK).data.single().id
    } else null
    val pot = db.repottingQueries
    pot.addEvent(event.id, plant.id, issue, model?.capacity_ml, place, disposition, receipt)
    for ((item, units) in used) {
        checkCancelled()
        val movement = store.move(item.id, item.balance, -units).data.single()
        pot.useSubstrate(movement.id, event.id)
    }
    values["stage"]?.takeIf(String::isNotEmpty)?.let { store.changeStage(RecordStage(plant.id, it)) }
}
