package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.test.*

class WorkspaceStockLedgerTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val now = 1_798_500_000_000L
    private val item = idForRecord()
    private val store = RecordStore(db, null, now, managedItems = null) {}

    init { db.recordsQueries.insertItem(item, "Bottle", "ml", 2, now) }

    @AfterTest fun close() = driver.close()

    private fun run(request: Workspace) = db.transactionWithResult {
        WorkspaceController(db, request, now, PlantBrowser(db) {}, store, {}).execute()
    }

    private fun link(screen: String, key: String, target: String) =
        run(Workspace(screen, key)).panel!!.rows.single { it.screen == target }

    private fun count(place: String) = link("stockAt", "$item:$place", "stockCount")
    private fun save(row: Row, vararg fields: Pair<String, String>) =
        run(Workspace(row.screen, row.id, save = true, values = mapOf(*fields)))

    @Test fun changingUnitRequiresAnUnusedItemAndCannotRewriteTheLedger() {
        fun edit() = link("item", item, "stockIdentity")
        val original = edit()
        save(original, "name" to "Line", "unit" to "m", "decimals" to "3")
        assertEquals("Line", db.recordsQueries.item(item, ::StockItem).executeAsOne().name)
        assertEquals("stockChanged", assertFailsWith<LocalFailure> {
            save(original, "name" to "Other", "unit" to "g", "decimals" to "2")
        }.code)
        store.move(item, 0, 1000)
        store.move(item, 1000, -1000)
        val locked = edit()
        assertFailsWith<LocalFailure> { save(locked, "name" to "Old", "unit" to "ml", "decimals" to "2") }
        save(locked, "name" to "Cord")
        assertEquals(StockItem(item, "Cord", "m", 3, 0, now), db.recordsQueries.item(item, ::StockItem).executeAsOne())
    }

    @Test fun countIncludesZeroUsesOnePlaceAndRejectsLateSubmissionsAfterATransfer() {
        val shelf = idForRecord()
        db.workspaceQueries.insertPreset(shelf, "places", "Locker", "locker", "")
        db.workspaceQueries.saveItem(item, "stockFertilizer", null, 150)
        val unassigned = count(UNASSIGNED_STOCK)
        save(unassigned, "quantity" to "1,50")
        val first = run(Workspace("stockLow")).panel!!.rows.single()
        assertEquals("stockFertilizer", first.badge)
        assertEquals(item, first.id)
        val stale = count(shelf)
        StockPlaces(db, item, 150).transfer(null, shelf, 50, now)
        assertEquals(409, assertFailsWith<LocalFailure> { save(stale, "quantity" to "0") }.status)
        val correction = count(shelf)
        assertFailsWith<LocalFailure> { save(correction, "quantity" to "0.001") }
        save(correction, "quantity" to "1.25")
        assertTrue(run(Workspace("stockLow")).panel!!.rows.isEmpty())
        save(count(shelf), "quantity" to "0.00")
        save(count(shelf), "quantity" to "0")
        assertEquals(100L, db.recordsQueries.balance(item).executeAsOne())
        assertEquals(0L, db.stockPlacesQueries.allocated(item).executeAsOne())
        assertEquals(listOf(150L, 75L, -125L), db.recordsQueries.movementHistory(item, ::Movement).executeAsList().map { it.delta })
    }

    @Test fun pagedMovementsReconstructTotalsByInsertionOrderWhenTheClockChanges() {
        for (index in 0..20) {
            db.postStock(Movement(idForRecord(), item, 100, now - index), index * 100L)
        }
        val request = Workspace("stockMovements", item)
        val first = run(request)
        assertTrue(first.hasNext)
        assertEquals("20.00 ml → 21.00 ml", first.panel!!.rows.first().detail)
        val second = run(request.copy(page = 2))
        assertFalse(second.hasNext)
        assertEquals("0.00 ml → 1.00 ml", second.panel!!.rows.single().detail)
    }
}
