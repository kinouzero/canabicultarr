package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.test.*

class GuestChannelHistoryTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val now = 1_798_500_000_000L
    private val site = idForRecord()
    private val asset = idForRecord()
    private val channel = idForRecord()
    private val hour = 3_600_000L
    private val q = db.workspaceQueries

    init {
        db.siteQueries.insertSite(site, "Shared", "shared", "2026-01-01T00:00:00Z")
        q.insertAsset(asset, site, null, "Station", "sensor", 1)
        q.insertChannel(channel, asset, "Air", "temperature", "°C", null, null, 1, null)
    }

    @AfterTest fun close() = driver.close()

    private fun read(request: Workspace, allowed: Boolean = true) = db.transactionWithResult {
        val controller = WorkspaceController(db, request, now, PlantBrowser(db) {}, RecordStore(db, null, now) {}, {})
        assertNotNull(controller.guestMonitoring(site, allowed))
    }

    private fun sample(at: Long, value: Double, plant: String? = null) =
        q.recordReading(idForRecord(), channel, plant, at, at, value, "manual", "good")

    @Test fun hourlyMeansCoverTheWholePeriodAndPreserveZeroAndMissingSlots() {
        sample(now - 25 * hour, -10.0)
        sample(now - 24 * hour, 0.0)
        sample(now - 15 * hour, 2.0)
        sample(now - 15 * hour + 501, 6.0)
        repeat(21) { sample(now - it, 8.0) }
        val period = read(Workspace("guestReadingPeriods", channel)).panel!!.rows.single { it.label == "serverTrendDay" }
        val request = Workspace(period.screen, period.id)
        val first = read(request)
        assertTrue(first.hasNext)
        val panel = assertNotNull(first.panel)
        assertFalse(panel.canExport)
        val trend = assertNotNull(panel.rows.single { it.label == "serverHourlyTrend" }.readingTrend)
        assertEquals(24, trend.size)
        assertEquals(0.0, trend.first())
        assertNull(trend[1])
        assertEquals(0.5, trend[9])
        assertEquals(1.0, trend.last())
        assertEquals("24", panel.rows.single { it.label == "measurements" }.name)
        val tail = read(request.copy(page = 2))
        assertFalse(tail.hasNext)
        assertTrue(tail.panel!!.rows.none { it.readingTrend != null })
        assertEquals(listOf("8 °C", "6 °C", "2 °C", "0 °C"), tail.panel.rows.map { it.name })
    }

    @Test fun reassignmentAndGuestRestrictionsApplyToValuesStatsAndTrendTogether() {
        sample(now - 500, 99.0)
        val plant = PlantBrowser(db) {}.create(RecordRequest.CreatePlant(site, "Rose", "First"), now - 400).data.single()
        q.updateAsset(plant.id, "Station", "sensor", 1, asset)
        sample(now - 100, 4.0, plant.id)
        val request = Workspace("guestReadings", channel)
        val rows = read(request).panel!!.rows
        assertEquals("1", rows.single { it.label == "measurements" }.name)
        assertEquals("4 °C", rows.single { it.label == "maximum" }.name)
        assertEquals(listOf<Double?>(0.5), rows.single { it.readingTrend != null }.readingTrend)
        assertTrue(rows.none { it.name.contains("99") || it.id.contains(plant.id) })
        assertFailsWith<LocalFailure> { read(request, allowed = false) }
        assertFailsWith<LocalFailure> { read(request.copy(save = true)) }
        val empty = read(Workspace("guestReadingReport", "$channel:2025-01-01..2025-01-02")).panel!!
        assertTrue(empty.rows.any { it.label == "serverNoSamples" })
        assertTrue(empty.rows.none { it.readingTrend != null })
    }
}
