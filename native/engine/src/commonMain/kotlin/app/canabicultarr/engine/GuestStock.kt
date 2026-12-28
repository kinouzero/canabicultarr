package app.canabicultarr.engine

import kotlin.uuid.Uuid

private val guestStockScreens = mapOf(
    "stockPlaces" to "guestStockPlaces", "stockMove" to "guestStockMove",
    "stockAt" to "guestStockAt", "stockTransfers" to "guestStockTransfers", "newPlace" to "guestNewPlace",
    "stockCount" to "guestStockCount", "stockMovements" to "guestStockMovements",
)

/** Recheck the device's live management grant even on a form opened before a revocation. */
internal fun WorkspaceController.guestStock(device: String, canEdit: Boolean = false): RecordResult? {
    val list = request.screen == "guestStock"
    val local = if (list) "" else guestStockScreens.entries.firstOrNull { it.value == request.screen }?.key ?: return null
    validateRequest()
    val grants = db.sharingQueries
    val managed = grants.managedItems(device).executeAsList().toSet()
    if (managed.isEmpty()) missing()
    if (list) {
        if (id.isNotEmpty() || request.save) invalid()
        // The host caps the entire share at 100 articles.
        val items = grants.sharedItems(device, ::StockItem).executeAsList().filter {
            it.id in managed && it.supportsStockSync() && (term in it.name.lowercase() || term in it.id)
        }
        val batch = items.drop(minOf(offset, items.size.toLong()).toInt()).take(limit.toInt())
        val kinds = if (batch.isEmpty()) emptyMap() else db.stockLedgerQueries.categories(batch.map { it.id })
            .executeAsList().associate { it.item_id to it.kind }
        val rows = batch.map {
            Row(name = it.choice().name, screen = "guestStockPlaces", id = it.id,
                badge = kinds[it.id]?.takeIf { kind -> kind in stockKinds } ?: "stockGeneral")
        }
        return result(paged("storagePlaces", "", rows))
    }

    val itemId = id.substringBefore(':')
    if (itemId !in managed) missing()
    val item = records.item(itemId, ::StockItem).executeAsOneOrNull()?.takeIf { it.supportsStockSync() } ?: missing()
    if (local == "stockCount") return result(countStock(item, shared = true))
    val editor = local == "stockMove" || local == "stockAt" || local == "newPlace"
    if (!editor && request.save) invalid()
    if (editor && (request.page != 1 || request.search.isNotEmpty())) invalid()
    if (local == "stockTransfers" && request.search.isNotEmpty()) invalid()
    val place = when {
        ':' !in id && local != "stockAt" -> null
        local == "stockMove" || local == "stockAt" -> {
            val key = id.substringAfter(':', "")
            when {
                key == "unassigned" -> UNASSIGNED_STOCK
                Uuid.parseOrNull(key)?.toString() == key -> key
                else -> invalid()
            }
        }
        else -> invalid()
    }
    if (local == "stockAt" && request.save && request.values["kind"]?.trim() == "receipt") {
        val precision = item.decimals.toInt()
        val receipt = request.values["quantity"]?.stockUnits(precision, wholeDigits = 19) ?: invalid("invalidQuantity")
        if (receipt > MAX_STOCK_UNITS / stockScale(precision) - item.balance) invalid("invalidQuantity")
    }
    val localId = if (local == "newPlace") "" else if (place == null) itemId else "$itemId:$place"
    val scoped = request.copy(screen = local, id = localId)
    val result = WorkspaceController(db, scoped, now, plants, store, checkCancelled).execute()
    val panel = result.panel ?: return result
    val tools = if (canEdit && local == "stockPlaces") listOf(link("serverEditItem", "guestItem", itemId)) else emptyList()
    val rows = panel.rows.map { row ->
        if (row.screen.isEmpty()) return@map row
        // The standalone @base marker is valid as a choice, not as a guest route segment.
        val target = when {
            row.screen == "newPlace" -> itemId
            row.id == "$itemId:$UNASSIGNED_STOCK" -> "$itemId:unassigned"
            else -> row.id
        }
        row.copy(screen = guestStockScreens[row.screen] ?: invalid(), id = target)
    }
    return RecordResult(200, hasNext = result.hasNext,
        panel = Panel(panel.title, panel.subject, tools + rows, panel.fields, panel.action, panel.searchable))
}
