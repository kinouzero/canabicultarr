package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.request.accept
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
class StockTransfer(
    val kind: String, val id: String, val version: Long, val incoming: Int, val duplicates: Int, val conflict: Boolean,
    val createItem: Boolean, val projection: String?, val proof: String?, val completed: Boolean,
    val locationId: String? = null, val locationName: String? = null,
)

@Serializable
internal data class StockLine(val delta: Long, val time: Long, val origin: String? = null)

@Serializable
internal data class StockLedger(
    val balanceId: String, val version: Long, val units: Long, val movements: List<StockLine>, val remaining: Int? = null,
)

@Serializable
internal data class LocalChange(val id: String, val delta: Long, val time: Long)

@Serializable
internal class StockBatch(
    @SerialName("account_id") val account: String,
    @SerialName("device_id") val device: String,
    val version: String,
    @SerialName("item_version") val itemVersion: Long,
    val movements: List<LocalChange>,
)

@Serializable
internal class StockResult(
    val balanceId: String, val version: Long, val units: Long, val itemId: String? = null, val locationId: String? = null,
)

@Serializable
private class StockAvailability(val available: Boolean)

@Serializable
private class NewStockBatch(
    @SerialName("account_id") val account: String,
    @SerialName("device_id") val device: String,
    val version: String,
    @SerialName("source_id") val source: String,
    @SerialName("location_id") val locationId: String?,
    @SerialName("create_location") val createLocation: Boolean,
    @SerialName("location_name") val locationName: String,
    val name: String, val unit: String,
    @SerialName("decimal_places") val decimals: Long,
    val preview: Boolean, val movements: List<LocalChange>,
)

private suspend inline fun <reified T> ServerSites.sendLedger(path: String, body: String): T = ledgerCall {
    mobile<T>(client.preparePost("$mobileUrl/offline-stock/$path") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(body)
    })
}

private suspend fun <T> ledgerCall(request: suspend () -> T): T = try {
    request()
} catch (failure: SyncFailure) {
    when (failure.status) {
        409 -> invalid("stockTransferChanged")
        404, 422 -> invalid("stockTransferUnavailable")
        else -> throw failure
    }
}

private suspend fun ServerSites.ledger(access: JournalAccess, balance: StockBalance): StockLedger {
    val result = ledgerCall {
        mobile<StockLedger>(client.prepareGet("$mobileUrl/offline-stock/${balance.id}/ledger") {
            accept(ContentType.Application.Json)
            parameter("version", access.version)
            parameter("item_version", balance.version)
        })
    }
    if (result.balanceId != balance.id || result.version != balance.version || result.units != balance.units) {
        invalid("stockTransferChanged")
    }
    if (result.movements.size > 500) invalid("stockTransferUnavailable")
    var units = 0L
    for ((delta, time) in result.movements) {
        if (time !in 1..253402300799999L || delta == 0L || delta !in -units..(MAX_STOCK_UNITS - units) ||
            (balance.unit == "piece" && delta % 1000 != 0L)
        ) invalid("stockTransferUnavailable")
        units += delta
    }
    if (units != balance.units) invalid("stockTransferUnavailable")
    return result
}

