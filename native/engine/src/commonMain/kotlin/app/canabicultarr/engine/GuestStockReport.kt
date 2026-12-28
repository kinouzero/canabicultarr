package app.canabicultarr.engine

// A movement can include details about plants at other sites. Only return totals for managed items.
internal fun WorkspaceController.guestStockReport(device: String): RecordResult? {
    if (request.screen !in setOf("guestStockReport", "guestStockDates", "guestStockPeriods")) return null
    validateRequest()
    if (request.save) invalid()
    val grants = db.sharingQueries
    val managed = grants.managedItems(device).executeAsList().toSet()
    if (managed.isEmpty()) missing()
    if (request.screen == "guestStockReport") {
        val period = reportPeriod(id)
        val items = grants.sharedItems(device, ::StockItem).executeAsList().filter {
            it.id in managed && it.supportsStockSync() && (term in it.name.lowercase() || term in it.id)
        }.drop(minOf(offset, 100L).toInt()).take(limit.toInt())
        val used = stockUsage(items.map { it.id }, period)
        return result(paged(period.title, period.caption, items.map { item ->
            val withdrawn = used[item.id] ?: 0L
            fun amount(units: Long) = units.formattedStock(item.decimals.toInt()) + " " + item.unit
            Row(name = item.name, detail = amount(withdrawn), screen = "guestStockPlaces", id = item.id,
                stockComparison = compareStock(amount(item.balance), item.balance, withdrawn))
        }))
    }
    if (id.isNotEmpty() || request.page != 1) invalid()
    return result(if (request.screen == "guestStockDates") datePicker("stockDatesOpen", "guestStockReport")
        else periodMenu("stockReport", "", "guestStockReport", "guestStockDates"))
}
