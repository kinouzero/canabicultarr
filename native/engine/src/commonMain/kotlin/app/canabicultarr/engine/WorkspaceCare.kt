package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.AddEntry

internal val batchCareKinds = setOf("wateringPlain", "wateringWithFertilizer", "maintenance")

internal fun WorkspaceController.batchCare(
    managedItems: Set<String>? = null, usePresets: Boolean = true, attachment: String? = null,
): Panel {
    val ids = request.plantIds
    if (ids.size !in 1..50 || ids.distinct().size != ids.size) invalid("batchChanged")
    val selected = q.carePlants(id, ids).executeAsList()
    if (selected.size != ids.size) throw LocalFailure(409, "batchChanged")
    val kind = request.screen
    val timings = db.wateringQueries.timings(ids).executeAsList()
    val actions = timings.associate { it.id to it.actions(now, catalog.rules[it.stage]) }
    if (selected.any { kind !in actions[it.id].orEmpty() }) invalid("batchCareIneligible")

    val fertilized = kind == "wateringWithFertilizer"
    val defaults = if (!usePresets || kind == "maintenance") WateringDefaults() else {
        db.wateringDefaults(timings, now, catalog.rules, fertilized)
    }
    val preset = defaults.products.filter { managedItems == null || it.item_id in managedItems }.associateBy { it.item_id }
    val available = if (fertilized) q.fertilizers().executeAsList().filter {
        managedItems == null || it.id in managedItems
    } else emptyList()
    val extra = available.filterNot { it.id in preset }
    val rows = buildList {
        add(Row("selectedPlants", ids.size.toString()))
        if (kind == "wateringPlain" && timings.any { it.flushing(now) }) {
            add(Row("wateringFlush", warning = true))
        } else if (kind != "maintenance") {
            val hints = timings.map { it.wateringChoice(actions.getValue(it.id)).hint }.distinct()
            if (hints.size > 1) add(Row("wateringNextMixed"))
            else hints.singleOrNull()?.takeIf { it.isNotEmpty() }?.let { add(Row(it)) }
        }
        if (defaults.mixed) add(Row("wateringMixed", warning = true))
        if (fertilized) {
            if (defaults.stockMissing) add(Row("wateringStockMissing", warning = true))
            add(Row(if (available.isEmpty()) "emptyFertilizers" else "batchDoseHint"))
            if (preset.isNotEmpty()) add(Row("batchDefaultsHint"))
            if (available.size > 100 && preset.size < MAX_STAGE_PRODUCTS) add(Row("careItemLimit"))
        }
        if (kind != "maintenance") add(Row("batchOnlyCare"))
        for (plant in selected) {
            add(Row(name = plant.title + " #" + plant.id.take(8), badge = plant.stage,
                detail = listOfNotNull(plant.room, plant.zone).joinToString(" › ")))
        }
    }
    if (fertilized && available.isEmpty()) return Panel(kind, siteName(), rows)
    val fields = buildList {
        add(Field("caption", "batchCaption", required = true))
        if (kind == "maintenance") {
            val types = presetOptions("careTypes")
            if (types.isNotEmpty()) add(choice("type", "careType", types))
            add(Field("detail", if (types.isEmpty()) "careType" else "careTypeOther", required = types.isEmpty()))
        } else {
            add(Field("detail", "batchVolume", "number", defaults.liters, required = true))
            for (product in preset.values) {
                add(Field("dose:${product.item_id}", "careDose", "number", product.dose_milli.decimalAmount(),
                    subject = "${product.name} · ${product.unit}/L"))
            }
            if (extra.isNotEmpty() && preset.size < MAX_STAGE_PRODUCTS) {
                val options = extra.take(100).map {
                    val balance = it.balance.formattedStock(it.decimals.toInt())
                    Option(it.id, name = "${it.name} · $balance ${it.unit}")
                }
                add(choice("product", "stockFertilizer", options, required = preset.isEmpty()))
                add(Field("dose", "careDose", "number", required = preset.isEmpty()))
            }
        }
        add(Field("note", "batchComment", "notes"))
    }
    return form(kind, fields, siteName(), rows, "careSave") { values ->
        val type = values["type"]?.ifEmpty { null }
        val value = values.getValue("detail")
        if (kind == "maintenance" && (type == null) == value.isEmpty()) invalid("careTypeChoose")
        val detail = when {
            type != null -> q.preset(type, "careTypes").executeAsOne().name
            kind == "maintenance" -> db.careTypesQueries.aliasTarget(value.label(80).lowercase()).executeAsOneOrNull() ?: value
            else -> value
        }
        val supplies = buildList {
            for (item in preset.keys) {
                val dose = values.getValue("dose:$item")
                if (dose.isNotEmpty()) add(LocalSupply(item, dose, perLiter = true))
            }
            val extraId = values["product"].orEmpty()
            val dose = values["dose"].orEmpty()
            if (extraId.isEmpty() != dose.isEmpty()) invalid("wateringProductRequired")
            if (extraId.isNotEmpty()) add(LocalSupply(extraId, dose, perLiter = true))
        }
        if (fertilized && supplies.isEmpty()) invalid("wateringProductRequired")
        val caption = values.getValue("caption").label()
        val note = values.getValue("note")
        for (plant in selected) {
            checkCancelled()
            val care = LocalCare(idForRecord(), kind, caption, detail, supplies = supplies)
            store.addEntry(AddEntry(plant.id, note, care = care), null, actions.getValue(plant.id))
            if (attachment != null) records.linkPlantFile(plant.id, attachment, care.requestId)
        }
    }
}
