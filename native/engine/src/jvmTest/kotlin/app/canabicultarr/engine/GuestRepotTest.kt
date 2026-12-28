package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.test.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

class GuestRepotTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val grants = db.sharingQueries
    private val plants = PlantBrowser(db) {}
    private val now = 1_798_500_000_000L
    private val site = RemoteSite(idForRecord(), "Shared")
    private val device = idForRecord()

    init {
        db.siteQueries.insertSite(site.id, site.name, "shared", "2026-01-01T00:00:00Z")
        grants.invite(device, site.id, "pending", now + 100, 1)
        grants.redeem("Tablet", device, now + 1000, device, site.id, "pending", now)
        grants.setWorkspaceAccess(1, site.id, device, now)
    }

    @AfterTest fun close() = driver.close()

    private fun plant(parent: String = site.id): String {
        val id = plants.create(CreatePlant(parent, "Rose"), now - 100).data.single().id
        db.recordsQueries.insertStage(idForRecord(), id, "growth", now - 50, now - 50)
        return id
    }

    private fun stock(name: String, pot: Boolean = true, manage: Boolean = true) = idForRecord().also { id ->
        db.recordsQueries.insertItem(id, name, if (pot) "piece" else "l", if (pot) 0 else 2, now)
        db.recordsQueries.setBalance(if (pot) 1 else 500, id)
        db.workspaceQueries.saveItem(id, if (pot) "stockPot" else "stockSoil", null, 0)
        if (pot) db.repottingQueries.setCapacity(1500, id)
        grants.grantItem(device, id)
        if (manage) grants.setManagement(1, device, id)
    }

    private fun balance(id: String) = db.recordsQueries.item(id, ::StockItem).executeAsOne().balance

    private fun guest(query: Workspace) = db.transactionWithResult { db.guestWorkspace(site, device, query, now) }

    private fun panel(screen: String, id: String): Panel {
        val page = assertNotNull(guest(Workspace(screen, id)).data).jsonObject
        return Json.decodeFromJsonElement<Panel>(page.getValue("panel"))
    }

    private fun route(id: String, target: String = "guestRepot") =
        panel("guestPlant", id).rows.single { it.screen == target }

    private fun submission(link: Row, vararg changes: Pair<String, String>): Workspace {
        val values = panel(link.screen, link.id).fields.associate { it.key to it.value } + changes
        return Workspace(link.screen, link.id, save = true, values = values)
    }

    @Test fun changingPotsAndStageUsesOnlyManagedStockAndRollsBackOnFailure() {
        val plant = plant()
        val small = stock("Small")
        val large = stock("Large")
        val mix = stock("Mix", pot = false)
        val extra = stock("Extra", pot = false)
        db.repottingQueries.setSubstrate("growth", mix, 125)
        assertFailsWith<LocalFailure> { guest(Workspace("plantPots", plant)) }
        assertFailsWith<LocalFailure> { guest(Workspace("changePot", plant, save = true)) }
        val start = route(plant)
        assertEquals(start, panel("guestTransition", plant).rows.single { it.screen == start.screen })
        val first = submission(start, "caption" to "Plant", "pot" to small)
        assertEquals("1.25", first.values["soil:$mix"])
        assertEquals(200, guest(first).status)
        assertEquals("repotChanged", assertFailsWith<LocalFailure> { guest(first) }.code)
        val next = submission(route(plant), "caption" to "Move", "pot" to large, "previous" to "return",
            "stage" to "flowering", "soil" to extra, "quantity" to "6")
        assertEquals("insufficientStock", assertFailsWith<LocalFailure> { guest(next) }.code)
        assertEquals(listOf(0L, 1L, 375L, 500L), listOf(small, large, mix, extra).map(::balance))
        assertEquals("growth", plants.get(plant).stage)
        assertEquals(200, guest(next.copy(values = next.values + ("quantity" to "0.5"))).status)
        assertEquals(listOf(1L, 0L, 250L, 450L), listOf(small, large, mix, extra).map(::balance))
        assertEquals("flowering", plants.get(plant).stage)
        assertEquals(large, db.repottingQueries.currentPot(plant).executeAsOne().id)
    }

    @Test fun readOnlyItemsAndRevokedOldPotsCannotBeSeenOrDiscarded() {
        val plant = plant()
        val old = stock("Original")
        val next = stock("New")
        val privatePot = stock("Private pot", manage = false)
        val privateMix = stock("Private mix", pot = false, manage = false)
        db.repottingQueries.setSubstrate("growth", privateMix, 50)
        val start = route(plant)
        val fields = panel(start.screen, start.id).fields
        assertEquals(setOf(old, next), fields.single { it.key == "pot" }.options.map { it.value }.toSet())
        assertFalse(fields.any { "Private" in it.subject || it.key == "soil:$privateMix" })
        val first = submission(start, "caption" to "Plant", "pot" to old)
        assertFailsWith<LocalFailure> { guest(first.copy(values = first.values + ("pot" to privatePot))) }
        assertFailsWith<LocalFailure> { guest(first.copy(values = first.values + ("soil:$privateMix" to "1"))) }
        assertEquals(200, guest(first).status)
        val swap = submission(route(plant), "caption" to "Move", "pot" to next, "previous" to "discard")
        grants.setManagement(0, device, old)
        for (page in listOf("guestPlant", "guestTransition")) {
            assertTrue(panel(page, plant).rows.none { it.label == "currentPot" || it.screen == "guestRepot" })
        }
        assertEquals(404, assertFailsWith<LocalFailure> { panel(swap.screen, swap.id) }.status)
        assertEquals(404, assertFailsWith<LocalFailure> { guest(swap) }.status)
        assertEquals(old, db.repottingQueries.currentPot(plant).executeAsOne().id)
        assertEquals(1L, balance(next))
        grants.setManagement(1, device, old)
        assertEquals(200, guest(swap).status)
        assertEquals(0L, balance(old))
    }

    @Test fun customStageActionAndReturnRequireCurrentSiteAndExplicitConfirmation() {
        val other = idForRecord()
        db.siteQueries.insertSite(other, "Private", "private", "2026-01-01T00:00:00Z")
        val outside = plant(other)
        val plant = plant()
        val pot = stock("Small")
        val repot = submission(route(plant), "caption" to "Plant", "pot" to pot)
        assertEquals(404, assertFailsWith<LocalFailure> {
            guest(repot.copy(id = repot.id.replace(plant, outside)))
        }.status)
        assertEquals(200, guest(repot).status)
        db.stagePathsQueries.insertPath(idForRecord(), "growth", "hanging_drying", "Harvest", "harvest", 1, 0)
        val path = panel("guestTransition", plant).rows.single { it.screen == "guestApplyPath" }
        assertEquals(200, guest(submission(path)).status)
        val release = submission(route(plant, "guestReturnPot"))
        assertFailsWith<LocalFailure> { guest(release) }
        assertEquals(0L, balance(pot))
        val confirm = release.copy(values = mapOf("confirm" to "true"))
        grants.setWorkspaceAccess(0, site.id, device, now)
        assertEquals(404, assertFailsWith<LocalFailure> { guest(confirm) }.status)
        grants.setWorkspaceAccess(1, site.id, device, now)
        assertEquals(200, guest(confirm).status)
        assertEquals(1L, balance(pot))
        assertNull(db.repottingQueries.currentPot(plant).executeAsOneOrNull())
    }
}
