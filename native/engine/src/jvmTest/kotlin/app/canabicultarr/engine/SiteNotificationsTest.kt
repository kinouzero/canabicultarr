package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.io.files.Path

class SiteNotificationsTest {
    private val work = createTempDirectory()
    private var root = Path(Files.createDirectory(work.resolve("source")).toString())
    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$root/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private fun site(name: String) = localSites(SiteRequest.Create(name), { false }, { root }, ::open).data.single()
    private fun execute(request: RecordRequest) = localCall({ false }, ::open) { db, check ->
        RecordStore(db, root, check).execute(request)
    }
    private fun plant(site: Site) = execute(CreatePlant(site.id, "Rose")).data.single() as Plant
    private fun settings(site: Site) = assertNotNull(execute(Workspace("siteNotifications", site.id)).panel)
        .fields.associate { it.key to it.value }
    private fun set(site: Site, manual: Boolean, cycle: Boolean) {
        val fields = mapOf("manual" to manual.toString(), "cycle" to cycle.toString())
        assertEquals(200, execute(Workspace("siteNotifications", site.id, save = true, values = fields)).status)
        assertEquals(fields, settings(site))
    }

    @AfterTest fun close() { work.toFile().deleteRecursively() }

    @Test fun siteChoicesFilterDeliveryByReminderOriginWithoutChangingTheCalendar() {
        val north = site("North")
        val south = site("South")
        val menu = assertNotNull(execute(Workspace("site", north.id)).panel)
        assertEquals(north.id, menu.rows.single { it.screen == "siteNotifications" }.id)
        assertEquals(mapOf("manual" to "true", "cycle" to "true"), settings(north))
        val first = plant(north)
        val second = plant(south)
        val due = second.createdAt + STAGE_DAY_MS
        fun cycle(plant: Plant) = execute(RecordStage(plant.id, "growth", dueAt = due, reminderLabel = "Check")).data.single().id
        fun manual(plant: Plant) = execute(AddReminder(plant.id, "Check", due)).data.single().id
        val northCycle = cycle(first)
        val northManual = manual(first)
        val southCycle = cycle(second)
        val southManual = manual(second)
        val delivery = Agenda(notificationsOnly = true)
        val agenda = Agenda(dayStarts = listOf(due, due + STAGE_DAY_MS))
        val original = execute(agenda)
        val past = execute(Agenda(history = true))
        assertEquals(listOf(4L), original.dayCounts)
        assertEquals(original.data, execute(delivery).data)

        set(north, manual = false, cycle = true)
        set(south, manual = true, cycle = false)
        assertEquals(setOf(northCycle, southManual), execute(delivery).data.map { it.id }.toSet())
        assertEquals(northCycle, execute(delivery.copy(siteId = north.id)).data.single().id)
        assertTrue(execute(delivery.copy(until = due)).data.isEmpty())
        assertEquals(original, execute(agenda))
        assertEquals(past, execute(Agenda(history = true)))
        assertEquals(setOf(northCycle, northManual), execute(Reminders(first.id)).data.map { it.id }.toSet())

        set(south, manual = true, cycle = true)
        assertEquals(setOf(southCycle, southManual), execute(delivery.copy(siteId = south.id)).data.map { it.id }.toSet())
        assertEquals(200, execute(CompleteReminder(northCycle)).status)
        assertTrue(execute(delivery.copy(siteId = north.id)).data.isEmpty())
    }

    @Test fun suppressedRowsDoNotConsumeDeliveryPageSlots() {
        val muted = site("Muted")
        val first = plant(muted)
        val next = plant(site("Enabled"))
        repeat(24) { execute(AddReminder(first.id, "Muted", it + 1L)) }
        val allowed = List(21) { execute(AddReminder(next.id, "Allowed", it + 100L)).data.single().id }
        set(muted, manual = false, cycle = false)
        val delivery = Agenda(notificationsOnly = true)
        val page = execute(delivery)
        assertTrue(page.hasNext)
        assertEquals(allowed.take(20), page.data.map { it.id })
        val last = execute(delivery.copy(page = 2))
        assertFalse(last.hasNext)
        assertEquals(allowed.last(), last.data.single().id)
        assertTrue(execute(Agenda()).data.all { (it as ScheduledReminder).plantId == first.id })
    }

    @Test fun rejectsInvalidNotificationRequestsAndDoesNotTransferDeviceSettingsInBackups() {
        val site = site("South")
        val reminder = execute(AddReminder(plant(site).id, "Task", STAGE_DAY_MS)).data.single()
        set(site, manual = false, cycle = false)
        val delivery = Agenda(notificationsOnly = true)
        assertEquals(422, execute(delivery.copy(history = true)).status)
        assertEquals(422, execute(delivery.copy(dayStarts = listOf(0L, STAGE_DAY_MS))).status)
        assertEquals(404, execute(Workspace("siteNotifications", idForRecord())).status)
        assertEquals(422, execute(Workspace("siteNotifications", site.id, save = true,
            values = mapOf("cycle" to "true", "manual" to "1"))).status)
        assertTrue(execute(delivery).data.isEmpty())

        val file = Path(work.resolve("profile.cana").toString())
        val exported = BackupRequest("export").execute(root, file, ::open) { false }
        assertNull(exported.error)
        root = Path(Files.createDirectory(work.resolve("target")).toString())
        assertEquals(exported, BackupRequest("restore").execute(root, file, ::open) { false })
        assertEquals(mapOf("manual" to "true", "cycle" to "true"), settings(site))
        assertEquals(reminder.id, execute(delivery).data.single().id)
    }
}
