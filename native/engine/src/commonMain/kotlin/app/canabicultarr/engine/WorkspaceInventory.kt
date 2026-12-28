package app.canabicultarr.engine

import app.cash.sqldelight.db.QueryResult
import kotlinx.serialization.json.Json

internal val stockKinds = listOf("stockGeneral", "stockSeed", "stockPot", "stockFertilizer", "stockSoil")

internal fun WorkspaceController.inventory(): Panel = when (request.screen) {
    "places", "place", "newPlace" -> presets("places", "place", "newPlace", "newPlace")
    "stockPlaces", "stockMove", "stockAt", "stockTransfers" -> stockPlaces()
    "stock" -> balances()
    "stockLow" -> lowBalances()
    "stockIdentity" -> stockIdentity()
    "stockCount" -> countStock(records.item(id.substringBefore(':'), ::StockItem).executeAsOneOrNull() ?: missing())
    "stockPeriods" -> periodMenu("stockReport", "", "stockReport", "stockDates")
    "stockDates" -> datePicker("stockDatesOpen", "stockReport")
    "stockReport" -> balances(reportPeriod(id.ifEmpty { "all" }))
    "stockWithdrawals" -> withdrawals()
    "item" -> editItem()
    "stockStrains" -> paged("stockStrains", "", q.strainStock(term, limit, offset).executeAsList().map {
        Row(name = it.name, screen = "seedLink", id = it.id, warning = it.balance == 0L,
            badge = if (it.item_name == null) "strainStockMissing" else "",
            detail = it.item_name?.let { name -> "$name · ${it.balance}" }.orEmpty())
    })
    "seedLink" -> seedLink()
    else -> invalid()
}

internal fun WorkspaceController.stockUsage(ids: List<String>, period: ReportPeriod): Map<String, Long> {
    val used = mutableMapOf<String, Long>()
    // Stream only the movements for this page. Never convert exact stock units to floating point.
    if (ids.isNotEmpty()) {
        db.stockReportQueries.usageInPeriod(ids, period.start, period.end).execute { cursor ->
            while (cursor.next().value) {
                checkCancelled()
                val key = checkNotNull(cursor.getString(0))
                val previous = used[key] ?: 0L
                val delta = checkNotNull(cursor.getLong(1))
                if (previous > Long.MAX_VALUE + delta) invalid("invalidQuantity")
                used[key] = previous - delta
            }
            QueryResult.Value(Unit)
        }.value
    }
    return used
}

// Only bar lengths are approximate. Receipts make the opening stock unknown.
internal fun compareStock(quantity: String, balance: Long, withdrawn: Long): StockComparison {
    val scale = maxOf(1L, withdrawn, balance).toDouble()
    return StockComparison(quantity, withdrawn / scale, balance / scale)
}

private fun WorkspaceController.balances(period: ReportPeriod? = null): Panel {
    val items = q.items(term, limit, offset).executeAsList()
    val used = if (period == null) emptyMap() else stockUsage(items.map { it.id }, period)
    return paged(period?.title ?: "inventory", period?.caption.orEmpty(), items.map { item ->
        val low = item.minimum != null && item.balance <= item.minimum
        val quantity = item.balance.formattedStock(item.decimals.toInt()) + " " + item.unit
        val badge = if (low) "lowStock" else item.kind ?: "stockGeneral"
        if (period == null) {
            Row(name = item.name, warning = low, badge = badge, screen = "item", id = item.id,
                label = if (low) item.kind ?: "stockGeneral" else "",
                detail = listOfNotNull(quantity, item.place).joinToString(" · "))
        } else {
            val withdrawn = used[item.id] ?: 0L
            Row(name = listOfNotNull(item.name, item.place).joinToString(" · "), warning = low, badge = badge,
                detail = withdrawn.formattedStock(item.decimals.toInt()) + " " + item.unit,
                stockComparison = compareStock(quantity, item.balance, withdrawn),
                screen = "stockWithdrawals", id = "${period.id}:${item.id}")
        }
    })
}

private fun WorkspaceController.lowBalances(): Panel {
    if (id.isNotEmpty()) invalid()
    val rows = db.stockLedgerQueries.lowItems(term, limit, offset).executeAsList().map {
        fun amount(units: Long) = units.formattedStock(it.decimals.toInt()) + " " + it.unit
        Row(name = it.name, badge = it.kind, screen = "item", id = it.id, warning = true,
            detail = listOfNotNull("${amount(it.balance)} ≤ ${amount(it.minimum)}", it.place).joinToString(" · "))
    }
    return paged("lowStock", "", rows)
}

private fun WorkspaceController.withdrawals(): Panel {
    val period = reportPeriod(id.substringBefore(':'))
    val itemId = id.substringAfter(':', "").ifEmpty { invalid() }
    val item = records.item(itemId, ::StockItem).executeAsOneOrNull() ?: missing()
    val rows = withdrawalRows(period, item, limit, offset).map {
        Row(label = it.reason, name = "${it.quantity} ${item.unit}", detail = it.detail, at = it.at)
    }
    val subject = if (period.caption.isEmpty()) item.name else "${item.name} · ${period.caption}"
    return paged("stockWithdrawals", subject, rows, links = listOf(link("inventory", "item", item.id)), search = false)
}

internal data class Withdrawal(val at: Long, val quantity: String, val reason: String, val detail: String)

