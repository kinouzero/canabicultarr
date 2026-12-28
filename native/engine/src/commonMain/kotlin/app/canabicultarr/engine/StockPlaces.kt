package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase

internal const val UNASSIGNED_STOCK = "@base"

internal class StockPlaces(private val db: ProfileDatabase, private val item: String, private val total: Long) {
    private val q = db.stockPlacesQueries
    val preferred = db.workspaceQueries.itemSettings(item).executeAsOneOrNull()?.location_id

    fun available(place: String?): Long = if (place == null) {
        total - q.allocated(item).executeAsOne()
    } else {
        q.held(item, place).executeAsOneOrNull() ?: 0L
    }

    private fun set(place: String?, units: Long) {
        if (units < 0) throw LocalFailure(409, "insufficientStock")
        if (place == null) return // Unassigned stock is the remainder of the item balance.
        if (units == 0L) q.clearPlace(item, place) else q.put(item, place, units)
    }

    // A single pot always comes from one place. Keep that place for a later return.
    fun unitSource(): String? {
        if (preferred != null && available(preferred) > 0) return preferred
        if (available(null) > 0) return null
        return q.otherHoldings(item, preferred).executeAsList().firstOrNull()?.place_id
            ?: throw LocalFailure(409, "insufficientStock")
    }

    fun transfer(from: String?, to: String?, amount: Long, now: Long) {
        if (from == to) invalid("stockSamePlace")
        if (amount <= 0) invalid("invalidQuantity")
        set(from, available(from) - amount)
        if (to != null) set(to, available(to) + amount)
        q.relocate(item, from, to, amount, now)
    }

    // Only untargeted issues (including seed, care and shared ledger debits) can span places.
    fun apply(delta: Long, selected: String?) {
        if (delta == 0L || delta > Long.MAX_VALUE - total) invalid("invalidQuantity")
        if (delta < -total) throw LocalFailure(409, "insufficientStock")
        if (selected != null) {
            val place = selected.takeUnless { it == UNASSIGNED_STOCK }
            set(place, available(place) + delta)
        } else if (delta > 0) {
            preferred?.let { set(it, available(it) + delta) }
        } else {
            var left = -delta
            val unassigned = available(null)
            fun take(place: String, units: Long) {
                val used = minOf(units, left)
                if (used > 0) set(place, units - used)
                left -= used
            }
            preferred?.let { take(it, available(it)) }
            left -= minOf(left, unassigned)
            while (left > 0) {
                val batch = q.otherHoldings(item, preferred).executeAsList()
                if (batch.isEmpty()) invalid("insufficientStock")
                for (holding in batch) {
                    take(holding.place_id, holding.units)
                    if (left == 0L) break
                }
            }
        }
    }
}

// Callers hold the profile transaction. The aggregate ledger stays portable across servers.
internal fun ProfileDatabase.postStock(movement: Movement, balance: Long, selected: String? = null) {
    with(movement) {
        StockPlaces(this@postStock, itemId, balance).apply(delta, selected)
        recordsQueries.setBalance(balance + delta, itemId)
        recordsQueries.insertMovement(id, itemId, delta, createdAt)
    }
}
