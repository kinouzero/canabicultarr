package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class WorkspaceComparisonTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val q = db.workspaceQueries
    private val root = createTempDirectory()
    private val store = RecordStore(db, ProfileKey.Default.directory(root.toString())) {}
    private val now = 1_798_500_000_000L

    init {
        for (site in listOf("south", "north")) {
            db.siteQueries.insertSite(site, site, site, "2026-01-01T00:00:00Z")
            q.insertAsset(site, site, null, "Probe", "sensor", 1)
        }
    }

    @AfterTest fun close() {
        driver.close()
        root.toFile().deleteRecursively()
    }

    private fun channel(name: String, kind: String = "air_humidity", unit: String = "%", asset: String = "south",
        enabled: Long = 1) = q.insertChannel(name, asset, name, kind, unit, null, null, enabled, null)

    private fun panel(screen: String, id: String, page: Int = 1, search: String = "") =
        WorkspaceController(db, Workspace(screen, id, page, search), now, PlantBrowser(db) {}, store, {}).execute()

    @Test fun comparisonKeepsOnlyEnabledPeersOfTheSameSiteKindAndUnit() {
        channel("A")
        channel("B")
        channel("battery", kind = "battery")
        channel("fraction", unit = "ratio")
        channel("private", asset = "north")
        channel("offline", enabled = 0)
        q.insertAsset("retired", "south", null, "Old probe", "sensor", 0)
        channel("removed", asset = "retired")
        val group = panel("comparisons", "south").panel!!.rows.single()
        assertEquals("compare", group.screen)
        assertEquals("2", group.detail)
        val rows = panel(group.screen, group.id).panel!!.rows
        assertEquals(listOf("A", "B"), rows.map { it.id })
        assertTrue(rows.all { it.badge == "waitingForValue" })
        assertTrue(panel("channel", "A").panel!!.rows.any { it.screen == "compare" })
        assertFalse(panel("channel", "battery").panel!!.rows.any { it.screen == "compare" })
        assertEquals(404, assertFailsWith<LocalFailure> { panel("compare", "offline") }.status)
    }

    @Test fun trendsAreBoundedToCurrentAssignmentAndFollowTheVisiblePage() {
        val former = store.execute(CreatePlant("south", "Rose")).data.single().id
        for (i in 0..20) channel("probe-" + i.toString().padStart(2, '0'))
        val last = "probe-20"
        for (i in 1L..16) {
            q.recordReading(idForRecord(), last, null, now - 20 + i, now, i.toDouble(), "manual", "good")
        }
        q.recordReading(idForRecord(), last, former, now, now, 999.0, "manual", "good")
        val first = panel("compare", last)
        assertTrue(first.hasNext)
        assertEquals(20, first.panel!!.rows.size)
        val second = panel("compare", last, page = 2)
        assertFalse(second.hasNext)
        val row = second.panel!!.rows.single { it.screen == "readings" }
        assertEquals(now - 4, row.at)
        assertTrue(row.detail.endsWith("5 → 16 %"))
        assertEquals(row, panel("compare", last, search = "PROBE-20").panel!!.rows.single { it.id == last })
    }

    @Test fun staleFilterIncludesMissingReadingsAndExcludesTheExactBoundary() {
        val cutoff = now - 86_400_000
        channel("waiting")
        channel("old")
        channel("recent")
        q.recordReading(idForRecord(), "old", null, cutoff - 1, now, 45.0, "manual", "good")
        q.recordReading(idForRecord(), "recent", null, cutoff, now, 44.0, "manual", "good")
        val stale = panel("staleMeasurements", "south").panel!!.rows
        assertEquals(listOf("waitingForValue", "staleReading"), stale.map { it.badge })
        assertTrue(stale.last().warning)
        assertEquals("old", panel("staleMeasurements", "south", search = "OLD").panel!!.rows.single().id)
    }
}
