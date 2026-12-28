package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement

internal fun StockItem.supportsStockSync() = unit in transferableUnits && decimals in 0..3 &&
    (unit != "piece" || decimals == 0L) && balance <= MAX_STOCK_UNITS / stockScale(decimals.toInt())

// SharedSite holds the host transaction from authentication through receipt creation.
internal class SharedStock(private val db: ProfileDatabase) {
    private val grants = db.sharingQueries
    private val records = db.recordsQueries

    private fun balances(device: String, site: RemoteSite, item: String) =
        grants.managedBalances(device, item).executeAsList().mapNotNull { row ->
            val local = StockItem(row.id, row.name, row.unit, row.decimals, row.balance, row.created_at)
            if (!local.supportsStockSync()) return@mapNotNull null
            val decimals = local.decimals.toInt()
            StockBalance(local.id, local.id, site.id, local.name, site.name, row.revision, local.unit,
                local.balance * stockScale(decimals), decimals)
        }

    private fun balance(device: String, site: RemoteSite, item: String): StockBalance {
        if (Uuid.parseOrNull(item)?.toString() != item) invalid()
        return balances(device, site, item).singleOrNull() ?: missing()
    }

    fun list(device: String, site: RemoteSite) =
        reply(StockPage(balances(device, site, ""), truncated = false, ledger = true, ledgerUpload = true))

    fun move(device: String, site: RemoteSite, item: String, body: JsonObject, now: Long): SharingReply {
        val change = Json.decodeFromJsonElement<StockUpload>(body)
        if (change.device != device || change.account != site.id) return SharingReply(403)
        if (Uuid.parseOrNull(change.request)?.toString() != change.request) invalid()
        val target = balance(device, site, item)
        val amount = change.quantity.stockUnits()
        val scale = stockScale(target.decimals)
        if (amount % scale != 0L) invalid("invalidQuantity")
        val delta = when {
            change.kind == "issue" && change.source?.id == site.id && change.destination == null -> -amount / scale
            change.kind == "receipt" && change.destination?.id == site.id && change.source == null -> amount / scale
            else -> invalid()
        }
        // An earlier attempt may have committed even if the phone never saw its response.
        val previous = grants.stockReceipt(device, change.request).executeAsOneOrNull()
        if (previous != null) {
            if (previous.item_id != item || previous.delta != delta || previous.item_version != change.version) {
                return SharingReply(409)
            }
            return reply(StockReceipt(previous.id, change.request))
        }
        if (target.version != change.version) return SharingReply(409)
        target.validate(change.kind, amount)
        val id = Uuid.random().toString()
        db.postStock(Movement(id, item, delta, now), target.units / scale)
        grants.saveStockReceipt(device, change.request, id, change.version)
        return reply(StockReceipt(id, change.request), 201)
    }

    fun history(device: String, site: RemoteSite, item: String, revision: Long): SharingReply {
        val target = balance(device, site, item)
        if (target.version != revision) return SharingReply(409)
        val scale = stockScale(target.decimals)
        val history = records.movementHistory(item, ::Movement).executeAsList()
        if (history.size > MAX_LINES) invalid("stockTransferUnavailable")
        var units = 0L
        val lines = history.map { movement ->
            if (movement.delta !in -(units / scale)..((MAX_STOCK_UNITS - units) / scale)) invalid("stockTransferUnavailable")
            units += movement.delta * scale
            StockLine(movement.delta * scale, movement.createdAt, digest("$item/${movement.id}"))
        }
        if (units != target.units) invalid("stockTransferUnavailable")
        return reply(StockLedger(item, revision, units, lines, MAX_LINES - lines.size))
    }

    fun append(device: String, site: RemoteSite, item: String, body: JsonObject, version: String): SharingReply {
        val batch = Json.decodeFromJsonElement<StockBatch>(body)
        if (batch.device != device || batch.account != site.id) return SharingReply(403)
        val target = balance(device, site, item)
        if (batch.version != version || target.version != batch.itemVersion) return SharingReply(409)
        val lines = batch.movements
        if (lines.isEmpty() || target.version - 1 + lines.size > MAX_LINES) invalid()
        val scale = stockScale(target.decimals)
        var units = target.units
        for (line in lines) {
            if (Uuid.parseOrNull(line.id)?.toString() != line.id || line.time !in 1..253402300799999L ||
                line.delta == 0L || line.delta % scale != 0L || line.delta !in -units..(MAX_STOCK_UNITS - units)
            ) invalid()
            if (grants.hasMovement(line.id).executeAsOne()) throw LocalFailure(409, "stockTransferChanged")
            db.postStock(Movement(line.id, item, line.delta / scale, line.time), units / scale)
            units += line.delta
        }
        return reply(StockResult(item, target.version + lines.size, units), 201)
    }

    private companion object {
        const val MAX_LINES = 500
    }
}
