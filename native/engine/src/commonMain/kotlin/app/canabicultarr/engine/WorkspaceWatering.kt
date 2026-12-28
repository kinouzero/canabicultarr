package app.canabicultarr.engine

import app.canabicultarr.db.Fertilizer_period
import app.canabicultarr.db.Products
import app.canabicultarr.db.Stage_rule
import app.canabicultarr.db.Timings
import app.canabicultarr.db.ProfileDatabase

internal val wateringModes = listOf(
    Option("alternate", "wateringAlternate"), Option("water", "wateringPlain"), Option("fertilizer", "wateringWithFertilizer"),
)

internal fun WorkspaceController.wateringSettings(): Panel {
    val settings = db.wateringQueries
    val current = settings.mode().executeAsOne()
    return form("wateringSettings", listOf(choice("mode", "wateringMode", wateringModes, current, true)),
        rows = listOf(Row("wateringModeHelp"))) { values ->
        settings.saveMode(values.getValue("mode"))
    }
}

internal data class WateringChoice(val preferred: String = "", val hint: String = "")

internal fun Timings.wateringChoice(actions: List<String>): WateringChoice = when {
    "wateringPlain" !in actions -> WateringChoice()
    "wateringWithFertilizer" !in actions || watering_mode == "water" -> WateringChoice("wateringPlain")
    watering_mode == "fertilizer" -> WateringChoice("wateringWithFertilizer")
    last_watering == "wateringPlain" -> WateringChoice("wateringWithFertilizer", "wateringNextFertilizer")
    last_watering == "wateringWithFertilizer" -> WateringChoice("wateringPlain", "wateringNextPlain")
    else -> WateringChoice()
}

internal const val MAX_STAGE_PRODUCTS = 20

internal fun canConfigureWatering(stage: String) = stage != "planned" && stage != "archived"

internal data class WateringDefaults(
    val liters: String = "",
    val products: List<Products> = emptyList(),
    val stockMissing: Boolean = false,
    val mixed: Boolean = false,
)

// A batch can include plants at the same stage but at different points in that stage.
internal fun ProfileDatabase.wateringDefaults(
    plants: List<Timings>, now: Long, rules: Map<String, Stage_rule>, withProducts: Boolean,
): WateringDefaults {
    val stages = plants.map { it.stage }.toSet()
    val volumes = stages.map { rules[it]?.water_ml }.distinct()
    val volume = volumes.singleOrNull()?.decimalAmount().orEmpty()
    if (!withProducts) return WateringDefaults(volume, mixed = volumes.size > 1)
    val products = wateringQueries.products(stages).executeAsList().groupBy { it.stage }
    val periods = wateringQueries.periods(stages).executeAsList().groupBy { it.stage }
    val doses = plants.map { plant ->
        plant.activeProducts(now, products[plant.stage].orEmpty(), periods[plant.stage].orEmpty())
    }
    val common = doses.first().values.filter { line ->
        doses.all { it[line.item_id]?.dose_milli == line.dose_milli }
    }
    return WateringDefaults(
        volume, common.filter { it.balance > 0 }, common.any { it.balance == 0L },
        volumes.size > 1 || doses.any { it.size != common.size },
    )
}

internal fun ProfileDatabase.journalOptions(plant: String, result: RecordResult, now: Long): RecordResult {
    val timing = wateringQueries.timings(listOf(plant)).executeAsOneOrNull() ?: return result
    val rule = workspaceQueries.rule(timing.stage).executeAsOneOrNull()
    val actions = timing.actions(now, rule)
    val next = timing.wateringChoice(actions)
    val defaults = if ("wateringPlain" in actions) {
        wateringDefaults(listOf(timing), now, listOfNotNull(rule).associateBy { it.stage }, "wateringWithFertilizer" in actions)
    } else WateringDefaults()
    val items = recordsQueries.availableItems(::StockItem).executeAsList()
    // Pin configured products even when the ordinary stock picker hits its page limit.
    val choices = (defaults.products.map { it.choice() } + items.map { it.choice() }).distinctBy { it.id }
    return result.copy(
        careActions = actions, careItems = choices.take(100), moreCareItems = choices.size > 100,
        waterLiters = defaults.liters, wateringPreferred = next.preferred, wateringHint = next.hint,
        wateringProducts = defaults.products.map { LocalSupply(it.item_id, it.dose_milli.decimalAmount(), true) },
        wateringWarning = when {
            "wateringPlain" in actions && timing.flushing(now) -> "wateringFlush"
            defaults.stockMissing -> "wateringStockMissing"
            else -> ""
        },
    )
}

