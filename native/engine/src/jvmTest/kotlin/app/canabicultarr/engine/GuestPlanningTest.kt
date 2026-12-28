package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.time.LocalDate
import java.time.ZoneId
import java.util.Properties
import kotlin.test.*

class GuestPlanningTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val plants = PlantBrowser(db) {}
    private val site = idForRecord()
    private val other = idForRecord()
    private val device = idForRecord()
    private val day = "2026-03-29"
    private val now = midnight(day) + 12 * 3_600_000L

    private fun midnight(date: String) = LocalDate.parse(date).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    init {
        db.siteQueries.insertSite(site, "Shared", "shared", "2026-01-01T00:00:00Z")
        db.siteQueries.insertSite(other, "Private", "private", "2026-01-01T00:00:00Z")
        with(db.sharingQueries) {
            invite(device, site, "pending", now + 100, 1)
            redeem("Tablet", device, now + 1000, device, site, "pending", now)
            setWorkspaceAccess(1, site, device, now)
        }
    }

    @AfterTest fun close() = driver.close()

    private fun deadline(name: String, due: Long, parent: String = site): String {
        val start = now - 20 * STAGE_DAY_MS
        val plant = plants.create(CreatePlant(parent, "Rose", name), start - 1).data.single() as Plant
        val stage = idForRecord()
        db.recordsQueries.insertStage(stage, plant.id, "growth", start, start)
        db.recordsQueries.insertReminder(stage, plant.id, "Next", due, start)
        return plant.id
    }

    private fun read(query: Workspace, location: String = site) = db.transactionWithResult {
        val controller = WorkspaceController(db, query, now, plants, RecordStore(db, null, now) {}, {})
        assertNotNull(controller.guestReminders(location, device))
    }

    private fun RecordResult.rows() = assertNotNull(panel).rows
    private fun Row.open() = read(Workspace(screen, id)).rows()

    @Test fun weeksAndMonthsOpenOnlyCurrentCycleDeadlinesInTheSharedSite() {
        val start = midnight(day)
        val end = midnight("2026-03-30")
        val early = deadline("Early", start)
        val late = deadline("Late", end - 1)
        val tomorrow = deadline("Monday", end)
        deadline("Private", now, other)
        val archived = deadline("Archived", now)
        db.recordsQueries.insertStage(idForRecord(), archived, "archived", now, now)
        db.recordsQueries.insertReminder(idForRecord(), early, "Private note", now, now - 1)
        val week = read(Workspace("guestReminders")).rows().single { it.label == "connectedCalendar" }.open()
        val days = week.filter { it.screen == "guestPlanningDay" }
        assertEquals(7, days.size)
        assertEquals("2026-03-23", days.first().id)
        assertEquals(day, days.last().id)
        assertEquals("2", days.last().detail)
        assertEquals("2026-03-16", week.single { it.label == "previousPeriod" }.id)
        val month = week.single { it.label == "month" }.open()
        assertEquals(31, month.count { it.screen == "guestPlanningDay" })
        assertEquals("2026-04-01", month.single { it.label == "nextPeriod" }.id)
        val plan = days.last().open()
        val entries = plan.filter { it.screen == "guestPlant" }
        assertEquals(listOf(early, late), entries.map { it.id })
        assertEquals(listOf(true, false), entries.map { it.warning })
        assertTrue(entries.all { it.badge == "growth" && it.detail == "Next" })
        val next = plan.single { it.label == "nextPeriod" }.open()
        assertEquals(tomorrow, next.single { it.screen == "guestPlant" }.id)
    }

    @Test fun dailySearchIsPagedAndAccessIsCheckedOnEveryRequest() {
        val ids = (0..20).map { deadline("Daily $it", now + it) }
        deadline("Other", now)
        val query = Workspace("guestPlanningDay", day, search = "DAILY")
        val first = read(query)
        assertTrue(first.hasNext)
        val second = read(query.copy(page = 2))
        assertFalse(second.hasNext)
        assertEquals(ids, (first.rows() + second.rows()).filter { it.screen == "guestPlant" }.map { it.id })
        for (invalid in listOf("2026-02-29", "0000-01-01", "9999-12-31")) {
            assertEquals(422, assertFailsWith<LocalFailure> { read(query.copy(id = invalid)) }.status)
        }
        assertFailsWith<LocalFailure> { read(query.copy(save = true)) }
        assertFailsWith<LocalFailure> { read(query, other) }
        db.sharingQueries.setWorkspaceAccess(0, site, device, now)
        assertFailsWith<LocalFailure> { read(query.copy(page = 2)) }
    }
}