internal fun WorkspaceController.withdrawalRows(
    period: ReportPeriod, item: StockItem, count: Long, start: Long,
): List<Withdrawal> {
    val itemId = item.id
    val movements = db.stockReportQueries.withdrawals(itemId, period.start, period.end, count, start).executeAsList()
    val candidates = movements.filter { it.plant_id == null && it.receipt == null && it.repotted == null }
    val reasons = if (candidates.isEmpty()) emptyMap() else
        careReasons(itemId, candidates.map { it.id }.toSet(), candidates.map { it.created_at }.distinct())
    return movements.map { movement ->
        val reason = when {
            movement.plant_id != null -> Row(label = "sowing", detail = "${movement.seed_name} #${movement.plant_id.take(8)}")
            movement.repotted != null -> Row(label = "repot", detail = "${movement.repot_name} #${movement.repotted.take(8)}")
            movement.receipt != null -> Row(label = "stockSharedReason")
            else -> reasons[movement.id] ?: Row(label = "stockUnspecifiedReason")
        }
        if (movement.delta == Long.MIN_VALUE) invalid("invalidQuantity")
        val quantity = (-movement.delta).formattedStock(item.decimals.toInt())
        Withdrawal(movement.created_at, quantity, reason.label, reason.detail)
    }
}

private fun WorkspaceController.careReasons(itemId: String, ids: Set<String>, times: List<Long>): Map<String, Row> {
    val reasons = mutableMapOf<String, Row>()
    // Time only narrows the candidates. Match by ID as several actions may share one timestamp.
    db.stockReportQueries.careAt(times).execute { cursor ->
        while (reasons.size < ids.size && cursor.next().value) {
            checkCancelled()
            val care = Json.decodeFromString<LocalCare>(checkNotNull(cursor.getString(0)))
            val index = care.lines.indexOfFirst { it.itemId == itemId }
            if (index < 0) continue
            val movement = care.movementId(index)
            if (movement !in ids) continue
            val plant = "${cursor.getString(2)} #${checkNotNull(cursor.getString(1)).take(8)}"
            val detail = if (care.kind == "maintenance") care.detail else "${care.detail} L"
            reasons[movement] = Row(label = care.kind, detail = "$plant · $detail")
        }
        QueryResult.Value(Unit)
    }.value
    return reasons
}

private fun WorkspaceController.editItem(): Panel {
    val item = records.item(id, ::StockItem).executeAsOneOrNull() ?: missing()
    val settings = q.itemSettings(id).executeAsOneOrNull()
    val locations = presetOptions("places").toMutableList()
    settings?.location_id?.takeUnless { selected -> locations.any { it.value == selected } }?.let {
        locations.add(Option(it, name = q.preset(it, "places").executeAsOne().name))
    }
    val precision = item.decimals.toInt()
    return form("inventory", listOf(
        choice("kind", "itemType", stockKinds.map { Option(it, it) }, settings?.kind ?: "stockGeneral", true),
        choice("location", "stockPreferred", locations, settings?.location_id),
        Field("minimum", "stockMinimum", "number", settings?.minimum?.formattedStock(precision).orEmpty()),
    ), item.choice().name, buildList {
        add(link("serverEditItem", "stockIdentity", item.identityKey()))
        add(link("serverStockMovements", "stockMovements", item.id))
        if (settings?.kind == "stockPot") {
            add(Row("potCapacity", detail = settings.capacity_ml?.let { "${it.decimalAmount()} L" }.orEmpty(),
                screen = "potCapacity", id = id))
        }
        add(link("stockByLocation", "stockPlaces", id))
        add(Row(label = "stockPreferredHint"))
    }) { values ->
        val kind = values.getValue("kind")
        if (kind != settings?.kind && db.repottingQueries.linked(id).executeAsOne()) invalid("repotLinked")
        if (kind == "stockPot" && precision != 0) invalid("potWhole")
        if (kind == "stockSeed" && precision != 0) invalid("stockWhole")
        if (kind != "stockFertilizer" && db.wateringQueries.linked(id).executeAsOne()) invalid("wateringProductLinked")
        if (kind != "stockSeed" && q.stockStrain(id).executeAsOneOrNull() != null) invalid("stockInUse")
        val minimum = values.getValue("minimum")
        val units = if (minimum.isEmpty() || minimum.matches(Regex("0+([.,]0{1,6})?"))) 0L
            else minimum.stockUnits(precision, wholeDigits = 19)
        q.saveItem(id, kind, values.getValue("location").ifEmpty { null }, units)
    }
}

private fun WorkspaceController.seedLink(): Panel {
    val strain = db.localStrainById(id)
    val existing = q.seedLink(id).executeAsOneOrNull()
    val options = q.seedOptions(id).executeAsList().map { Option(it.id, name = "${it.name} · ${it.balance}") }.toMutableList()
    if (existing != null && options.none { it.value == existing }) {
        val item = records.item(existing, ::StockItem).executeAsOne()
        options.add(Option(existing, name = "${item.name} · ${item.balance}"))
    }
    return form("stockForStrain", listOf(choice("item", "linkedStock", options, existing)),
        strain.name, listOf(Row(label = "linkSeedHint"))) { values ->
        q.unlinkStock(id)
        values.getValue("item").takeIf { it.isNotEmpty() }?.let { q.linkStock(id, it) }
    }
}
