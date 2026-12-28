package app.canabicultarr.engine

import app.canabicultarr.db.RecordsQueries
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class LocalSupply(val itemId: String, val quantity: String, val perLiter: Boolean = false) {
    internal fun units(detail: String, precision: Int): Long {
        if (!perLiter) return quantity.stockUnits(precision, wholeDigits = 19)
        // Each factor is capped at 10^9 thousandths. Their product fits in a Long.
        val millionths = detail.careUnits() * quantity.careUnits()
        var divisor = 1L
        repeat(6 - precision) { divisor *= 10 }
        if (millionths % divisor != 0L) invalid("carePrecision")
        return millionths / divisor
    }
}

internal fun String.careUnits() = stockUnits().takeIf { it <= 1_000_000_000L } ?: invalid("invalidQuantity")

// The title is the localized action label at entry time. It keeps exported notes readable.
@Serializable
data class LocalCare(
    val requestId: String, val kind: String, val title: String, val detail: String,
    val itemId: String? = null, val quantity: String? = null,
    val supplies: List<LocalSupply> = emptyList(),
    val extraMovementIds: List<String> = emptyList(),
    val filesDigest: String? = null,
) {
    internal val lines: List<LocalSupply>
        get() = if (itemId == null) supplies else listOf(LocalSupply(itemId, checkNotNull(quantity)))

    internal fun movementId(index: Int) = if (index == 0) requestId else extraMovementIds[index - 1]

    internal fun validated(restoring: Boolean = false): LocalCare {
        if (Uuid.parseOrNull(requestId)?.toString() != requestId || title.validName() != title ||
            (itemId == null) != (quantity == null) || (itemId != null && supplies.isNotEmpty())
        ) invalid()
        if (filesDigest != null && (!restoring || !Regex("[0-9a-f]{64}").matches(filesDigest))) invalid()
        if (supplies.size > 20) invalid("careSupplyLimit")
        if (extraMovementIds.size != (if (restoring) (supplies.size - 1).coerceAtLeast(0) else 0) ||
            extraMovementIds.any { Uuid.parseOrNull(it)?.toString() != it }
        ) invalid()
        if (lines.any { Uuid.parseOrNull(it.itemId)?.toString() != it.itemId }) invalid()
        if (lines.distinctBy { it.itemId }.size != lines.size) invalid("careDuplicate")
        if (kind != "wateringWithFertilizer" && lines.any { it.perLiter }) invalid("careInvalid")
        val value = when (kind) {
            "maintenance" -> detail.validName(80) ?: invalid("careInvalid")
            "wateringWithFertilizer" -> detail.careUnits().decimalAmount()
            "wateringPlain" -> {
                if (lines.isNotEmpty()) invalid("careInvalid")
                detail.careUnits().decimalAmount()
            }
            else -> invalid()
        }
        return copy(detail = value, quantity = quantity?.trim()?.replace(',', '.'),
            supplies = supplies.map { it.copy(quantity = it.quantity.trim().replace(',', '.')) })
    }

    internal fun caption(items: Map<String, StockItem>, comment: String): String {
        val value = if (kind == "maintenance") detail else "$detail L"
        val uses = lines.map { line ->
            val item = items.getValue(line.itemId)
            val total = if (line.perLiter) {
                val digits = item.decimals.toInt()
                val amount = line.units(detail, digits).formattedStock(digits)
                "${line.quantity} ${item.unit}/L → $amount"
            } else line.quantity
            "${item.name} · $total ${item.unit}"
        }
        val text = (listOf(title, value) + uses).joinToString(" · ") +
            if (comment.isBlank()) "" else "\n" + (comment.validName(2000) ?: invalid("invalidName"))
        return text.validName(2000) ?: invalid("careTooLong")
    }
}

// Keep the indexed watering type and the journal payload in the same write.
internal fun RecordsQueries.insertEntry(
    id: String, plant: String, note: String, document: String?, date: Long, created: Long,
    action: PlantAction?, care: LocalCare? = null,
) {
    val watering = when {
        care?.kind == "wateringPlain" || care?.kind == "wateringWithFertilizer" -> care.kind
        action?.kind == "watered" -> when (action.withFertilizer) {
            true -> "wateringWithFertilizer"
            false -> "wateringPlain"
            null -> "unknown"
        }
        else -> null
    }
    insertJournal(id, plant, note, document, date, created,
        action?.let { Json.encodeToString(it) }, care?.let { Json.encodeToString(it) }, watering)
}

internal fun localEntry(
    id: String, plant: String, note: String, document: String?, date: Long, created: Long,
    action: String?, care: String?,
) = journalEntry(id, plant, note, document, date, created, action).copy(
    care = care?.let { Json.decodeFromString<LocalCare>(it) },
)

internal fun Long.formattedStock(digits: Int): String {
    val raw = toString().padStart(digits + 1, '0')
    return if (digits == 0) raw else raw.dropLast(digits) + "." + raw.takeLast(digits)
}

internal fun StockItem.choice(): StockChoice {
    val amount = balance.formattedStock(decimals.toInt())
    return StockChoice(id, "$name · $amount $unit · #" + id.take(8))
}
