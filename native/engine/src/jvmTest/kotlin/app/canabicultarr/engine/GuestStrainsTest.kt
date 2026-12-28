package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.SaveStrain
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.test.*

class GuestStrainsTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val plants = PlantBrowser(db) {}
    private val now = 1_798_500_000_000L
    private val site = idForRecord()
    private val other = idForRecord()

    init {
        db.siteQueries.insertSite(site, "Shared", "shared", "2026-01-01T00:00:00Z")
        db.siteQueries.insertSite(other, "Private", "private", "2026-01-01T00:00:00Z")
    }

    @AfterTest fun close() = driver.close()

    private fun guest(query: Workspace) = db.transactionWithResult {
        assertNotNull(WorkspaceController(db, query, now, plants, RecordStore(db, null, now) {}, {}).guestOverview(site))
    }

    private fun plant(parent: String, strain: String, name: String) =
        plants.create(CreatePlant(parent, strain, name), now - 100).data.single() as Plant

    private fun stage(plant: Plant, stage: String) =
        db.recordsQueries.insertStage(idForRecord(), plant.id, stage, now, now)

    @Test fun onlyCurrentSiteMembersGrantReadAccessAndPrivateMetadataStaysOnTheHost() {
        val traits = StrainTraits("hybrid", "regular", isF1 = true, cbd = "12%",
            notes = "Private notes", sourceUrl = "https://private.example.test/")
        db.saveStrain(SaveStrain("Rose", traits), now - 200)
        val planned = plant(site, "Rose", "One")
        val mature = plant(site, "Rose", "Two")
        stage(mature, "maturation")
        stage(plant(site, "Rose", "Old"), "archived")
        val retired = plant(site, "Old", "Retired")
        stage(retired, "archived")
        plant(other, "Rose", "Private")
        val foreign = plant(other, "Tulip", "Private")
        val id = planned.strainId
        db.stagePlanQueries.insertOverride(id, "growth", 25, "Private reminder", null)
        db.workspaceQueries.ruleSave("flowering", 40, null, "Private default", null, 1, 0, null, null)
        val link = guest(Workspace("guestOverview")).panel!!.rows.single { it.screen == "guestStrains" }
        val entry = guest(Workspace(link.screen)).panel!!.rows.single()
        assertEquals(id, entry.id)
        val detail = Workspace(entry.screen, entry.id)
        val panel = guest(detail).panel!!
        assertTrue(panel.fields.isEmpty() && panel.action.isEmpty() && panel.webPath.isEmpty() && !panel.canExport)
        assertFalse(panel.toString().contains("private", ignoreCase = true))
        fun row(label: String) = panel.rows.single { it.label == label }
        assertEquals("trait_hybrid", row("classification").badge)
        assertEquals("trait_regular", row("seedType").badge)
        assertEquals("yes", row("trait_f1").badge)
        assertEquals("no", row("trait_triploid").badge)
        assertEquals("12%", row("cbd").detail)
        assertEquals("25", row("growth").detail)
        assertEquals("40", row("flowering").detail)
        assertEquals("inheritedDays", row("flowering").badge)
        val members = Workspace(row("plants").screen, row("plants").id)
        val rows = guest(members).panel!!.rows
        assertTrue(rows.all { it.screen == "guestPlant" })
        assertEquals(setOf(planned.id, mature.id), rows.map { it.id }.toSet())
        assertEquals(mature.id, guest(members.copy(search = "TWO")).panel!!.rows.single().id)
        for (invisible in listOf(retired, foreign)) {
            assertFailsWith<LocalFailure> { guest(detail.copy(id = invisible.strainId)) }
            assertTrue(guest(members.copy(id = invisible.strainId)).panel!!.rows.isEmpty())
        }
        stage(planned, "archived")
        stage(mature, "archived")
        assertTrue(guest(members).panel!!.rows.isEmpty())
        assertFailsWith<LocalFailure> { guest(detail) }
    }

    @Test fun filteringPrecedesPagingAndTheCatalogDoesNotAcceptEditsOrCallerProvidedSites() {
        repeat(21) { plant(site, "Rose $it", "Local") }
        val query = Workspace("guestStrains")
        val first = guest(query)
        assertTrue(first.hasNext)
        assertEquals(20, first.panel!!.rows.size)
        val last = guest(query.copy(page = 2))
        assertFalse(last.hasNext)
        assertEquals(1, last.panel!!.rows.size)
        val id = guest(query.copy(search = "ROSE 20")).panel!!.rows.single().id
        assertFailsWith<LocalFailure> { guest(query.copy(id = other)) }
        for (screen in listOf("guestStrain", "guestStrainMembers")) {
            assertFailsWith<LocalFailure> { guest(Workspace(screen, "$other:$id")) }
            assertFailsWith<LocalFailure> { guest(Workspace(screen, id, save = true)) }
        }
    }
}