internal fun Products.choice() = StockChoice(item_id,
    "$name · ${balance.formattedStock(decimals.toInt())} $unit · #" + item_id.take(8))

internal fun WorkspaceController.wateringProducts(): Panel {
    val scope = id.substringBefore(':')
    val stage = scope.substringBefore('~')
    if (stage !in catalog.configurable || !canConfigureWatering(stage)) invalid("stageChanged")
    val products = db.wateringQueries
    val periods = products.periods(listOf(stage)).executeAsList()
    val period = if (scope == stage) null else periods.singleOrNull { it.id == scope.substringAfter('~') }
        ?: invalid("fertilizerPeriodChanged")
    val all = products.products(listOf(stage)).executeAsList()
    val current = all.filter { it.period_id == period?.id }
    val source = Row(label = stage, name = period?.name.orEmpty())
    val links = buildList {
        add(source)
        if ("wateringPlain" !in catalog.care(stage)) add(Row(label = "wateringDefaultsPaused"))
        if (current.size < MAX_STAGE_PRODUCTS) add(link("newWateringProduct", "newWateringProduct", scope))
        else add(Row(label = "careSupplyLimit"))
        current.forEach { line ->
            add(Row(name = line.choice().name, detail = "${line.dose_milli.decimalAmount()} ${line.unit}/L",
                screen = "wateringProduct", id = "$scope:${line.item_id}", warning = line.balance == 0L))
        }
    }
    when (request.screen) {
        "wateringProducts" -> {
            if (id != stage) invalid()
            return Panel("wateringProducts", rows = links + periodLinks(stage, periods))
        }
        "newFertilizerPeriod" -> {
            if (id != stage || periods.size >= MAX_PERIODS) invalid("fertilizerPeriodLimit")
            return periodForm(stage, null, listOf(source))
        }
        "fertilizerPeriod" -> return periodForm(stage, period ?: invalid(), links)
    }
    val periodId = period?.id.orEmpty()
    if (request.screen == "wateringProduct") {
        val item = id.substringAfter(':')
        val line = current.singleOrNull { it.item_id == item } ?: invalid("wateringProductChanged")
        return form("wateringProduct", listOf(
            Field("dose", "careDose", "number", line.dose_milli.decimalAmount(), subject = "${line.unit}/L"),
            Field("remove", "removeWateringProduct", "toggle", "false"),
        ), line.choice().name, listOf(source)) { values ->
            if (values["remove"] == "true") products.remove(stage, item, periodId)
            else products.editDose(values.getValue("dose").careUnits(), stage, item, periodId)
        }
    }
    if (current.size >= MAX_STAGE_PRODUCTS) invalid("careSupplyLimit")
    val usedItems = all.map { it.item_id }.toSet()
    val restrict = if (usedItems.size >= MAX_STAGE_PRODUCTS) 1L else 0L
    if (request.screen == "findWateringProduct") {
        val rows = products.available(term, stage, periodId, restrict, limit, offset).executeAsList().map {
            Row(name = it.name, detail = it.balance.formattedStock(it.decimals.toInt()) + " " + it.unit,
                screen = "newWateringProduct", id = "$scope:${it.id}")
        }
        return paged("newWateringProduct", "", rows, listOf(source))
    }
    val picked = id.substringAfter(':', "")
    val options = products.available("", stage, periodId, restrict, 101, 0).executeAsList()
    if (options.isEmpty() && picked.isEmpty()) return Panel("newWateringProduct", rows = listOf(source, Row("noStageFertilizer")))
    val choices = if (picked.isEmpty()) options.take(100).map {
        Option(it.id, name = "${it.name} · ${it.unit} · #" + it.id.take(8))
    } else {
        val item = records.item(picked, ::StockItem).executeAsOneOrNull()
        if (item == null || q.itemSettings(picked).executeAsOneOrNull()?.kind != "stockFertilizer" ||
            current.any { it.item_id == picked } || (restrict == 1L && picked !in usedItems)) invalid("wateringProductChanged")
        listOf(Option(picked, name = item.choice().name))
    }
    val rows = buildList {
        add(source)
        if (options.size > 100 && picked.isEmpty()) add(link("findWateringProduct", "findWateringProduct", scope))
    }
    return form("newWateringProduct", listOf(
        choice("product", "stockFertilizer", choices, picked, true),
        Field("dose", "careDose", "number", required = true),
    ), rows = rows) { values ->
        products.add(stage, values.getValue("product"), values.getValue("dose").careUnits(), period?.id)
    }
}