private class StockCopy(
    val balance: StockBalance, private val ledger: StockLedger, val upload: Boolean,
    original: StockItem?, private val creating: Boolean,
) {
    // Independently created items keep their original name and precision on round trips.
    val name = original?.name ?: "${balance.name} · ${balance.location}".validName() ?: invalid("stockTransferName")
    val decimals = original?.decimals ?: balance.decimals.toLong()
    private val scale = stockScale(decimals.toInt())

    init {
        if (balance.unit !in transferableUnits || (balance.unit == "piece" && decimals != 0L) ||
            ledger.movements.any { it.delta % scale != 0L }
        ) invalid("stockImportPrecision")
    }

    private fun amount(value: Long) = value / scale

    // A transfer can affect two balances. Keep each side distinct and stable across backup restores.
    val entries = ledger.movements.mapIndexed { index, line ->
        val id = Uuid.parseHex(digest("stock/${balance.id}/$index").take(32)).toString()
        Movement(id, balance.id, amount(line.delta), line.time)
    }

    fun inspect(db: ProfileDatabase): Progress {
        val records = db.recordsQueries
        val item = records.item(balance.id, ::StockItem).executeAsOneOrNull()
        if (records.otherItemNamed(name, balance.id).executeAsOne()) return Progress(conflict = true)
        if (item == null) return Progress(create = !upload, conflict = upload)
        // The backup and the server both replay in insertion order, even after clock changes.
        val rows = records.movementHistory(item.id, ::Movement).executeAsList()
        if (item.name != name || item.unit != balance.unit || item.decimals != decimals ||
            (upload && rows.size < entries.size) || (!upload && rows.size > entries.size)
        ) return Progress(conflict = true)
        val common = minOf(rows.size, entries.size)
        for (index in 0 until common) {
            val row = rows[index]
            val expected = entries[index]
            if (row.delta != expected.delta || row.createdAt != expected.createdAt ||
                (row.id != expected.id && digest("${balance.id}/${row.id}") != ledger.movements[index].origin)
            ) return Progress(conflict = true)
        }
        val tail = rows.drop(common)
        if (upload && (rows.size > 500 || tail.size > (ledger.remaining ?: 0))) invalid("stockTransferUnavailable")
        var total = entries.take(common).sumOf { it.delta }
        val changes = tail.map { row ->
            if (row.delta == 0L || row.delta !in -total..(amount(MAX_STOCK_UNITS) - total) ||
                row.createdAt !in 1..253402300799999L || Uuid.parseOrNull(row.id) == null
            ) invalid("stockTransferUnavailable")
            if (row.delta * scale % stockScale(balance.decimals) != 0L) invalid("stockImportPrecision")
            total += row.delta
            LocalChange(row.id, row.delta * scale, row.createdAt)
        }
        if (item.balance != total) return Progress(conflict = true)
        return Progress(existing = common, changes = changes)
    }

    data class Progress(
        val existing: Int = 0, val create: Boolean = false, val conflict: Boolean = false,
        val changes: List<LocalChange> = emptyList(),
    )

    private fun newBatch(access: JournalAccess, preview: Boolean, changes: List<LocalChange>) = NewStockBatch(
        access.accountId, access.deviceId, access.version, balance.id,
        balance.locationId.ifEmpty { null }, balance.locationId.isEmpty(), balance.location,
        name, balance.unit, decimals, preview, changes,
    )

    suspend fun available(server: ServerSites, access: JournalAccess): Boolean {
        val batch = newBatch(access, true, emptyList())
        return server.sendLedger<StockAvailability>("items", server.json.encodeToString(batch)).available
    }

    suspend fun append(server: ServerSites, access: JournalAccess, changes: List<LocalChange>): StockBalance {
        val result = if (creating) {
            val batch = newBatch(access, false, changes)
            server.sendLedger<StockResult>("items", server.json.encodeToString(batch))
        } else {
            val batch = StockBatch(access.accountId, access.deviceId, access.version, balance.version, changes)
            server.sendLedger<StockResult>("${balance.id}/ledger", server.json.encodeToString(batch))
        }
        val destination = if (creating) {
            val item = result.itemId?.takeIf { Uuid.parseOrNull(it) != null } ?: invalid("stockTransferChanged")
            val location = result.locationId?.takeIf { Uuid.parseOrNull(it) != null } ?: invalid("stockTransferChanged")
            if (balance.locationId.isNotEmpty() && balance.locationId != location) invalid("stockTransferChanged")
            balance.copy(itemId = item, locationId = location)
        } else balance
        val target = destination.copy(version = balance.version + changes.size, units = balance.units + changes.sumOf { it.delta })
        if (result.balanceId != target.id || result.version != target.version || result.units != target.units) {
            invalid("stockTransferChanged")
        }
        val expected = ledger.movements + changes.map { StockLine(it.delta, it.time, digest("${balance.id}/${it.id}")) }
        if (server.ledger(access, target).movements != expected) invalid("stockTransferChanged")
        return target
    }

    fun apply(db: ProfileDatabase, before: Progress, now: Long) = db.transaction {
        if (inspect(db) != before) invalid("stockTransferChanged")
        val records = db.recordsQueries
        if (before.create) records.insertItem(balance.id, name, balance.unit, decimals, now)
        var current = records.balance(balance.id).executeAsOne()
        for (movement in entries.drop(before.existing)) {
            db.postStock(movement, current)
            current += movement.delta
        }
        if (inspect(db) != Progress(existing = entries.size)) invalid("stockTransferUnavailable")
    }
}

