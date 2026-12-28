package app.canabicultarr.engine

import app.canabicultarr.db.Stock_upload
import io.ktor.client.request.accept
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.uuid.Uuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class StockLocation(val id: String)

@Serializable
internal class StockUpload(
    @SerialName("request_id") val request: String,
    @SerialName("account_id") val account: String,
    @SerialName("device_id") val device: String,
    val version: Long, val kind: String, val quantity: String,
    val source: StockLocation? = null, val destination: StockLocation? = null,
)

@Serializable
internal class StockReceipt(val id: String, val requestId: String)

internal val transferableUnits = setOf("piece", "g", "kg", "ml", "l", "m")

internal suspend fun ServerSites.stockBalances(access: JournalAccess): StockPage {
    val balances = mutableListOf<StockBalance>()
    val locations = mutableListOf<StockChoice>()
    var page: StockPage
    var number = 1
    do {
        page = catalogPage("offline-stock", number, access.version)
        if (page.balances.size > 100 || page.importLocations.size > 100) throw SyncFailure(502)
        balances.addAll(page.balances)
        locations.addAll(page.importLocations)
        number = nextCatalogPage(number, page.nextPage) ?: break
    } while (true)
    if ((page.canCreateFirstLocation && locations.isNotEmpty()) || locations.distinctBy { it.id }.size != locations.size ||
        locations.any { Uuid.parseOrNull(it.id) == null || it.name.validName(240) != it.name }
    ) throw SyncFailure(502)
    if (access.managedStockIds != null && balances.map { it.itemId }.toSet() != access.managedStockIds.toSet()) {
        throw SyncFailure(409)
    }
    if (balances.distinctBy { it.id }.size != balances.size || balances.any {
        Uuid.parseOrNull(it.id) == null || Uuid.parseOrNull(it.itemId) == null ||
            Uuid.parseOrNull(it.locationId) == null || it.name.validName() == null ||
            it.location.validName(240) == null || it.version !in 1..Int.MAX_VALUE.toLong() ||
            it.units !in 0..MAX_STOCK_UNITS || it.unit !in transferableUnits ||
            it.decimals !in 0..3 || (it.unit == "piece" && it.decimals != 0) || it.units % stockScale(it.decimals) != 0L
    }) throw SyncFailure(502)
    // A concurrent edit between pages must not combine different item revisions in one total.
    val seen = mutableMapOf<String, StockBalance>()
    for (row in balances) {
        val first = seen.getOrPut(row.itemId) { row }
        if (row.version != first.version || row.unit != first.unit || row.decimals != first.decimals ||
            row.name != first.name
        ) throw SyncFailure(409)
    }
    return StockPage(balances, page.truncated, page.ledger, page.ledgerUpload, locations,
        page.locationsTruncated, page.canCreateFirstLocation)
}

private suspend fun PairedCache.sendMovement(row: Stock_upload, access: JournalAccess) {
    val draft = movement(row) ?: throw SyncFailure(422)
    val storage = StockLocation(draft.balance.locationId)
    val payload = StockUpload(
        row.operation_id, access.accountId, access.deviceId, draft.balance.version, draft.kind,
        draft.amount.decimalAmount(), source = storage.takeIf { draft.kind == "issue" },
        destination = storage.takeIf { draft.kind == "receipt" },
    )
    val receipt = server.mobile<StockReceipt>(
        server.client.preparePost("${server.mobileUrl}/offline-stock/${row.item_id}") {
            accept(ContentType.Application.Json)
            contentType(ContentType.Application.Json)
            setBody(server.json.encodeToString(payload))
        }
    )
    if (receipt.requestId != row.operation_id) throw SyncFailure(502)
    val movement = Uuid.parseOrNull(receipt.id) ?: throw SyncFailure(502)
    db.transaction {
        if (sync.movements.acknowledge(movement.toString(), sync.now(), scope, row.operation_id).value == 0L) {
            sync.movements.failed("receiptConflict", null, scope, row.operation_id, row.attempts)
        }
        db.remove(scope, "stock")
    }
}

internal suspend fun PairedCache.syncStock(access: JournalAccess, load: Boolean) {
    val uploads = sync.movements
    if (!access.stockEnabled) return
    val pending = uploads.pending(scope).executeAsList()
    if (!load && pending.isEmpty() && current("stock") == null) return
    fun failed(row: Stock_upload, failure: SyncFailure) {
        val (reason, delay) = sync.failureState(failure, row.attempts, "stockUnavailable")
        val error = if (failure.status == 409) "stockChanged" else reason
        uploads.failed(error, delay, scope, row.operation_id, row.attempts)
    }
    sync.dispatch(uploads.due(scope, sync.now()).executeAsList(), ::failed, access, ::sendMovement)
    refresh("stock", access) {
        val page = server.stockBalances(access)
        publish(server.json.encodeToString(page).encodeToByteArray())
    }
}
