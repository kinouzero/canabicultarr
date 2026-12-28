package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

class GuestStockTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val grants = db.sharingQueries
    private val site = RemoteSite(idForRecord(), "Shared")
    private val device = idForRecord()
    private val now = 1_798_500_000_000L
    private val item = idForRecord()
    private val readOnly = idForRecord()

    init {
        db.siteQueries.insertSite(site.id, site.name, "shared", "2026-01-01T00:00:00Z")
        grants.invite(device, site.id, "pending", now + 100, 1)
        grants.redeem("Tablet", "paired", now + 1000, device, site.id, "pending", now)
        db.recordsQueries.insertItem(item, "Bottle", "ml", 2, now)
        db.recordsQueries.insertItem(readOnly, "Bag", "kg", 1, now)
        grants.grantItem(device, item)
        grants.grantItem(device, readOnly)
        grants.setManagement(1, device, item)
    }

    @AfterTest fun close() = driver.close()

    private fun guest(query: Workspace) = db.transactionWithResult {
        db.guestWorkspace(site, device, query, now)
    }

    private fun panel(screen: String, id: String = ""): Panel {
        val data = assertNotNull(guest(Workspace(screen, id)).data).jsonObject
        return Json.decodeFromJsonElement<Panel>(data.getValue("panel"))
    }

    private fun save(row: Row, vararg changes: Pair<String, String>) {
        val values = panel(row.screen, row.id).fields.associate { it.key to it.value } + changes
        assertEquals(200, guest(Workspace(row.screen, row.id, save = true, values = values)).status)
    }

    private fun balance() = db.recordsQueries.item(item, ::StockItem).executeAsOne().balance

    @Test fun stageAndCareSubmissionsCannotSpendStockWithoutAManagementGrant() {
        val browser = PlantBrowser(db) {}
        val plant = browser.create(RecordRequest.CreatePlant(site.id, "Rose"), now).data.single() as Plant
        val seeds = idForRecord()
        db.recordsQueries.insertItem(seeds, "Seeds", "piece", 0, now)
        db.recordsQueries.setBalance(1, seeds)
        db.workspaceQueries.linkStock(plant.strainId, seeds)
        grants.grantItem(device, seeds)
        val sow = Workspace("guestTransition", plant.id, save = true, values = mapOf("stage" to "sowing"))
        assertEquals(403, assertFailsWith<LocalFailure> { guest(sow) }.status)
        assertEquals("planned", browser.get(plant.id).stage)
        grants.setManagement(1, device, seeds)
        assertEquals(200, guest(sow).status)
        assertEquals(0L, db.recordsQueries.item(seeds, ::StockItem).executeAsOne().balance)
        assertEquals(200, guest(sow.copy(values = mapOf("stage" to "growth"))).status)
        db.workspaceQueries.saveItem(item, "stockFertilizer", null, 0)
        db.workspaceQueries.saveItem(readOnly, "stockFertilizer", null, 0)
        db.recordsQueries.setBalance(375, item)
        db.recordsQueries.setBalance(179, readOnly)
        val editor = panel("guestFertilize", plant.id)
        assertEquals(listOf(item), editor.fields.single { it.key == "product" }.options.map { it.value })
        val values = editor.fields.associate { it.key to it.value } +
            mapOf("caption" to "Water", "detail" to "1", "dose" to "0.5", "product" to readOnly)
        val submission = Workspace("guestFertilize", plant.id, save = true, values = values)
        assertFailsWith<LocalFailure> { guest(submission) }
        assertEquals(200, guest(submission.copy(values = values + ("product" to item))).status)
        assertEquals(325L, balance())
        assertEquals(179L, db.recordsQueries.item(readOnly, ::StockItem).executeAsOne().balance)
    }

    @Test fun managedItemsUseTheHostLedgerAndPlaceTransfersWithoutChangingTheTotal() {
        val link = panel("guestStock").rows.single()
        assertEquals(item, link.id)
        val places = panel(link.screen, link.id)
        val stock = places.rows.single { it.label == "stockUnassigned" }
        assertEquals("$item:unassigned", stock.id)
        save(stock, "quantity" to "2.50")
        assertEquals(250L, balance())
        save(places.rows.single { it.screen == "guestNewPlace" }, "name" to "Locker")
        val assigned = panel(link.screen, item).rows.single { it.name == "Locker" }
        val move = panel(stock.screen, stock.id).rows.single { it.screen == "guestStockMove" }
        val key = assigned.id.substringAfter(':')
        save(move, "source" to UNASSIGNED_STOCK, "target" to key, "quantity" to "1.25")
        assertEquals(250L, balance())
        assertEquals(125L, db.stockPlacesQueries.held(item, key).executeAsOne())
        val history = panel("guestStockTransfers", item).rows.single()
        assertEquals("Locker", history.name)
        assertEquals("1.25 ml", history.detail)
        save(assigned, "kind" to "issue", "quantity" to "0.05")
        assertEquals(245L, balance())
        val usage = panel("guestStockReport", "7").rows.single()
        assertEquals("0.05 ml", usage.detail)
        assertEquals("2.45 ml", usage.stockComparison?.balance)
        assertEquals(item, usage.id)
        assertEquals(120L, db.stockPlacesQueries.held(item, key).executeAsOne())
        assertEquals(3L, grants.managedBalances(device, item).executeAsOne().revision)
    }

    @Test fun managedCountsAndHistoryDoNotExposeAnotherItemOrPrivateReasons() {
        db.workspaceQueries.saveItem(item, "stockFertilizer", null, 0)
        assertEquals("stockFertilizer", panel("guestStock").rows.single().badge)
        val places = panel("guestStockPlaces", item)
        val stock = places.rows.single { it.label == "stockUnassigned" }
        val history = places.rows.single { it.screen == "guestStockMovements" }
        val count = panel(stock.screen, stock.id).rows.single { it.screen == "guestStockCount" }
        val set = Workspace(count.screen, count.id, save = true, values = mapOf("quantity" to "2,05"))
        assertFailsWith<LocalFailure> { guest(set.copy(id = set.id.replace(item, readOnly))) }
        assertFailsWith<LocalFailure> { guest(set.copy(values = mapOf("quantity" to "1000000000"))) }
        assertFailsWith<LocalFailure> { guest(set.copy(screen = "guestStockIdentity", id = item)) }
        assertFailsWith<LocalFailure> { guest(Workspace(history.screen, readOnly)) }
        assertEquals(200, guest(set).status)
        assertEquals(205L, balance())
        assertEquals(409, assertFailsWith<LocalFailure> { guest(set) }.status)
        val row = panel(history.screen, history.id).rows.single()
        assertEquals(Row("stockIn", "2.05 ml", "0.00 ml → 2.05 ml", now), row)
        val otherSite = idForRecord()
        db.siteQueries.insertSite(otherSite, "Private", "private", "2026-01-01T00:00:00Z")
        val plant = PlantBrowser(db) {}.create(RecordRequest.CreatePlant(otherSite, "Private strain"), now).data.single()
        val reason = LocalCare(idForRecord(), "maintenance", "Care", "Private reason", item, "0.05")
        db.recordsQueries.insertEntry(idForRecord(), plant.id, "Private note", null, now, now, null, reason)
        db.postStock(Movement(reason.requestId, item, -5, now), balance())
        assertEquals(Row("stockOut", "0.05 ml", "2.05 ml → 2.00 ml", now), panel(history.screen, item).rows.first())
        assertFailsWith<LocalFailure> { guest(Workspace("guestStockWithdrawals", "all:$item")) }
        val next = panel(stock.screen, stock.id).rows.single { it.screen == count.screen }
        grants.setManagement(0, device, item)
        assertFailsWith<LocalFailure> { guest(set.copy(id = next.id, values = mapOf("quantity" to "0"))) }
        assertFailsWith<LocalFailure> { guest(Workspace(history.screen, item)) }
        assertEquals(200L, balance())
    }

    @Test fun readOnlyRevokedAndUnknownItemsCannotOpenOrSubmitEvenGlobalPlaceCreation() {
        val places = panel("guestStockPlaces", item)
        val form = places.rows.single { it.label == "stockUnassigned" }
        val values = mapOf("kind" to "receipt", "location" to UNASSIGNED_STOCK, "quantity" to "1")
        val receipt = Workspace(form.screen, form.id, save = true, values = values)
        assertFailsWith<LocalFailure> {
            guest(receipt.copy(values = values + mapOf("kind" to " receipt ", "quantity" to "1000000000")))
        }
        assertFailsWith<LocalFailure> { guest(receipt.copy(values = values + ("location" to idForRecord()))) }
        for (key in listOf(readOnly, idForRecord())) {
            assertFailsWith<LocalFailure> { guest(Workspace("guestStockPlaces", key)) }
            assertFailsWith<LocalFailure> { guest(Workspace("guestStockTransfers", key)) }
            assertFailsWith<LocalFailure> { guest(Workspace("guestStockMove", key)) }
            assertFailsWith<LocalFailure> { guest(receipt.copy(id = "$key:unassigned")) }
            assertFailsWith<LocalFailure> { guest(Workspace("guestNewPlace", key, save = true, values = mapOf("name" to "Box"))) }
        }
        grants.setManagement(0, device, item)
        assertFailsWith<LocalFailure> { guest(Workspace("guestStock")) }
        assertFailsWith<LocalFailure> { guest(receipt) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestNewPlace", item, save = true, values = mapOf("name" to "Box"))) }
        assertTrue(db.workspaceQueries.presets("places", "", 10, 0).executeAsList().isEmpty())
        assertEquals(0L, balance())
    }
}
