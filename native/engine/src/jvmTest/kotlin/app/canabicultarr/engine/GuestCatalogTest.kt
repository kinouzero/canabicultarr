package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.test.*

class GuestCatalogTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val now = 1_798_500_000_000L
    private val q = db.workspaceQueries
    private val site = idForRecord()

    init {
        db.siteQueries.insertSite(site, "Shared", "shared", "2026-01-01T00:00:00Z")
    }

    @AfterTest fun close() = driver.close()

    private fun guest(query: Workspace) = db.transactionWithResult {
        WorkspaceController(db, query, now, PlantBrowser(db) {}, RecordStore(db, null, now) {}, {})
            .guestCatalog(site)
    }

    private fun panel(screen: String, id: String = "") = assertNotNull(guest(Workspace(screen, id))?.panel).also {
        assertTrue(it.action.isEmpty() && it.fields.isEmpty() && !it.canExport && it.webPath.isEmpty())
        assertTrue(it.rows.all { row -> row.screen.isEmpty() || row.screen.startsWith("guest") })
    }

    @Test fun presetsAreReadOnlyPaginatedAndNeverResolveOtherKindsOrTemplateVariables() {
        val menu = panel("guestCatalog")
        val categories = mapOf("guestMeasureTypes" to "measureTypes", "guestCareTypes" to "careTypes",
            "guestEventTypes" to "eventTypes")
        assertEquals(categories.keys + "guestRules" + "guestTemplates", menu.rows.map { it.screen }.toSet())
        categories.forEach { (screen, kind) ->
            val key = idForRecord()
            q.insertPreset(key, kind, "Custom", "custom", "")
            assertEquals(listOf(Row(name = "Custom")), panel(screen).rows)
            assertFailsWith<LocalFailure> { guest(Workspace("guestTemplate", key)) }
            assertFailsWith<LocalFailure> { guest(Workspace(screen, save = true, values = mapOf("name" to "Modified"))) }
        }
        repeat(21) { q.insertPreset(idForRecord(), "templates", "Note $it", "note $it", "{plant} · {location}") }
        val first = assertNotNull(guest(Workspace("guestTemplates")))
        assertTrue(first.hasNext)
        assertEquals(20, first.panel?.rows?.size)
        val last = assertNotNull(guest(Workspace("guestTemplates", page = 2)))
        assertFalse(last.hasNext)
        assertEquals(1, last.panel?.rows?.size)
        val link = assertNotNull(guest(Workspace("guestTemplates", search = "NOTE 20"))?.panel).rows.single()
        assertEquals("{plant} · {location}", panel(link.screen, link.id).rows.single().detail)
        assertFailsWith<LocalFailure> { guest(Workspace(link.screen, link.id, save = true)) }
        assertNull(guest(Workspace("template", link.id)))
    }

    @Test fun rulesShowOnlySharedSiteDestinationsAndOfferNoMutationsOrStockDetails() {
        val otherSite = idForRecord()
        val room = idForRecord()
        val privateRoom = idForRecord()
        db.siteQueries.insertSite(otherSite, "Private", "private", "2026-01-01T00:00:00Z")
        db.dashboardQueries.insertRoom(room, site, "Annex", "annex")
        db.dashboardQueries.insertRoom(privateRoom, otherSite, "Private room", "private room")
        db.stagePlanQueries.insertDestination(site, "growth", room, null)
        db.stagePlanQueries.insertDestination(otherSite, "growth", privateRoom, null)
        q.ruleSave("growth", 15, "flowering", "Inspect", null, 1, 0, 750, 3)
        db.stagePathsQueries.insertPath(idForRecord(), "growth", "flowering", "Advance", "advance", 2, 1)

        val link = panel("guestRules").rows.single { it.id == "growth" }
        val rule = panel(link.screen, link.id)
        assertEquals("Annex", rule.rows.single { it.label == "stageMoves" }.name)
        assertEquals("15", rule.rows.single { it.label == "ruleDays" }.detail)
        assertEquals("0.75", rule.rows.single { it.label == "defaultWaterLiters" }.detail)
        assertEquals("disabled", rule.rows.single { it.label == "maintenance" }.badge)
        val paths = rule.rows.single { it.screen.isNotEmpty() }
        val action = panel(paths.screen, paths.id).rows.single { it.name == "Advance" }
        assertEquals("flowering", action.badge)
        assertEquals("requiresHarvestWeight", action.label)
        assertFailsWith<LocalFailure> { guest(Workspace("guestRule", "growth", save = true)) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestRules", otherSite)) }
        db.stagePlanQueries.insertDestination(site, "flowering", privateRoom, null)
        assertFailsWith<LocalFailure> { guest(Workspace("guestRule", "flowering")) }
    }
}
