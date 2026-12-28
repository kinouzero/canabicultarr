package app.canabicultarr.engine

import app.canabicultarr.db.Stock_upload
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

@Serializable
class StockAction(
    val kind: String,
    val id: String? = null,
    val version: Long? = null,
    val quantity: String? = null,
    val attempts: Long? = null,
    val proof: String? = null,
    val backupPassword: String? = null,
    val locationId: String? = null,
    val locationName: String? = null,
)

interface NamedChoice {
    val id: String
    val name: String
}

@Serializable
data class StockChoice(override val id: String, override val name: String, val depleted: Boolean? = null) : NamedChoice

@Serializable
class StockTarget(val id: String, val label: String, val version: Long)

@Serializable
class StockDraft(
    val id: String, val attempts: Long, val paused: Boolean, val error: String?,
    val label: String?, val kind: String?, val quantity: String?, val previous: String?,
    val version: Long?,
)

@Serializable
class ConnectedStock(
    val enabled: Boolean, val balances: List<StockTarget>?, val truncated: Boolean, val drafts: List<StockDraft>,
    val canCopy: Boolean, val canUpload: Boolean, val transfer: StockTransfer?,
    val sharedStock: List<StockChoice>,
    val localItems: List<StockChoice>, val importLocations: List<StockChoice>, val importsTruncated: Boolean,
    val availability: StockAvailabilityReport?,
)

@Serializable
class StockAvailabilityReport(val items: List<StockRollup>, val depletedCount: Int, val locationCount: Int)

@Serializable
class StockRollup(val id: String, val title: String, val breakdown: String, val depleted: Boolean)

// Never use global inventory totals. A Desktop share belongs to its one authorized site.
private fun List<StockBalance>.availability(shared: List<StockChoice>, site: RemoteSite?): StockAvailabilityReport? {
    val locations = mapTo(mutableSetOf()) { it.locationId }
    val items = groupBy { it.itemId }.mapTo(mutableListOf()) { (id, balances) ->
        val item = balances.first()
        val total = balances.sumOf { it.units }
        val breakdown = balances.joinToString("\n") { "${it.location} · ${it.units.decimalAmount()} ${it.unit}" }
        StockRollup(id, "${item.name} · ${total.decimalAmount()} ${item.unit}", breakdown, total == 0L)
    }
    if (site != null) {
        for (item in shared) {
            // Older hosts only sent a display label. Do not infer quantities from user-provided text.
            val depleted = item.depleted ?: continue
            items += StockRollup(item.id, item.name, site.name, depleted)
            locations += site.id
        }
    }
    if (items.isEmpty()) return null
    items.sortByDescending { it.depleted }
    return StockAvailabilityReport(items, items.count { it.depleted }, locations.size)
}

internal const val MAX_STOCK_UNITS = 999_999_999_999L

internal fun String.stockUnits(decimals: Int = 3, wholeDigits: Int = 9): Long {
    val amount = trim().replace(',', '.')
    if (!Regex("[0-9]{1,$wholeDigits}(\\.[0-9]{1,6})?").matches(amount)) invalid("invalidQuantity")
    val fraction = amount.substringAfter('.', "")
    if (decimals !in 0..6 || fraction.length > decimals) invalid("invalidQuantity")
    return (amount.substringBefore('.') + fraction.padEnd(decimals, '0')).toLongOrNull()
        ?.takeIf { it > 0 } ?: invalid("invalidQuantity")
}

internal fun stockScale(decimals: Int): Long = when (decimals) {
    0 -> 1000L
    1 -> 100L
    2 -> 10L
    3 -> 1L
    else -> invalid("stockImportPrecision")
}

internal fun Long.decimalAmount() = "${this / 1000}.${(this % 1000).toString().padStart(3, '0')}"
    .trimEnd('0').trimEnd('.')

@Serializable
internal data class StockBalance(
    val id: String, val itemId: String, val locationId: String, val name: String, val location: String,
    val version: Long, val unit: String, val units: Long,
    val decimals: Int = if (unit == "piece") 0 else 3,
) {
    val label get() = "$name · $location · ${units.decimalAmount()} $unit"

    fun validate(kind: String, amount: Long) {
        if (amount % stockScale(decimals) != 0L) invalid("invalidQuantity")
        if (kind == "issue" && amount > units) invalid("insufficientStock")
        if (kind == "receipt" && units + amount > MAX_STOCK_UNITS) invalid("invalidQuantity")
    }
}

@Serializable
internal class StockPage(
    val balances: List<StockBalance>, val truncated: Boolean,
    val ledger: Boolean = false, val ledgerUpload: Boolean = false,
    val importLocations: List<StockChoice> = emptyList(), val locationsTruncated: Boolean = false,
    val canCreateFirstLocation: Boolean = false,
    val nextPage: Int? = null,
)

@Serializable
internal data class PendingMovement(val balance: StockBalance, val kind: String, val amount: Long)

private fun PairedCache.stockPage(directory: JournalAccess): StockPage? {
    val snapshot = current("stock")?.takeIf { it.directory_version == directory.version } ?: return null
    val page = server.json.decodeFromString<StockPage>(read(snapshot).decodeToString())
    val managed = directory.managedStockIds ?: return page
    return page.takeIf { it.balances.map { row -> row.itemId }.toSet() == managed.toSet() }
}

