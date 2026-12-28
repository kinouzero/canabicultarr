package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class WorkspaceRetentionTest {
    private val root = createTempDirectory()
    private val path = ProfileKey.Default.directory(root.toString())
    private val time = 1_800_000_000_000L
    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private fun site(name: String) = localSites(SiteRequest.Create(name), { false }, { path }, ::open).data.single()
    private val home = site("Home")
    private val other = site("Outside")

    @AfterTest fun cleanUp() { root.toFile().deleteRecursively() }

    private fun run(request: Workspace, at: Long = time, cancel: (ProfileDatabase) -> Boolean = { false }) =
        localCall({ false }, ::open) { db, _ ->
            RecordStore(db, path, at) { if (cancel(db)) throw kotlin.coroutines.cancellation.CancellationException() }
                .execute(request)
        }

    private fun options() = assertNotNull(run(Workspace("localRetention", home.id)).panel).rows
        .filter { it.screen == "purgeLocalReadings" }

    private fun confirm(row: Row, checked: Boolean = true) =
        Workspace(row.screen, row.id, save = true, values = mapOf("confirm" to checked.toString()))

    private fun populate(extra: Int = 0) {
        open().use { driver ->
            val db = ProfileDatabase(driver)
            val q = db.workspaceQueries
            db.transaction {
                for (site in listOf(home, other)) {
                    q.insertAsset(site.id, site.id, null, "Room", "sensor", 1)
                    q.insertChannel(site.id, site.id, "Air", "temperature", "°C", null, 25.0, 1, null)
                    val old = time - 400 * STAGE_DAY_MS
                    q.recordReading(site.id, site.id, null, old, old, 27.0, "manual", "good")
                    q.acknowledge(site.id, old + 1)
                    q.recordReading(idForRecord(), site.id, null, old + 1, old + 1, 21.0, "manual", "good")
                }
                repeat(extra) { i ->
                    val at = time - 90 * STAGE_DAY_MS + i
                    q.recordReading(idForRecord(), home.id, null, at, at, 21.0, "manual", "good")
                }
            }
        }
    }

    private fun history(channel: String) = open().use { driver ->
        ProfileDatabase(driver).workspaceQueries.historyData(channel, 0, time, 2000, 0).executeAsList()
    }

    @Test fun siteScopeConfirmationAndLastReadingArePreserved() {
        populate()
        val before = history(other.id)
        val option = options().last()
        assertEquals("1", option.detail)
        val preview = assertNotNull(run(Workspace(option.screen, option.id)).panel)
        assertEquals("1", preview.rows.single { it.label == "retentionReceipts" }.detail)
        assertEquals("false", preview.fields.single().value)
        assertEquals(422, run(confirm(option, false)).status)
        assertEquals(409, run(confirm(option), time + 16 * 60_000).status)
        assertEquals(2, history(home.id).size)
        assertEquals(200, run(confirm(option)).status)
        assertEquals(21.0, history(home.id).single().value_)
        assertEquals(before, history(other.id))
        assertEquals(409, run(confirm(option)).status)
        val empty = options().first()
        assertTrue(run(Workspace(empty.screen, empty.id)).panel!!.action.isEmpty())
        assertEquals(422, run(confirm(empty)).status)
        open().use { driver ->
            val db = ProfileDatabase(driver)
            assertEquals(1L, db.backupQueries.totals(::BackupTotals).executeAsOne().acknowledgments)
            assertFailsWith<LocalFailure> {
                db.guestWorkspace(RemoteSite(home.id, home.name), idForRecord(), confirm(option), time)
            }
        }
    }

    @Test fun previewIsBoundToTheEligibleReadingsAndTheCutoffIsExclusive() {
        populate(2)
        val initial = options()
        // The latest sample is now recent, so both 400-day-old readings are eligible.
        assertEquals(listOf("3", "2", "2"), initial.map { it.detail })
        val at = time - 90 * STAGE_DAY_MS - 1
        open().use { driver ->
            ProfileDatabase(driver).workspaceQueries.recordReading(idForRecord(), home.id, null, at, at, 22.0, "manual", "good")
        }
        assertEquals("retentionChanged", run(confirm(initial[1])).error)
        assertEquals(5, history(home.id).size)
        assertEquals(200, run(confirm(options()[1]), time + 3000).status)
        assertEquals(listOf(at + 2, at + 1), history(home.id).map { it.measured_at })
    }

    @Test fun aNewerReadingFromAPreviousAssignmentDoesNotDisplaceTheCurrentOne() {
        populate()
        val plant = localCall({ false }, ::open) { db, check ->
            RecordStore(db, path, check).execute(RecordRequest.CreatePlant(home.id, "Rose"))
        }.data.single()
        val old = time - 200 * STAGE_DAY_MS
        val previous = idForRecord()
        open().use { driver ->
            ProfileDatabase(driver).workspaceQueries.recordReading(previous, home.id, plant.id, old, old, 27.0, "manual", "good")
        }
        val option = options().first()
        assertEquals("2", option.detail)
        open().use { driver -> ProfileDatabase(driver).workspaceQueries.acknowledge(previous, old + 1) }
        assertEquals("retentionChanged", run(confirm(option)).error)
        assertEquals(200, run(confirm(options().first())).status)
        val current = history(home.id).single()
        assertNull(current.plant_id)
        assertEquals(21.0, current.value_)
    }

    @Test fun cancellationBetweenDeletionBatchesRollsBackReadingsAndAcknowledgments() {
        populate(1100)
        val original = history(home.id)
        val request = confirm(options().first())
        val result = run(request) { db ->
            db.backupQueries.totals(::BackupTotals).executeAsOne().acknowledgments < 2
        }
        assertEquals(499, result.status)
        assertEquals(original, history(home.id))
        assertEquals(200, run(request).status)
        assertEquals(1, history(home.id).size)
    }
}
