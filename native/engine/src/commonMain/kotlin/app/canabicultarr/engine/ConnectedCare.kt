package app.canabicultarr.engine

import app.canabicultarr.db.Care_upload
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
class CareDose(val itemId: String, val balanceId: String, val dose: String)

@Serializable
class CareBalance(val id: String, val name: String)

@Serializable
class CareProduct(
    val id: String, val name: String, val unit: String, val dose: String, val balances: List<CareBalance>,
)

@Serializable
internal class WateringRecipe(val products: List<CareProduct>, val validUntil: String? = null) {
    fun validated(): WateringRecipe {
        if (validUntil != null && Instant.parseOrNull(validUntil) == null ||
            products.size > 20 || products.distinctBy { it.id }.size != products.size
        ) throw SyncFailure(502)
        for (product in products) {
            if (Uuid.parseOrNull(product.id) == null || product.name.validName() == null ||
                product.unit !in listOf("piece", "g", "kg", "ml", "l", "m") ||
                product.balances.size !in 1..5 || product.balances.distinctBy { it.id }.size != product.balances.size ||
                product.balances.any { Uuid.parseOrNull(it.id) == null || it.name.validName(240) == null }
            ) throw SyncFailure(502)
            product.dose.checkedVolume()
        }
        return this
    }
}

@Serializable
data class PhotoTarget(
    val id: String, val version: Long, val label: String,
    // Catalogs saved before care was available contained only authorized photo targets.
    val canAttach: Boolean = true, val canMaintain: Boolean = false, val canWater: Boolean = false,
    val waterLiters: String? = null, val products: List<CareProduct> = emptyList(), val validUntil: String? = null,
    val canCopy: Boolean = false, val facts: List<PlantFact> = emptyList(),
    val category: String = "other", val scheduleGroup: String? = null, val wateringDue: Boolean = false,
    val pendingCount: Int = 0, val pausedCount: Int = 0,
    val strainId: String? = null, val locationId: String? = null,
) {
    val isStageDue: Boolean = scheduleGroup == "filterStageDue"
    val accessLabels: List<String> = buildList {
        if (canWater) add("watering")
        if (canMaintain) add("maintenance")
        if (canAttach) add("attach")
        if (isEmpty()) add("plantReadOnly")
        if (canCopy) add("plantAccessCopy")
    }
    val stageDueAt: Long? = facts.firstOrNull { it.label == "stageDue" }?.time

    internal fun visible(now: Long, online: Boolean = true): PhotoTarget {
        val expired = validUntil != null && Instant.parse(validUntil).toEpochMilliseconds() <= now
        // Re-evaluate the deadline when opening an authorized offline snapshot.
        val group = when {
            stageDueAt == null || category == "planned" || category == "other" -> null
            stageDueAt <= now -> "filterStageDue"
            stageDueAt - now <= 7L * 86_400_000 -> "connectedWeek"
            else -> "connectedLater"
        }
        if (!expired && (online || !canCopy) && scheduleGroup == group) return this
        return copy(
            products = if (expired) emptyList() else products, validUntil = validUntil.takeUnless { expired },
            canCopy = canCopy && online, scheduleGroup = group,
        )
    }

    internal fun allows(kind: String, file: Boolean) = (!file || canAttach) && when (kind) {
        "maintenance" -> canMaintain
        "watering" -> canWater
        else -> false
    }
}

@Serializable
class CareDraft(
    val id: String, val attempts: Long, val version: Long?, val paused: Boolean, val error: String?,
    val label: String?, val kind: String?, val detail: String?, val createdAt: Long, val attached: Boolean,
    val retryAt: Long?,
)

@Serializable
internal class Fertilizer(
    @SerialName("inventory_item_id") val itemId: String,
    @SerialName("balance_id") val balanceId: String,
    @SerialName("dose_per_liter") val dose: String,
    val unit: String,
)

@Serializable
internal class PlantCare(
    val kind: String, val type: String?, val liters: String?, val comment: String?,
    val products: List<Fertilizer>, val detail: String, val accessVersion: String,
) {
    fun allowed(plant: PhotoTarget, attached: Boolean, currentAccess: String?): Boolean {
        if (!plant.allows(kind, attached)) return false
        // A lost response may have depleted a balance. Recheck sources only when access changed.
        return currentAccess == accessVersion || products.all { selected ->
            plant.products.any { it.id == selected.itemId && it.unit == selected.unit &&
                it.balances.any { balance -> balance.id == selected.balanceId } }
        }
    }
}

private fun String.careAmount() =
    stockUnits().takeIf { it <= 1_000_000_000L }?.decimalAmount() ?: invalid("invalidQuantity")

internal fun String.checkedVolume() = try {
    careAmount()
} catch (_: LocalFailure) {
    throw SyncFailure(502)
}

