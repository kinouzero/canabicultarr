package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.time.Instant
import java.time.ZoneId
import java.util.Properties
import kotlin.io.encoding.Base64
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class GuestOverviewTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val now = 1_798_500_000_000L
    private val site = idForRecord()
    private val other = idForRecord()
    private val plants = PlantBrowser(db) {}

    init {
        db.siteQueries.insertSite(site, "Shared", "shared", "2026-01-01T00:00:00Z")
        db.siteQueries.insertSite(other, "Private", "private", "2026-01-01T00:00:00Z")
    }

    @AfterTest fun close() = driver.close()

    private fun guest(query: Workspace, device: String? = null, location: String = site) = db.transactionWithResult {
        WorkspaceController(db, query, now, plants, RecordStore(db, null, now) {}, {}).guestOverview(location, device)
    }

    private fun panel(screen: String, id: String = "", search: String = "") =
        assertNotNull(guest(Workspace(screen, id, search = search))?.panel, screen).also { page ->
            assertTrue(page.action.isEmpty() && page.fields.isEmpty() && !page.canExport && page.webPath.isEmpty())
            assertTrue(page.rows.all { it.screen.isEmpty() || it.screen.startsWith("guest") })
        }

    private fun Panel.only(screen: String) = rows.single { it.screen == screen }
    private fun Row.open() = panel(screen, id)
    private fun plant(parent: String, name: String, strain: String = "Rose") =
        plants.create(CreatePlant(parent, strain, name, "North", "Shelf"), now - 100).data.single() as Plant

    @Test fun summaryAndDrillDownOnlyExposeTheSharedSitesCurrentPlantsAndStages() {
        val current = plant(site, "Visible")
        val archived = plant(site, "Hidden")
        val foreign = plant(other, "Other", "Lily")
        val privateStage = "local-" + idForRecord()
        db.customStagesQueries.add(privateStage, "Secret", "secret", 2)
        val stage = idForRecord()
        with(db.recordsQueries) {
            insertStage(stage, current.id, "growth", now - 20, now - 20)
            insertReminder(stage, current.id, "Next", now - 1, now - 20)
            insertStage(idForRecord(), archived.id, "archived", now - 10, now - 10)
            insertStage(idForRecord(), foreign.id, privateStage, now - 10, now - 10)
        }

        val home = panel("guestOverview")
        assertEquals("Shared", home.subject)
        assertTrue(home.rows.all { it.id.isEmpty() })
        assertEquals(PlantCounts(1, 1, 0, 1, 0, 0), home.only("guestLocationReport").locationCounts)
        assertEquals(listOf(StageSlice("growth", 1)), home.only("guestStageReport").stageDistribution)
        val stages = home.only("guestStageReport").open()
        assertTrue(stages.stageNames.isEmpty() && privateStage !in stages.stageIcons)
        assertEquals("growth", stages.rows.single().id)
        assertEquals(current.id, stages.rows.single().open().only("guestPlant").id)
        assertEquals(current.id, home.only("guestActiveStrains").open().rows.single().open().only("guestPlant").id)
        assertEquals(current.id, home.only("guestStageDeadlines").open().only("guestPlant").id)
        val group = home.only("guestLocationReport").open().rows.single()
        assertEquals(home.only("guestLocationReport").locationCounts, group.locationCounts)
        assertEquals(current.id, group.open().only("guestPlant").id)
        assertEquals(current.id, group.open().only("guestLocationDue").open().only("guestPlant").id)

        for (request in listOf(
            Workspace("guestOverview", other), Workspace("guestLocations", other),
            Workspace("guestStagePlants", "archived"), Workspace("guestStagePlants", privateStage),
            Workspace("guestStrainPlants", foreign.strainId), Workspace("guestLocationPlants", "$other:site"),
            Workspace("guestStageReport", page = 2), Workspace("guestRoom", save = true),
            Workspace("guestOverview", exportFormat = "csv"),
        )) assertFailsWith<LocalFailure>(request.screen) { guest(request) }
        assertNull(guest(Workspace("overview", site)))
    }

    @Test fun placesRespectParentChainAndLinkOnlyDirectChannels() {
        val current = plant(site, "Visible")
        plant(other, "Other")
        val north = panel("guestLocations").only("guestRoom")
        val shelf = north.open().only("guestZone")
        assertEquals("", panel("guestLocations").only("guestAssignSite").id)
        assertEquals(north.id, north.open().only("guestAssignRoom").id)
        assertEquals(shelf.id, shelf.open().only("guestAssignZone").id)
        val otherRoom = db.dashboardQueries.findRoom(other, "north").executeAsOne()
        val otherZone = db.dashboardQueries.findZone(otherRoom, "shelf").executeAsOne()
        val asset = idForRecord()
        val channel = idForRecord()
        with(db.workspaceQueries) {
            insertAsset(asset, site, null, "Probe", "sensor", 1)
            assignPlace(asset, north.id, shelf.id)
            insertChannel(channel, asset, "Light", "illuminance", "lx", null, null, 1, null)
        }
        assertEquals(shelf.id, panel("guestLocations", search = "SHELF").only("guestZone").id)
        assertTrue(panel("guestLocations").only("guestSiteChannels").open().rows.isEmpty())
        assertTrue(north.open().only("guestRoomChannels").open().rows.isEmpty())
        assertEquals(current.id, shelf.open().only("guestPlant").id)
        assertEquals(channel, shelf.open().only("guestZoneChannels").open().only("guestReadings").id)
        for (screen in listOf("guestRoom", "guestRoomChannels", "guestRoomPlants")) {
            assertFailsWith<LocalFailure>(screen) { guest(Workspace(screen, otherRoom)) }
        }
        for (screen in listOf("guestZone", "guestZoneChannels")) {
            assertFailsWith<LocalFailure>(screen) { guest(Workspace(screen, otherZone)) }
        }
        assertFailsWith<LocalFailure> { guest(Workspace("guestLocationDue", "room:$otherRoom")) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestLocationPlants", "zone:$otherZone")) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestZoneChannels", "$site:$otherZone")) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestRoom", north.id, save = true)) }
    }

    @Test fun dashboardUsesExactLocationsAndBoundsTheSharedGallery() {
        val north = plants.create(CreatePlant(site, "Rose", "Visible", "North", "Shelf", quantity = 11), now)
        val current = north.data.map { it.id }.toSet()
        val archived = plant(site, "Old")
        db.recordsQueries.insertStage(idForRecord(), archived.id, "archived", now, now)
        plant(other, "Private")
        repeat(4) { plants.create(CreatePlant(site, "Rose", "Other", "Room $it"), now) }
        val direct = plants.create(CreatePlant(site, "Rose", "Direct"), now).data.single()
        val first = assertNotNull(guest(Workspace("guestDashboard")))
        val dashboard = assertNotNull(first.panel)
        assertTrue(first.hasNext)
        val rows = dashboard.rows.filter { it.screen == "guestPlant" }
        assertEquals(14, rows.size)
        assertEquals(10, rows.count { it.id in current })
        assertTrue(rows.none { it.id == archived.id || it.name.contains("Private") || it.thumbnail != null })
        assertTrue(dashboard.only("guestZoneChannels").open().rows.isEmpty())
        val all = dashboard.only("guestLocationPlants")
        assertEquals("plantGalleryAll", all.label)
        assertEquals(current, all.open().rows.filter { it.screen == "guestPlant" }.map { it.id }.toSet())
        val last = assertNotNull(guest(Workspace("guestDashboard", page = 2)))
        assertFalse(last.hasNext)
        assertEquals(direct.id, last.panel?.only("guestPlant")?.id)
        assertEquals("", last.panel?.only("guestSiteChannels")?.id)
        assertFailsWith<LocalFailure> { panel("guestDashboard", other) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestDashboard", save = true)) }
    }

    @Test fun siteSearchAppliesBeforePagination() {
        plants.create(CreatePlant(site, "Rose", "Visible", quantity = 21), now)
        plants.create(CreatePlant(other, "Rose", "Visible 21"), now)
        val query = Workspace("guestSitePlants")
        val first = assertNotNull(guest(query))
        assertTrue(first.hasNext)
        assertEquals(20, first.panel?.rows?.size)
        val last = assertNotNull(guest(query.copy(page = 2)))
        assertFalse(last.hasNext)
        assertEquals(1, last.panel?.rows?.size)
        assertTrue(panel("guestSitePlants", search = "VISIBLE 21").only("guestPlant").name.startsWith("Visible 21 #"))
    }

    private fun phone() = idForRecord().also {
        with(db.sharingQueries) {
            invite(it, site, "pending", now + 100, 1)
            redeem("Tablet", it, now + 1000, it, site, "pending", now)
            setWorkspaceAccess(1, site, it, now)
        }
    }

    private fun care(id: String, at: Long, watering: Boolean = false) {
        val kind = if (watering) "wateringPlain" else "maintenance"
        db.recordsQueries.insertJournal(idForRecord(), id, "Secret", null, at, at, null,
            """{"kind":"$kind"}""", kind.takeIf { watering })
    }

    @Test fun comparisonCountsOnlyExplicitlySharedHistoriesAndClipsLocalDaysAtNow() {
        val zone = ZoneId.systemDefault()
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        fun start(offset: Long) = today.minusDays(offset).atStartOfDay(zone).toInstant().toEpochMilli()
        val device = phone()
        val visible = plant(site, "Visible")
        val archived = plant(site, "Archived")
        val imported = plant(site, "Imported")
        val hidden = plant(site, "Hidden")
        val foreign = plant(other, "Other")
        for (plant in listOf(archived, imported, hidden, foreign)) care(plant.id, now, true)
        with(db.recordsQueries) {
            insertStage(idForRecord(), visible.id, "growth", now - 20, now)
            insertStage(idForRecord(), archived.id, "archived", now - 20, now)
            insertJournal(idForRecord(), imported.id, "Remote", null, now, now, "{}", null, null)
            insertEntry(idForRecord(), visible.id, "Note", null, now, now, null)
        }
        with(db.sharingQueries) {
            grantHistory(device, visible.id)
            grantHistory(device, archived.id)
            grantHistory(device, imported.id)
            grantHistory(phone(), hidden.id)
        }
        care(visible.id, now + 1, true)
        care(visible.id, now, true)
        care(visible.id, start(6))
        care(visible.id, start(6) - 1, true)
        care(visible.id, start(13))
        care(visible.id, start(13) - 1)
        val query = Workspace("guestOverview")
        val week = assertNotNull(guest(query, device)?.panel)
        assertEquals("1", week.rows.single { it.label == "guestSharedActivity" }.name)
        val samples = week.rows.mapNotNull { it.dailyActivity }
        assertEquals(9, samples.size)
        assertEquals(ActivityDay("", 1, 1, 1, 2), samples.first())
        assertEquals(ActivityDay("", 1, 1, 0, 2), samples[1])
        assertEquals(ActivityDay(today.toString(), 1, 0, 1, 2), samples[2])
        assertEquals(0L, samples[3].waterings)
        assertTrue(week.rows.none { it.name == "Secret" || it.screen == "guestPlant" })
        val month = assertNotNull(guest(query.copy(id = week.only("guestOverview").id), device)?.panel)
        assertEquals("7", month.only("guestOverview").id)
        assertEquals(32, month.rows.count { it.dailyActivity != null })
        assertEquals(3L, month.rows.firstNotNullOf { it.dailyActivity }.maintenance)
        assertFailsWith<LocalFailure> { guest(query, device, other) }
        assertFailsWith<LocalFailure> { guest(query.copy(id = "90"), device) }
    }

    @Test fun exportsRefreshTheSelectedWindowAndDoNotSurviveRevocation() = runBlocking {
        val device = phone()
        val visible = plant(site, "Private plant")
        db.sharingQueries.grantHistory(device, visible.id)
        care(visible.id, now, true)
        val report = Workspace("guestOverview", "30", exportFormat = "csv", reportAsOf = "refresh", reportLocale = "fr")
        suspend fun run(request: Workspace) = connectedPanel(request, now, null) { query ->
            assertEquals(Workspace("guestOverview", request.id), query)
            assertNotNull(guest(query, device))
        }
        val csv = Base64.decode((run(report).data.single() as ExportedDocument).file.content).decodeToString()
        assertTrue(csv.contains("serverPreviousPeriod") && csv.contains("activityWaterings"))
        assertEquals(90, csv.lines().count { "dailyActivity30" in it })
        assertFalse("Private plant" in csv || "Secret" in csv || visible.id in csv)
        val pdf = assertNotNull(run(report.copy(exportFormat = "pdf", id = "7")).overviewPdf)
        assertEquals(7, pdf.pages.flatten().count { it.kind == "day" })
        assertTrue(pdf.pages.flatten().any { it.label == "serverCurrentPeriod" })
        assertEquals(422, run(report.copy(id = other)).status)
        db.sharingQueries.removeHistory(device, visible.id)
        assertFailsWith<LocalFailure> { run(report) }
        val summary = assertNotNull(run(report.copy(id = "", exportFormat = "pdf")).overviewPdf)
        assertTrue(summary.pages.flatten().none { it.kind == "day" || it.label == "guestSharedActivity" })
        db.sharingQueries.setWorkspaceAccess(0, site, device, now)
        assertEquals(404, assertFailsWith<LocalFailure> { run(report.copy(id = "")) }.status)
    }
}
