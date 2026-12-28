package app.canabicultarr.engine

import kotlinx.serialization.json.Json

private fun StockItem.amount(units: Long) = units.formattedStock(decimals.toInt()) + " " + unit

internal fun StockItem.identityKey() = "$id:" + digest(Json.encodeToString(this)).take(24)

internal fun WorkspaceController.stockIdentity(): Panel {
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    val item = records.item(id.substringBefore(':'), ::StockItem).executeAsOneOrNull() ?: missing()
    if (id != item.identityKey()) throw LocalFailure(409, "stockChanged")
    val ledger = db.stockLedgerQueries
    val locked = item.balance != 0L || ledger.unitLocked(item.id).executeAsOne()
    val kind = q.itemSettings(item.id).executeAsOneOrNull()?.kind
    val fields = buildList {
        add(Field("name", "itemName", value = item.name, required = true))
        if (!locked) {
            add(Field("unit", "unit", value = item.unit, required = true))
            val precision = if (kind == "stockSeed" || kind == "stockPot") 0 else 6
            add(choice("decimals", "decimalPlaces", (0..precision).map {
                Option(it.toString(), name = it.toString())
            }, item.decimals.toString(), true))
        }
    }
    val rows = if (!locked) emptyList() else listOf(
        Row(label = "unit", detail = item.unit), Row(label = "decimalPlaces", detail = item.decimals.toString()),
    )
    return form("serverEditItem", fields, item.choice().name, rows) { values ->
        val name = values.getValue("name").label()
        val unit = values["unit"]?.label(24) ?: item.unit
        val decimals = values["decimals"]?.toLong() ?: item.decimals
        if (unit == "piece" && decimals != 0L && !locked) invalid("stockImportPrecision")
        ledger.identify(name, unit, decimals, item.id)
    }
}

// Keep this projection safe for managed shares. Private reasons are available only in the host's withdrawal report.
internal fun WorkspaceController.stockMovements(item: StockItem): Panel {
    if (request.search.isNotEmpty()) invalid()
    val ledger = db.stockLedgerQueries
    var after = item.balance
    if (offset > 0) after -= ledger.recentChanges(item.id, offset).executeAsOne()
    val rows = ledger.entries(item.id, limit, offset).executeAsList().map {
        if (it.delta > after || it.delta < after - Long.MAX_VALUE) invalid("invalidQuantity")
        val before = after - it.delta
        val row = Row(label = if (it.delta < 0) "stockOut" else "stockIn",
            name = item.amount(kotlin.math.abs(it.delta)), at = it.created_at,
            detail = "${item.amount(before)} → ${item.amount(after)}")
        after = before
        row
    }
    return paged("serverStockMovements", item.choice().name, rows, search = false)
}

internal fun WorkspaceController.stockCountLink(item: StockItem, location: String, current: Long): Row {
    val place = location.takeUnless { it == UNASSIGNED_STOCK }
    val name = place?.let { q.preset(it, "places").executeAsOneOrNull()?.name ?: missing() }
    val version = db.stockLedgerQueries.countRevision(item.id).executeAsOne()
    val token = digest("${item.identityKey()}:$location:$current:${version.movements}:${version.relocation}").take(24)
    return Row("serverCountStock", name.orEmpty(), item.amount(current),
        badge = if (place == null) "stockUnassigned" else "", screen = "stockCount",
        id = "${item.id}:${place ?: "unassigned"}:$token")
}

internal fun WorkspaceController.countStock(item: StockItem, shared: Boolean = false): Panel {
    if (request.page != 1 || request.search.isNotEmpty()) invalid()
    val parts = id.split(':')
    if (parts.size != 3 || parts.first() != item.id) invalid()
    val selected = if (parts[1] == "unassigned") UNASSIGNED_STOCK else parts[1]
    val current = StockPlaces(db, item.id, item.balance).available(selected.takeUnless { it == UNASSIGNED_STOCK })
    val link = stockCountLink(item, selected, current)
    if (id != link.id) throw LocalFailure(409, "stockChanged")
    val precision = item.decimals.toInt()
    val fields = listOf(Field("quantity", "quantity", "number", current.formattedStock(precision), required = true))
    val rows = listOf(link.copy(label = "stockLocation", screen = "", id = ""), Row("serverStockCountHelp"))
    return form("serverCountStock", fields, item.choice().name, rows, "serverCountStock") { values ->
        val value = values.getValue("quantity").replace(',', '.')
        val zero = value.matches(Regex("0{1,19}([.]0{1,6})?")) && value.substringAfter('.', "").length <= precision
        val counted = if (zero) 0L else value.stockUnits(precision, wholeDigits = 19)
        val delta = counted - current
        if (shared && delta > MAX_STOCK_UNITS / stockScale(precision) - item.balance) invalid("invalidQuantity")
        if (delta != 0L) store.move(item.id, item.balance, delta, selected = selected)
    }
}