private fun PhotoTarget.prepare(action: MediaAction, accessVersion: String): PlantCare {
    val comment = action.comment?.takeIf { it.isNotBlank() }?.let { it.validName(2000) ?: invalid("careInvalid") }
    if (action.kind == "maintenance") {
        if (action.products.isNotEmpty() || !action.liters.isNullOrBlank()) invalid("careInvalid")
        val type = action.maintenanceType?.validName(80) ?: invalid("careInvalid")
        return PlantCare(action.kind, type, null, comment, emptyList(), type, accessVersion)
    }
    val liters = action.liters?.takeIf { it.isNotBlank() }?.careAmount()
    if (!action.maintenanceType.isNullOrBlank() || action.products.size > 20 ||
        action.products.distinctBy { it.itemId }.size != action.products.size ||
        liters == null && action.products.isNotEmpty()
    ) invalid("careInvalid")
    val labels = mutableListOf<String>()
    if (liters != null) labels += "$liters L"
    val doses = action.products.map { choice ->
        val product = products.singleOrNull { it.id == choice.itemId } ?: invalid("careUnavailable")
        val balance = product.balances.singleOrNull { it.id == choice.balanceId } ?: invalid("careUnavailable")
        val dose = choice.dose.careAmount()
        labels += "${product.name} · ${balance.name} · $dose ${product.unit}/L"
        Fertilizer(product.id, balance.id, dose, product.unit)
    }
    return PlantCare(action.kind, null, liters, comment, doses, labels.joinToString("\n"), accessVersion)
}

private fun careContext(scope: String, id: String, plant: String, createdAt: Long, size: Long) =
    "$scope/care/$id/$plant/$createdAt/$size"

internal fun Care_upload.context(scope: String) = careContext(scope, operation_id, plant_id, created_at, byte_count)

internal fun PairedCache.readCare(row: Care_upload): PlantCare? = try {
    wire.decodeFromString<PlantCare>(vault.open(row.context(scope), checkNotNull(row.payload)).decodeToString())
} catch (_: SyncFailure) {
    null
} catch (_: IllegalArgumentException) {
    null
}

internal fun PairedCache.careDrafts(
    targets: Map<String, PhotoTarget>, accessVersion: String?, onVisible: (PhotoTarget, Boolean, String) -> Unit,
): List<CareDraft> = sync.care.pending(scope).executeAsList().map { row ->
    val file = row.byte_count > 0
    val draft = readCare(row)
    val plant = targets[row.plant_id]?.takeIf { draft?.allowed(it, file, accessVersion) == true }
    val visible = draft?.takeIf { plant != null }
    val paused = row.retry_at == null
    if (plant != null && visible != null) onVisible(plant, paused, visible.kind)
    CareDraft(
        row.operation_id, row.attempts, plant?.version?.takeIf { paused && row.error != "careDamaged" },
        paused, if (draft == null) "careDamaged" else row.error, plant?.label, visible?.kind,
        visible?.let { listOfNotNull(it.detail.takeIf(String::isNotEmpty), it.comment).joinToString("\n") },
        row.created_at, file, row.retry_at?.takeIf { it > 0 },
    )
}

internal fun PairedCache.changeCare(action: MediaAction, file: ByteArray?) = sync.care.transaction {
    val queue = sync.care
    val snapshot = current("gallery")
    fun target(id: String?, kind: String, attached: Boolean): PhotoTarget =
        gallery(snapshot)?.plants?.singleOrNull { it.id == id && it.version == action.version && it.allows(kind, attached) }
            ?.visible(sync.now()) ?: invalid("careUnavailable")
    if (action.kind == "retryCare" || action.kind == "discardCare") {
        val row = queue.pending(scope).executeAsList().singleOrNull {
            it.operation_id == action.id && it.attempts == action.attempts && it.retry_at == null
        } ?: invalid("draftChanged")
        if (action.kind == "discardCare") {
            if (queue.discardPaused(scope, row.operation_id, row.attempts).value != 1L) invalid("draftChanged")
            queue.removeBlocks(row.operation_id)
        } else {
            if (row.error == "careDamaged") invalid("careDamaged")
            val draft = readCare(row) ?: invalid("careDamaged")
            val plant = target(row.plant_id, draft.kind, row.byte_count > 0)
            if (!draft.allowed(plant, row.byte_count > 0, snapshot?.directory_version)) invalid("careUnavailable")
            if (queue.resume(plant.version, scope, row.operation_id, plant.id, row.attempts).value != 1L) invalid("draftChanged")
        }
        return@transaction
    }
    val plant = target(action.id, action.kind, file != null)
    val draft = plant.prepare(action, checkNotNull(snapshot).directory_version)
    val size = file?.size?.toLong() ?: 0L
    if (file != null) {
        if (size !in 1..TRANSFER_LIMIT.toLong()) invalid("careFileHint")
        try {
            file.mediaType()
        } catch (_: LocalFailure) {
            invalid("careFileHint")
        }
    }
    sync.checkTransferLimit(size)
    val id = Uuid.random().toString()
    val now = sync.now()
    val context = careContext(scope, id, plant.id, now, size)
    val sealed = vault.seal(context, wire.encodeToString(draft).encodeToByteArray())
    queue.enqueue(id, scope, plant.id, plant.version, now, size, sealed)
    if (file != null) vault.storeBlocks(file, { "$context/$it" }) { offset, part -> queue.addBlock(id, offset, part) }
}