internal suspend fun PairedSync.transferStock(
    action: StockAction, root: String, open: (ProfileKey) -> SqlDriver,
): StockTransfer {
    val creating = action.kind == "copyNewStock"
    val upload = creating || action.kind == "copyToServer"
    if (pendingCount() != 0) invalid("syncFirst")
    val profile = TransferProfile(root, open)
    val source = profile.readWrite { db ->
        db.recordsQueries.item(action.id ?: invalid(), ::StockItem).executeAsOneOrNull()
    }
    suspend fun selected(directory: JournalAccess): StockBalance {
        if (!directory.stockEnabled) throw SyncFailure(403)
        val page = server.stockBalances(directory)
        if (!page.ledger || (upload && !page.ledgerUpload)) invalid("stockTransferUnavailable")
        if (creating) {
            val location = if (page.canCreateFirstLocation && action.locationId == null) {
                val name = action.locationName?.validName(240)?.takeIf { '\n' !in it && '\r' !in it }
                    ?: invalid("stockImportLocationName")
                StockChoice("", name)
            } else page.importLocations.singleOrNull { it.id == action.locationId } ?: invalid("stockTransferChanged")
            val local = source ?: invalid("stockTransferChanged")
            if (page.balances.any { it.id == local.id }) invalid("stockTransferChanged")
            // No item identifier is issued by the server until the entire import commits.
            return StockBalance(local.id, "", location.id, local.name, location.name, 1, local.unit, 0)
        }
        return page.balances.singleOrNull { it.id == action.id && it.version == action.version }
            ?: invalid("stockTransferChanged")
    }
    val directory = access()
    val balance = selected(directory)
    val ledger = if (creating) StockLedger(balance.id, 1, 0, emptyList(), 500) else server.ledger(directory, balance)
    val original = source?.takeIf { it.name == balance.name }
    val copy = StockCopy(balance, ledger, upload, original, creating)
    val inspected = profile.readWrite(copy::inspect)
    val before = if (creating && !inspected.conflict && !copy.available(server, directory)) {
        inspected.copy(conflict = true)
    } else inspected
    val incoming = when {
        before.conflict -> 0
        upload -> before.changes.size
        else -> copy.entries.size - before.existing
    }
    val createItem = creating || before.create
    val proof = if (before.conflict || (!createItem && incoming == 0)) null else digest(Json.encodeToString(listOf(
        scope, directory.version, action.kind, Json.encodeToString(balance), Json.encodeToString(ledger),
        copy.decimals.toString(), before.existing.toString(), before.create.toString(), Json.encodeToString(before.changes),
    )))
    var target = balance
    val confirm = action.proof != null
    if (confirm) {
        if (proof == null || action.proof != proof) invalid("stockTransferChanged")
        profile.withBackup(action.backupPassword.orEmpty()) { publish ->
            val fresh = access()
            if (fresh.version != directory.version || selected(fresh) != balance ||
                (!creating && server.ledger(fresh, balance) != ledger) ||
                profile.readWrite(copy::inspect) != before || pendingCount() != 0
            ) invalid("stockTransferChanged")
            currentCoroutineContext().ensureActive()
            if (server.session?.expired(server.clock) != false) throw SyncFailure(401)
            publish()
            if (upload) target = copy.append(server, fresh, before.changes)
            else profile.readWrite { copy.apply(it, before, now()) }
        }
    }
    val projection = if (before.changes.isNotEmpty() || (creating && !before.conflict)) {
        val after = balance.units + before.changes.sumOf { it.delta }
        "${balance.units.decimalAmount()} → ${after.decimalAmount()} ${balance.unit}"
    } else null
    return StockTransfer(action.kind, target.id, target.version, incoming, before.existing, before.conflict,
        createItem, projection, proof.takeUnless { confirm }, confirm,
        target.locationId.takeIf { creating && it.isNotEmpty() }, target.location.takeIf { creating })
}