private fun PairedCache.sealMovement(id: String, draft: PendingMovement) =
    vault.seal("$scope/movement/$id/${draft.balance.itemId}", wire.encodeToString(draft).encodeToByteArray())

internal fun PairedCache.movement(row: Stock_upload): PendingMovement? = try {
    val bytes = vault.open("$scope/movement/${row.operation_id}/${row.item_id}", checkNotNull(row.payload))
    wire.decodeFromString<PendingMovement>(bytes.decodeToString())
} catch (_: SyncFailure) {
    null
} catch (_: IllegalArgumentException) {
    null
}

private fun StockPage.match(draft: PendingMovement) = balances.singleOrNull {
    it.id == draft.balance.id && it.itemId == draft.balance.itemId &&
        it.locationId == draft.balance.locationId && it.unit == draft.balance.unit
}

internal fun PairedCache.stockState(
    directory: JournalAccess, online: Boolean, transfer: StockTransfer?, standaloneItems: (List<String>) -> List<StockChoice>,
    onDamage: () -> Unit,
): ConnectedStock? {
    val pending = sync.movements.pending(scope).executeAsList()
    val enabled = directory.stockEnabled
    if (!enabled && pending.isEmpty() && directory.sharedStock.isEmpty()) return null
    val page = if (enabled) optionalSnapshot(onDamage) { stockPage(directory) } else null
    val drafts = pending.map { row ->
        val draft = movement(row)
        val current = draft?.let { page?.match(it) }
        val visible = draft?.takeIf { current != null }
        val paused = row.retry_at == null
        StockDraft(
            row.operation_id, row.attempts, paused, if (draft == null) "stockDamaged" else row.error,
            current?.label, visible?.kind, visible?.amount?.decimalAmount(),
            visible?.balance?.units?.decimalAmount(), current?.version?.takeIf { paused },
        )
    }
    val pendingIds = pending.mapTo(mutableSetOf()) { it.item_id }
    val available = page?.balances.orEmpty().filterNot { it.itemId in pendingIds }
    val shared = directory.sharedStock.filterNot { it.id in pendingIds }
    val sharedSite = directory.sites.singleOrNull()?.takeIf { it.id == directory.accountId }
    val targets = page?.let { available.map { StockTarget(it.id, it.label, it.version) } }
    val canCopy = online && page?.ledger == true && sync.pendingCount() == 0
    val canUpload = canCopy && page.ledgerUpload
    val locations = if (canUpload) page.importLocations else emptyList()
    val firstLocation = canUpload && page.canCreateFirstLocation
    val items = if (firstLocation || locations.isNotEmpty()) standaloneItems(targets.orEmpty().map { it.id }) else emptyList()
    val plan = transfer?.takeIf { plan ->
        if (plan.kind == "copyNewStock") {
            val current = if (firstLocation) plan.locationId == null
                else locations.any { it.id == plan.locationId && it.name == plan.locationName }
            canUpload && (plan.completed || (current && items.any { it.id == plan.id }))
        } else canCopy && targets.orEmpty().any { row -> row.id == plan.id && row.version == plan.version }
    }
    return ConnectedStock(
        enabled, targets, page?.truncated ?: false, drafts, canCopy, canUpload, plan,
        shared, items.take(100), locations, items.size > 100 || (canUpload && page.locationsTruncated),
        available.availability(shared, sharedSite),
    )
}

internal fun PairedCache.changeStock(action: StockAction): Boolean = sync.movements.transactionWithResult {
    val uploads = sync.movements
    val pending = uploads.pending(scope).executeAsList()
    fun paused() = pending.singleOrNull {
        it.operation_id == action.id && it.attempts == action.attempts && it.retry_at == null
    } ?: invalid("draftChanged")
    if (action.kind == "discard") {
        val row = paused()
        if (uploads.discardPaused(scope, row.operation_id, row.attempts).value != 1L) invalid("draftChanged")
        return@transactionWithResult true
    }
    // Loading after sign-in obtains fresh permissions before any balances are fetched.
    if (action.kind == "load") return@transactionWithResult false
    val directory = journal()?.directory?.takeIf { it.stockEnabled } ?: invalid("stockUnavailable")
    val page = stockPage(directory) ?: invalid("syncFirst")
    when (action.kind) {
        "issue", "receipt" -> {
            val current = page.balances.singleOrNull { it.id == action.id && it.version == action.version }
                ?: invalid("stockChanged")
            if (pending.any { it.item_id == current.itemId }) invalid("stockPending")
            sync.checkQueueLimit()
            val amount = action.quantity.orEmpty().stockUnits()
            current.validate(action.kind, amount)
            val operation = Uuid.random().toString()
            val draft = PendingMovement(current, action.kind, amount)
            uploads.enqueue(operation, scope, current.itemId, sealMovement(operation, draft))
        }
        "retry" -> {
            val row = paused()
            val draft = movement(row) ?: invalid("stockDamaged")
            val current = page.match(draft)?.takeIf { it.version == action.version } ?: invalid("stockChanged")
            // Rebase only after an explicit conflict. An ambiguous response may hide a committed write.
            val next = if (row.error == "stockChanged" && current.version != draft.balance.version) {
                current.validate(draft.kind, draft.amount)
                sealMovement(row.operation_id, draft.copy(balance = current))
            } else checkNotNull(row.payload)
            if (uploads.resume(next, scope, row.operation_id, row.attempts).value != 1L) invalid("draftChanged")
        }
        else -> invalid()
    }
    true
}
