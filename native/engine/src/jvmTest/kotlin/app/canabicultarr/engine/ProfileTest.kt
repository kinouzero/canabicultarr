package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.db.AfterVersion
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.sql.DriverManager
import java.util.Base64
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.uuid.Uuid
import kotlinx.io.files.Path

class ProfileTest {

    @Test fun migrationKeepsPairedManagersWithoutGrantingNewPrivileges() {
        val site = idForRecord()
        val device = idForRecord()
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 50)
            driver.execute(null, "PRAGMA user_version=50", 0)
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite(site, "Garden", "garden", "2026-01-01T00:00:00Z")
            db.sharingQueries.invite(device, site, "pending", 100, 1)
            db.sharingQueries.redeem("Tablet", "paired", 500, device, site, "pending", 10)
            db.sharingQueries.setWorkspaceAccess(1, site, device, 20)
        }
        local.open().use { driver ->
            val db = ProfileDatabase(driver)
            assertEquals(1L, db.sharingQueries.authorized(site, "paired", 30).executeAsOne().share_workspace)
            assertTrue(db.guestPrivileges(site, device, 30).isEmpty())
        }
    }

    @Test fun upgradingFromVersion47PreservesExistingThresholdsAndAcknowledgments() {
        val site = idForRecord()
        val asset = idForRecord()
        val channel = idForRecord()
        val reviewed = idForRecord()
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 47)
            driver.execute(null, "PRAGMA user_version=47", 0)
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite(site, "Garden", "garden", "2026-01-01T00:00:00Z")
            val q = db.workspaceQueries
            q.insertAsset(asset, site, null, "Room", "sensor", 1)
            val receipt = idForRecord()
            for (key in listOf(channel, reviewed)) {
                q.insertChannel(key, asset, key.take(8), "temperature", "°C", null, 25.0, 1, null)
                q.recordReading(if (key == reviewed) receipt else idForRecord(), key, null, 1000, 1000, 26.0, "manual", "good")
            }
            q.acknowledge(receipt, 2000)
        }
        fun panel(screen: String, key: String) = assertNotNull(local.run(Workspace(screen, key)).panel)
        assertEquals(channel, panel("alerts", site).rows.single().id)
        assertTrue(panel("channel", reviewed).rows.any { it.label == "acknowledged" })
        assertTrue(panel("siteNotifications", site).fields.all { it.value == "true" })
        assertEquals("", panel("channelAlertPolicy", channel).fields.single { it.key == "missingMinutes" }.value)
    }

    @Test fun upgradingFromVersion46KeepsStrainsAvailableAndNameOnlyMeasurementTypesReadable() {
        val strain = idForRecord()
        val type = idForRecord()
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 46)
            driver.execute(null, "PRAGMA user_version=46", 0)
            val db = ProfileDatabase(driver)
            db.recordsQueries.insertStrain(strain, "Rose", "rose", 1)
            db.workspaceQueries.insertPreset(type, "measureTypes", "Tank", "tank", "")
        }
        assertEquals(strain, local.run(Strains()).data.single().id)
        assertTrue(assertNotNull(local.run(Workspace("archivedStrains")).panel).rows.isEmpty())
        val catalog = assertNotNull(local.run(Workspace("measureTypes")).panel)
        assertEquals("Tank", catalog.rows.single { it.id == type }.name)
        val editor = assertNotNull(local.run(Workspace("measureType", type)).panel)
        assertTrue(editor.fields.single { it.key == "unit" }.value.isEmpty())
    }

    @Test fun previousJournalsKeepTheLastWateringTypeAcrossMigrationIncludingUnknownServerChoices() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 39)
            driver.execute(null, "PRAGMA user_version=39", 0)
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite("site", "North", "north", "2026-01-01T00:00:00Z")
            db.recordsQueries.insertStrain("rose", "Rose", "rose", 1)
            fun insert(plant: String, date: Long, care: LocalCare? = null, action: PlantAction? = null) {
                val json = kotlinx.serialization.json.Json
                driver.execute(null, """
                    INSERT INTO journal_entry(id, plant_id, note, occurred_at, created_at, server_action, local_care)
                    VALUES (?, ?, 'Watering', ?, ?, ?, ?)
                """.trimIndent(), 6) {
                    bindString(0, care?.requestId ?: idForRecord())
                    bindString(1, plant)
                    bindLong(2, date)
                    bindLong(3, date)
                    bindString(4, action?.let { json.encodeToString(it) })
                    bindString(5, care?.let { json.encodeToString(it) })
                }
            }
            for (plant in listOf("local", "remote", "unknown")) {
                db.recordsQueries.insertPlant(plant, "site", "rose", plant, 1)
                db.recordsQueries.insertStage(idForRecord(), plant, "growth", 1, 1)
                insert(plant, 2, LocalCare(idForRecord(), "wateringPlain", "Water", "1"))
                insert(plant, 4, LocalCare(idForRecord(), "maintenance", "Care", "wateringWithFertilizer"))
            }
            insert("remote", 3, action = PlantAction("watered", "growth", false, withFertilizer = true))
            insert("unknown", 3, action = PlantAction("watered", "growth", false))
        }
        assertEquals("wateringNextFertilizer", local.run(Entries("local")).wateringHint)
        assertEquals("wateringNextPlain", local.run(Entries("remote")).wateringHint)
        val unknown = local.run(Entries("unknown"))
        assertEquals(200, unknown.status)
        assertTrue(unknown.wateringHint.isEmpty() && unknown.wateringPreferred.isEmpty())
    }

    @Test fun upgradingStockKeepsTheEntireBalanceAtThePreviouslySelectedPlace() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 33)
            driver.execute(null, "PRAGMA user_version=33", 0)
            val db = ProfileDatabase(driver)
            db.workspaceQueries.insertPreset("old", "places", "Shelf", "shelf", "")
            db.recordsQueries.insertItem("box", "Parts", "pcs", 0, 1)
            db.recordsQueries.insertMovement("in", "box", 5, 1)
            db.recordsQueries.setBalance(5, "box")
            // Use the v33 shape before the migration adds pot capacity.
            driver.execute(null, "INSERT INTO item_settings VALUES ('box', 'stockGeneral', 'old', 0)", 0)
        }
        val rows = assertNotNull(local.run(Workspace("stockPlaces", "box")).panel).rows
        assertEquals("5 pcs", rows.single { it.name == "Shelf" }.detail)
        assertEquals("0 pcs", rows.single { it.label == "stockUnassigned" }.detail)
        assertEquals(1, local.run(Movements("box")).data.size)
    }

    private val root = createTempDirectory()
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )
    private val local = Profile(ProfileKey.Default)

    @AfterTest fun removeProfile() {
        root.toFile().deleteRecursively()
    }

    private inner class Profile(key: ProfileKey) {
        val path = key.directory(root.toString())
        val url = "jdbc:sqlite:$path/profile.sqlite"
        fun open() = JdbcSqliteDriver(url, Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
        fun site(name: String = "South") = localSites(SiteRequest.Create(name), { false }, { path }, ::open).data.single()
        fun run(request: RecordRequest, bytes: ByteArray? = null, cancel: () -> Boolean = { false }) =
            localCall(cancel, ::open) { db, check -> RecordStore(db, path, check).execute(request, bytes) }

        fun plant(site: Site) = run(CreatePlant(site.id, "Rose", "A")).data.single() as Plant
    }

    @Test
    fun calendarUsesLocalDayBoundariesAndCountsTheFullRangeEvenOnAFilteredPage() {
        val plant = local.plant(local.site())
        val hour = 3_600_000L
        val days = listOf(1L, 24L, 48L, 73L, 97L).map { it * hour }
        val agenda = Agenda(days[1], days[2], dayStarts = days)
        assertEquals(listOf(0L), local.run(Agenda(dayStarts = listOf(-hour, hour))).dayCounts)
        for (due in listOf(days.first() - 1, days.first(), days[1] - 1, days[1], days[3], days.last())) {
            local.run(AddReminder(plant.id, "Task", due))
        }
        repeat(20) { local.run(AddReminder(plant.id, "Task", days[1])) }
        val first = local.run(agenda)
        assertTrue(first.hasNext)
        assertEquals(20, first.data.size)
        assertEquals(listOf(2L, 21L, 0L, 1L), first.dayCounts)
        val last = local.run(agenda.copy(page = 2))
        assertEquals(first.dayCounts, last.dayCounts)
        local.run(CompleteReminder(last.data.single().id))
        assertEquals(listOf(2L, 20L, 0L, 1L), local.run(agenda).dayCounts)
        assertTrue(local.run(Agenda()).dayCounts.isEmpty())
        for (invalid in listOf(days.reversed(), days + days.last(), List(44) { it * hour }, listOf(0L, 48 * hour))) {
            assertEquals(422, local.run(agenda.copy(dayStarts = invalid)).status)
        }
    }

    @Test fun agendaScopesCountsAndPagesToOneSiteForUpcomingAndHistory() {
        val north = local.site("North")
        val plant = local.plant(north)
        val other = local.plant(local.site())
        val days = listOf(0L, STAGE_DAY_MS, STAGE_DAY_MS * 2)
        local.open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                fun record(id: String, time: Long) {
                    insertReminder(idForRecord(), id, "Check", time, 0)
                    insertEntry(idForRecord(), id, "Entry", null, time, time, null)
                }
                record(plant.id, days[1] - 1)
                record(plant.id, days[1] + 1)
                // Another site fills the first page in either sort direction.
                repeat(20) {
                    record(other.id, days[1])
                    record(other.id, days[1] + 2)
                }
            }
        }
        for (history in listOf(false, true)) {
            val request = Agenda(days[1], days[2], dayStarts = days, history = history)
            val all = local.run(request)
            assertTrue(all.hasNext)
            assertEquals(listOf(1L, 41L), all.dayCounts)
            val scoped = local.run(request.copy(siteId = north.id))
            assertEquals(listOf(1L, 1L), scoped.dayCounts)
            assertEquals(plant.id, (scoped.data.single() as ScheduledReminder).plantId)
            assertFalse(scoped.hasNext)
            val next = local.run(request.copy(siteId = other.siteId, page = 2))
            assertEquals(listOf(0L, 40L), next.dayCounts)
            assertEquals(20, next.data.size)
            assertTrue(next.data.all { (it as ScheduledReminder).plantId == other.id })
            assertFalse(next.hasNext)
            assertEquals(404, local.run(request.copy(siteId = idForRecord())).status)
        }
    }

    @Test fun activityHistoryUsesActualTimesAndOnlyCountsEachOperationOnce() {
        val plant = local.plant(local.site())
        val days = listOf(1L, 24L, 49L, 73L).map { it * 3_600_000L }
        val agenda = Agenda(dayStarts = days, history = true)
        val pending = local.run(AddReminder(plant.id, "Pending", days[1])).data.single()
        local.open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                val stage = idForRecord()
                insertStage(stage, plant.id, "growth", days.first(), days.first())
                insertReminder(stage, plant.id, "Stage deadline", days[1], days.first())
                completeReminder(days[2], stage)
                val imported = idForRecord()
                insertStage(imported, plant.id, "flowering", days[1], days[1])
                insertEntry(imported, plant.id, "Moved", null, days[1], days[1],
                    PlantAction("repot_flowering", "flowering", true))
                val care = LocalCare(idForRecord(), "maintenance", "Care", "Check soil")
                insertEntry(care.requestId, plant.id, care.caption(emptyMap(), ""), null, days[1] + 1, days[2], null, care)
                insertEntry(idForRecord(), plant.id, "Morning", null, days[1] + 2, days[2],
                    PlantAction("watered", "flowering", false, liters = "2", withFertilizer = false))
                val task = idForRecord()
                insertReminder(task, plant.id, "Watch", days[1], days.first())
                completeReminder(days[2], task)
                insertEntry(idForRecord(), plant.id, "Next period", null, days.last(), days.last(), null)
            }
        }
        val response = local.run(agenda)
        assertEquals(listOf(1L, 3L, 1L), response.dayCounts)
        val rows = response.data.map { it as ScheduledReminder }
        assertEquals(listOf("agendaCompleted", "wateringPlain", "maintenance", "plantEvent_repot_flowering", "growth"),
            rows.map { it.activityKey })
        assertEquals(listOf("Watch", "2 L · Morning", "Check soil", "Moved", ""), rows.map { it.label })
        val entries = local.run(Entries(plant.id)).data.filterIsInstance<JournalEntry>()
        assertEquals(listOf("plantEvent_commented", "wateringPlain", "maintenance", "plantEvent_repot_flowering"),
            entries.map { it.journalTitleKey })
        assertEquals(listOf("Next period", "2 L · Morning", "Check soil", "Moved"), entries.map { it.journalText ?: it.note })
        assertEquals("Morning", entries[1].note)
        assertTrue(rows.all { it.plantName == "A" && it.strain == "Rose" && it.siteName == "South" })
        assertEquals(days[2], rows.first().dueAt)
        assertEquals(404, local.run(CompleteReminder(rows.first().id)).status)
        val upcoming = local.run(agenda.copy(history = false))
        assertEquals(pending.id, upcoming.data.single().id)
        assertEquals(listOf(0L, 1L, 0L), upcoming.dayCounts)
    }

    @Test fun activityHistoryPagesTiedDatesWithoutLosingCountsOrIncludingOtherDays() {
        val plant = local.plant(local.site())
        val days = listOf(0L, STAGE_DAY_MS, STAGE_DAY_MS * 2)
        val agenda = Agenda(days[1], days[2], dayStarts = days, history = true)
        val ids = List(21) { idForRecord() }
        local.open().use { driver ->
            with(ProfileDatabase(driver).recordsQueries) {
                insertEntry(idForRecord(), plant.id, "Previous", null, days[1] - 1, days[1], null)
                ids.forEach { insertEntry(it, plant.id, "Entry", null, days[1], days[1], null) }
            }
        }
        val first = local.run(agenda)
        val second = local.run(agenda.copy(page = 2))
        assertTrue(first.hasNext)
        assertFalse(second.hasNext)
        assertEquals(listOf(1L, 21L), first.dayCounts)
        assertEquals(first.dayCounts, second.dayCounts)
        assertEquals(ids.sortedDescending().map { "entry:$it" }, (first.data + second.data).map { it.id })

        val recent = local.run(Entries(plant.id))
        val older = local.run(Entries(plant.id, page = 2))
        assertTrue(recent.hasNext)
        assertFalse(older.hasNext)
        val journal = (recent.data + older.data).filterIsInstance<JournalEntry>()
        assertEquals(ids.size + 1, journal.size)
        assertEquals(ids.toSet(), journal.dropLast(1).map { it.id }.toSet())
        assertEquals("Previous", journal.last().note)
        assertTrue(local.run(agenda.copy(from = days.last(), until = null)).data.isEmpty())
    }

    @Test
    fun reminderOriginFollowsTheRecordAcrossTiesEditsAndCompletion() {
        val site = local.site()
        val plant = local.plant(site)
        val due = plant.createdAt + 86_400_000
        val cycle = local.run(RecordStage(plant.id, "growth", dueAt = due, reminderLabel = "Check")).data.single()
        val manual = local.run(AddReminder(plant.id, "Check", due)).data.single()

        fun checkSources(expected: Map<String, String?>) {
            val tasks = local.run(Reminders(plant.id)).data.filterIsInstance<Reminder>()
            val agenda = local.run(Agenda()).data.filterIsInstance<ScheduledReminder>()
            assertEquals(expected, tasks.associate { it.id to it.reminderStage })
            assertEquals(expected, agenda.associate { it.id to it.reminderStage })
            assertEquals(tasks.map { it.id }, agenda.map { it.id })
            val row = local.run(Plants(site.id, sort = "due", groupByLocation = true)).data.single() as Plant
            assertEquals(row, local.run(GetPlant(plant.id)).data.single())
            assertEquals(tasks.firstOrNull()?.dueAt, row.nextDueAt)
            assertEquals(tasks.firstOrNull()?.label, row.nextReminder)
            assertEquals(tasks.firstOrNull()?.reminderStage, row.nextReminderStage)
            assertEquals(tasks.firstOrNull()?.id == cycle.id, row.sameReminderAsStage)
        }

        val both = mapOf(cycle.id to "growth", manual.id to null)
        checkSources(both)
        assertEquals(200, local.run(UpdateReminder(manual.id, "Check", due - 1)).status)
        checkSources(both)
        assertEquals(200, local.run(UpdateReminder(cycle.id, "Review", due - 2)).status)
        checkSources(both)
        local.run(RecordStage(plant.id, "flowering"))
        checkSources(mapOf(manual.id to null))
        local.run(CompleteReminder(manual.id))
        checkSources(emptyMap())
        val history = local.run(Agenda(history = true)).data.filterIsInstance<ScheduledReminder>()
        assertTrue(history.isNotEmpty())
        assertTrue(history.all { it.activityKey != null && it.reminderStage == null })
    }

    @Test fun bulkChangesStayWithinTheSiteAndRollBackOnCancellation() {
        val site = local.site()
        val ids = local.run(CreatePlant(site.id, "Rose", quantity = 4)).data.map { it.id }
        val selection = BatchPlants(site.id, ids, "move", "Room", "Shelf")
        assertEquals(409, local.run(selection.copy(siteId = "other")).status)
        assertEquals(409, local.run(selection.copy(plantIds = ids + "absent")).status)
        assertEquals(422, local.run(selection.copy(plantIds = ids + ids.first())).status)
        var calls = 0
        assertEquals(499, local.run(selection, cancel = { ++calls == 5 }).status)
        assertTrue(local.run(Plants(site.id)).data.all { (it as Plant).room == null })
        assertEquals(200, local.run(selection).status)
        assertTrue(local.run(Plants(site.id)).data.all { (it as Plant).zone == "Shelf" })
        val stages = BatchPlants(site.id, ids, "stage", stage = "growth")
        assertEquals(200, local.run(stages).status)
        assertEquals(200, local.run(stages).status)
        assertEquals(4L, local.run(Plants(site.id)).plantCounts!!.active)
        ids.forEach { assertEquals(2, local.run(Stages(it)).data.size) }
        val reminders = BatchPlants(site.id, ids, "reminder", label = "Check", dueAt = 100)
        assertEquals(200, local.run(reminders).status)
        assertEquals(4L, local.run(Plants(site.id)).plantCounts!!.due)
        assertEquals(4, local.run(Agenda()).data.size)
        assertEquals(200, local.run(selection.copy(room = null, zone = null)).status)
        assertTrue(local.run(Plants(site.id)).data.all { (it as Plant).zone == null })
    }

    @Test fun invalidTraitsAndStaleVersionsNeverOverwriteAStrain() {
        val unknown = StrainTraits(classification = "unknown")
        for (invalid in listOf(unknown, StrainTraits(theoreticalYield = "-1"), StrainTraits(sourceUrl = "file:///tmp"),
            StrainTraits(sourceUrl = "https://user:pass@example.org"), StrainTraits(seedType = "other"))) {
            assertEquals("invalidStrain", local.run(SaveStrain("Rose", invalid)).error)
        }
        val original = local.run(SaveStrain("Rose", StrainTraits(sourceUrl = "https://example.org/"))).data.single() as Strain
        assertEquals("duplicateStrain", local.run(SaveStrain(" rose ")).error)
        val save = SaveStrain("New", original.traits, original.id, original.version)
        assertEquals(200, local.run(save).status)
        assertEquals("strainConflict", local.run(save.copy(name = "Lost")).error)
        assertEquals("New", (local.run(Strains()).data.single() as Strain).name)
    }

    @Test fun strainCatalogSortsAllMatchesAndCountsAcrossPagesEvenWhenTimestampsTie() {
        local.open().use { driver ->
            val db = ProfileDatabase(driver)
            fun insert(name: String, time: Long) =
                RecordStore(db, local.path, time) {}.execute(SaveStrain(name), null).data.single()
            insert("Outside", 50)
            for (index in 10..29) insert("Sample $index", 20)
            insert("Sample 00", 30)
            insert("Sample 99", 10)
        }
        val request = Strains(search = " SAMPLE ", sort = "recent", includeCovers = true)
        val first = local.run(request)
        val second = local.run(request.copy(page = 2))
        assertEquals(22L, first.strainCount)
        assertEquals(22L, second.strainCount)
        assertTrue(first.hasNext)
        assertFalse(second.hasNext)
        assertEquals(listOf("Sample 00") + (10..29).map { "Sample $it" } + "Sample 99",
            (first.data + second.data).map { (it as Strain).name })
        assertEquals("Sample 99", (local.run(request.copy(sort = "oldest")).data.first() as Strain).name)
        assertEquals(0L, local.run(request.copy(search = "missing")).strainCount)
        assertEquals(422, local.run(request.copy(sort = "unknown")).status)
    }

    @Test fun batchStrainsPatchesOnlySelectedTraitsAndKeepsUnchangedVersions() {
        val original = StrainTraits("indica", "regular", isTriploid = true, thc = "5%", notes = "Keep this note")
        val first = local.run(SaveStrain("Rose", original)).data.single() as Strain
        val plant = local.plant(local.site())
        val target = StrainTraits(seedType = "auto", isF1 = true, theoreticalYield = "80.5", notes = "Another note")
        val second = local.run(SaveStrain("Aster", target)).data.single() as Strain
        val excluded = local.run(SaveStrain("Iris", original)).data.single()
        val changes = StrainTraitChanges(
            classification = "", seedType = "auto", isTriploid = false, isF1 = true, thc = "  ", theoreticalYield = "80,5",
        )
        val batch = BatchStrains(mapOf(first.id to first.version, second.id to second.version), changes)
        assertEquals(200, local.run(batch).status)
        val expected = target.copy(thc = original.thc, notes = original.notes)
        assertEquals(first.copy(version = 2, traits = expected), local.run(GetStrain(first.id)).data.single())
        assertEquals(second, local.run(GetStrain(second.id)).data.single())
        assertEquals(excluded, local.run(GetStrain(excluded.id)).data.single())
        assertEquals(plant.copy(traits = expected), local.run(GetPlant(plant.id)).data.single())
    }

    @Test fun batchStrainsRejectsInvalidOrStaleSelectionsAndRollsBackInterruptedEdits() {
        val items = List(21) { local.run(SaveStrain("Item ${it + 10}")).data.single() as Strain }
        val page = local.run(Strains())
        assertTrue(page.hasNext)
        val versions = items.associate { it.id to it.version }
        val selected = versions - items.last().id
        val batch = BatchStrains(selected, StrainTraitChanges(aroma = " Mint "))
        for (invalid in listOf(
            batch.copy(versions = emptyMap()), batch.copy(versions = versions),
            batch.copy(changes = StrainTraitChanges(aroma = "  ")),
        )) assertEquals("invalidStrainBatch", local.run(invalid).error)
        assertEquals("invalidStrain", local.run(batch.copy(changes = StrainTraitChanges(sourceUrl = "file:///tmp"))).error)
        for (badSelection in listOf(selected + (items[3].id to 2L), mapOf(items[0].id to 1L, "absent" to 1L))) {
            val result = local.run(batch.copy(versions = badSelection))
            assertEquals(409, result.status)
            assertEquals("strainBatchConflict", result.error)
        }
        var checks = 0
        assertEquals(499, local.run(batch, cancel = { ++checks == 5 }).status)
        assertEquals(page.data, local.run(Strains()).data)
        assertEquals(200, local.run(batch).status)
        assertTrue(local.run(Strains()).data.all { (it as Strain).traits.aroma == "Mint" && it.version == 2L })
        assertEquals(items.last(), local.run(Strains(page = 2)).data.single())
    }

    @Test
    fun plantRemovalNeedsFreshConfirmationAndLeavesSharedFilesPrivate() {
        val site = local.site()
        val plant = local.run(CreatePlant(site.id, "Rose", "Same", room = "Room")).data.single().id
        val other = local.run(CreatePlant(site.id, "Rose", "Same")).data.single().id
        fun removal(): Workspace {
            val row = local.run(Workspace("plant", plant)).panel!!.rows.single { it.screen == "removeLocalPlant" }
            return Workspace(row.screen, row.id)
        }
        fun Workspace.confirm() = copy(save = true, values = mapOf("confirm" to "true"))
        val before = removal()
        assertEquals("false", local.run(before).panel!!.fields.single().value)
        assertEquals(422, local.run(before.copy(save = true, values = mapOf("confirm" to "false"))).status)
        val note = local.run(AddEntry(plant, "Observation"), png).data.single() as JournalEntry
        assertEquals("plantRemovalChanged", local.run(before.confirm()).error)
        val image = local.run(AddPhoto("Detail.png", plant), png).data.single()
        local.run(AttachPhoto(other, image.id))
        local.run(AddReminder(plant, "Check", 100))
        val device = idForRecord()
        local.open().use {
            val db = ProfileDatabase(it)
            db.journalReviewQueries.correct(note.id, "Revised", "Typo", note.createdAt + 1)
            db.sharingQueries.invite(device, site.id, "code", Long.MAX_VALUE, 1)
            db.sharingQueries.grantHistory(device, plant)
            db.sharingQueries.grantFile(device, checkNotNull(note.documentId), "sample")
            assertTrue(db.sharingQueries.grantedFiles(device).executeAsList().isEmpty())
        }
        val confirm = removal().confirm()
        assertEquals(422, local.run(confirm.copy(plantIds = listOf(other))).status)
        var calls = 0
        assertEquals(499, local.run(confirm, cancel = { ++calls == 4 }).status)
        assertEquals(200, local.run(GetPlant(plant)).status)
        assertEquals(note.id, local.run(Entries(plant)).data.single().id)
        assertEquals(200, local.run(confirm).status)
        assertEquals(404, local.run(confirm).status)
        assertEquals(404, local.run(GetPlant(plant)).status)
        assertEquals(other, local.run(Plants(site.id)).data.single().id)
        assertEquals(image.id, local.run(Documents(plantId = other)).data.single().id)
        assertEquals(setOf(image.id, note.documentId), local.run(Documents()).data.map { it.id }.toSet())
        local.open().use {
            val db = ProfileDatabase(it)
            assertTrue(db.sharingQueries.grantedFiles(device).executeAsList().isEmpty())
            assertEquals(0L, db.plantRemovalQueries.impact(plant).executeAsOne().entries)
            assertNull(db.journalReviewQueries.entry(note.id).executeAsOneOrNull())
        }
    }

    @Test
    fun plantRemovalProtectsCuttingAncestry() {
        val site = local.site()
        val parent = local.plant(site).id
        val child = local.plant(site).id
        local.open().use { ProfileDatabase(it).workspaceQueries.originSave(child, parent, null, 0) }
        val link = local.run(Workspace("plant", parent)).panel!!.rows.single { it.screen == "removeLocalPlant" }
        val page = Workspace(link.screen, link.id)
        assertTrue(local.run(page).panel!!.fields.isEmpty())
        assertEquals("plantRemovalFamily", local.run(page.copy(save = true, values = mapOf("confirm" to "true"))).error)
        assertEquals(child, local.run(Workspace("family", parent)).panel!!.rows.single().id)
    }

    @Test
    fun dashboardCountsAndFiltersTheEntireSiteBeforePaging() {
        val site = local.site()
        val batch = local.run(CreatePlant(site.id, "Rose", "Flora", "Room", "Shelf", 24))
        assertEquals(201, batch.status)
        assertEquals(24, batch.data.map { it.id }.distinct().size)
        val (active, archived, late) = batch.data
        local.run(RecordStage(active.id, "growth"))
        local.run(RecordStage(archived.id, "archived"))
        local.run(RecordStage(late.id, "maturation"))
        local.run(AddReminder(archived.id, "Hidden", 1))
        local.run(AddReminder(active.id, "First", 2))
        local.run(AddReminder(active.id, "Second", 3))
        val page = local.run(Plants(site.id))
        assertEquals(PlantCounts(24, 1, 21, 1, 1, 1), page.plantCounts)
        assertTrue(page.hasNext)
        assertEquals(4, local.run(Plants(site.id, page = 2)).data.size)
        val hit = local.run(Plants(site.id, search = "sHELF", filter = "due")).data.single() as Plant
        assertEquals(active.id, hit.id)
        assertEquals("First", hit.nextReminder)
        assertEquals(2L, hit.nextDueAt)
        assertEquals(hit, local.run(Plants(site.id, sort = "due")).data.first())
        assertEquals(hit, local.run(Plants(site.id, search = "#" + hit.id.take(8))).data.single())
        assertEquals("Flora 24", (local.run(Plants(site.id, search = "flora 24")).data.single() as Plant).name)
        assertEquals(422, local.run(Plants(site.id, filter = "wrong")).status)
        assertEquals(422, local.run(Plants(site.id, sort = "wrong")).status)
        assertTrue(local.run(Plants("elsewhere")).data.isEmpty())

        local.run(CreatePlant(site.id, "Rose Gold", "Flora", quantity = 22))
        local.run(CreatePlant(local.site("Other").id, "Rose", "Flora"))
        val linked = Plants(site.id, strainId = hit.strainId)
        assertEquals(page.plantCounts, local.run(linked).plantCounts)
        assertEquals(page.data, local.run(linked).data)
        assertEquals(4, local.run(linked.copy(page = 2)).data.size)
        assertEquals(active.id, local.run(linked.copy(filter = "due")).data.single().id)
        assertEquals(archived.id, local.run(linked.copy(filter = "archived")).data.single().id)
        assertEquals(0L, local.run(linked.copy(strainId = "missing")).plantCounts?.total)
        assertEquals(422, local.run(linked.copy(strainId = "")).status)
    }

    @Test
    fun dashboardCoversPreferPlantPhotosAndDoNotExposeMissingFiles() {
        val site = local.site()
        val plant = local.plant(site)
        val inherited = local.plant(site)
        val other = local.run(CreatePlant(site.id, "Mint")).data.single() as Plant
        local.run(AddPhoto("Own.png", plant.id), png)
        local.run(AddEntry(plant.id, "Photo"), png)
        val own = local.run(Documents(plantId = plant.id, photosOnly = true)).data.first() as Document
        local.run(AddPhoto("Inherited.png", strainId = plant.strainId), png)
        val strain = local.run(Documents(strainId = plant.strainId, photosOnly = true)).data.single() as Document
        val pdf = "%PDF-1.6".encodeToByteArray()
        val files = listOf(EntryFile("Plan.pdf", pdf.size))
        assertEquals(201, local.run(AddEntry(inherited.id, "Note", files = files), pdf).status)
        val query = Plants(site.id, groupByLocation = true, gallery = true, includeCovers = true)
        fun cards(request: Plants) = local.run(request).data.map { it as Plant }.associateBy { it.id }
        val visible = cards(query)
        assertEquals(assertNotNull(own.path), visible.getValue(plant.id).coverPath)
        assertEquals(assertNotNull(strain.path), visible.getValue(inherited.id).coverPath)
        assertNull(visible.getValue(other.id).coverPath)
        assertNull(cards(query.copy(includeCovers = false)).getValue(plant.id).coverPath)
        fun catalog(request: Strains) = local.run(request).data.map { it as Strain }.associateBy { it.id }
        val catalogQuery = Strains(includeCovers = true)
        val strains = catalog(catalogQuery)
        assertEquals(strain.path, strains.getValue(plant.strainId).coverPath)
        assertNull(strains.getValue(other.strainId).coverPath)
        assertNull(catalog(Strains()).getValue(plant.strainId).coverPath)
        Files.delete(java.nio.file.Path.of(strain.path))
        assertNull(catalog(catalogQuery).getValue(plant.strainId).coverPath)
        val grid = cards(Plants(site.id, includeCovers = true))
        assertNull(grid.getValue(inherited.id).coverPath)
        assertEquals(own.path, grid.getValue(plant.id).coverPath)
    }

    @Test
    fun plantDatesFollowRecordedHistoryAndNeverUseTheCreationDateAsASubstitute() {
        val site = local.site()
        val plant = local.plant(site)
        fun detail() = local.run(GetPlant(plant.id)).data.single() as Plant
        assertNull(detail().sownAt)
        assertNull(detail().cuttingTakenAt)
        val start = plant.createdAt - 14 * STAGE_DAY_MS
        assertEquals(201, local.run(RecordStage(plant.id, "growth")).status)
        assertNull(detail().sownAt)
        assertEquals(201, local.run(RecordStage(plant.id, "sowing", startedAt = start)).status)
        val first = detail()
        assertEquals(start, first.sownAt)
        assertEquals("growth", first.stage)
        assertNull(first.cuttingTakenAt)
        assertEquals(201, local.run(RecordStage(plant.id, "sowing")).status)
        assertEquals(start, detail().sownAt)
        assertEquals(201, local.run(RecordStage(plant.id, "flowering")).status)
        val other = local.plant(site)
        val cards = local.run(Plants(site.id)).data.filterIsInstance<Plant>().associateBy { it.id }
        assertEquals(start, cards.getValue(plant.id).sownAt)
        assertNull(cards.getValue(other.id).sownAt)
        assertFalse(cards.getValue(other.id).stageIndefinite)
    }

    @Test
    fun dashboardStageDeadlineIsIndependentOfTheNextReminder() {
        val site = local.site()
        val plant = local.plant(site)
        val query = Plants(site.id, includeCovers = true)
        fun card() = local.run(query).data.single() as Plant
        val due = plant.createdAt + 2 * STAGE_DAY_MS
        val stage = local.run(RecordStage(plant.id, "growth", dueAt = due, reminderLabel = "Next")).data.single()
        local.run(AddReminder(plant.id, "Check", due - STAGE_DAY_MS))
        assertEquals(due - STAGE_DAY_MS, card().nextDueAt)
        assertEquals(due, card().stageDueAt)
        assertEquals(200, local.run(CompleteReminder(stage.id)).status)
        assertNull(card().stageDueAt)
    }

    @Test
    fun dashboardOrdersLocationsBeforePagingAndKeepsTheSiteSortOptional() {
        val site = local.site()
        fun add(name: String, room: String? = null, zone: String? = null) =
            local.run(CreatePlant(site.id, "Rose", name, room, zone)).data.single() as Plant

        val loose = add("Amber")
        val roomOnly = add("Birch", "east")
        val west = add("Cedar", "West", "Tray")
        val tray = add("Violet", "East", "Tray")
        val shelf = local.run(CreatePlant(site.id, "Rose", "Shelf", "East", "shelf", 21)).data
        val request = Plants(site.id, sort = "name", groupByLocation = true)
        val first = local.run(request)
        val second = local.run(request.copy(page = 2))
        assertTrue(first.hasNext)
        assertFalse(second.hasNext)
        assertEquals(20, first.data.size)
        assertEquals(shelf.sortedBy { (it as Plant).name } + listOf(tray, roomOnly, west, loose),
            first.data + second.data)
        assertEquals(loose, local.run(Plants(site.id, sort = "name")).data.first())
        assertEquals(listOf(tray, west), local.run(request.copy(search = "tray")).data)

        local.run(BatchPlants(site.id, listOf(loose.id), "move", "east", "Tray"))
        local.run(RecordStage(west.id, "growth"))
        val moved = local.run(request.copy(search = "tray", filter = "planned"))
        assertEquals(listOf(loose.id, tray.id), moved.data.map { it.id })
        assertEquals(PlantCounts(25, 1, 24, 0, 0, 0), moved.plantCounts)
    }

    @Test
    fun dashboardGalleriesLimitEachLocationBeforePagingAndKeepFilteredTotals() {
        val site = local.site()
        fun add(room: String?, zone: String?, size: Int) =
            local.run(CreatePlant(site.id, "Rose", "Sample", room, zone, size)).data.map { it as Plant }
        val shelf = add("East", "Shelf", 24)
        val plain = add("East", null, 2)
        val similar = add("West", "Shelf", 10)
        add("East", "Tray", 1)
        add("West", "Tray", 1)
        val loose = add(null, null, 11)
        val due = shelf.last()
        local.run(AddReminder(due.id, "Check", 1))
        local.run(RecordStage(shelf.first().id, "growth"))
        val request = Plants(site.id, search = "rose", sort = "due", groupByLocation = true, gallery = true)
        val first = local.run(request)
        assertTrue(first.hasNext)
        assertEquals(49L, first.plantCounts?.total)
        val cards = first.data.map { it as Plant }
        assertEquals(24, cards.size)
        assertEquals(due.id, cards.first().id)
        assertEquals(List(10) { 24L }, cards.take(10).map { it.locationTotal })
        assertEquals(plain.map { it.id }.toSet(), cards.slice(11..12).map { it.id }.toSet())
        assertEquals(similar.map { it.id }.toSet(), cards.filter { it.locationTotal == 10L }.map { it.id }.toSet())
        val second = local.run(request.copy(page = 2))
        assertFalse(second.hasNext)
        assertEquals(10, second.data.size)
        assertTrue(second.data.all { (it as Plant).locationTotal == 11L && it.room == null })

        val filtered = local.run(request.copy(filter = "planned", search = "shelf"))
        assertFalse(filtered.hasNext)
        assertEquals(List(10) { 23L } + List(10) { 10L }, filtered.data.map { (it as Plant).locationTotal })
        val scope = Plants(site.id, sort = "due", location = PlantLocation("East", "Shelf"))
        val list = local.run(scope)
        assertTrue(list.hasNext)
        assertEquals(cards.take(10).map { it.id }, list.data.take(10).map { it.id })
        assertEquals(shelf.map { it.id }.toSet(), (list.data + local.run(scope.copy(page = 2)).data).map { it.id }.toSet())
        assertEquals(plain.toSet(), local.run(scope.copy(location = PlantLocation("East"))).data.toSet())
        assertEquals(loose.toSet(), local.run(scope.copy(location = PlantLocation())).data.toSet())
        assertTrue(local.run(scope.copy(location = PlantLocation("Eas", "Shelf"))).data.isEmpty())
        assertEquals(422, local.run(scope.copy(location = PlantLocation(zone = "Shelf"))).status)
        assertEquals(422, local.run(request.copy(location = scope.location)).status)
        assertEquals(422, local.run(request.copy(groupByLocation = false)).status)
        var calls = 0
        assertEquals(499, local.run(request, cancel = { ++calls == 12 }).status)
    }

    @Test
    fun batchCancellationAndInvalidFieldsLeaveNoPlantsStrainsOrRooms() {
        val site = local.site()
        val batch = CreatePlant(site.id, "Rose", "Test", "Garden", "Tray", 50)
        assertEquals("invalidLocation", local.run(batch.copy(room = null)).error)
        assertEquals("invalidBatch", local.run(batch.copy(quantity = 51)).error)
        assertEquals("invalidName", local.run(batch.copy(name = "X".repeat(118))).error)
        var calls = 0
        assertEquals(499, local.run(batch, cancel = { ++calls == 5 }).status)
        assertTrue(local.run(Plants(site.id)).data.isEmpty())
        assertTrue(local.run(Strains()).data.isEmpty())
        local.open().use {
            assertNull(ProfileDatabase(it).dashboardQueries.findRoom(site.id, "garden").executeAsOneOrNull())
        }
    }

    @Test
    fun mixedCareDebitsAreExactAndFailTogether() {
        val plant = local.plant(local.site())
        assertEquals(201, local.run(RecordStage(plant.id, "growth")).status)
        val liquid = local.run(CreateItem("Liquid", "ml", 2)).data.single() as StockItem
        val packet = local.run(CreateItem("Packet", "pc", 0)).data.single() as StockItem
        local.run(MoveStock(liquid.id, 500))
        local.run(MoveStock(packet.id, 1))
        val dose = LocalSupply(liquid.id, "1,25", perLiter = true)
        val total = LocalSupply(packet.id, "1")
        val care = LocalCare(Uuid.random().toString(), "wateringWithFertilizer", "Water", "2,4")
        fun save(vararg lines: LocalSupply, kind: String = care.kind) =
            local.run(AddEntry(plant.id, "", care = care.copy(kind = kind, supplies = lines.toList())), png)
        fun balance(item: StockItem) = (local.run(GetItem(item.id)).data.single() as StockItem).balance
        assertEquals("careInvalid", save(dose, kind = "maintenance").error)
        assertEquals("careInvalid", save(total, kind = "wateringPlain").error)
        assertEquals("careDuplicate", save(dose, dose).error)
        assertEquals("carePrecision", save(dose.copy(quantity = "0.001")).error)
        assertEquals("insufficientStock", save(dose, total.copy(quantity = "2")).error)
        assertEquals(500L, balance(liquid))
        assertEquals(1, local.run(Movements(liquid.id)).data.size)
        assertTrue(local.run(Entries(plant.id)).data.isEmpty())
        assertTrue(local.run(Documents()).data.isEmpty())
        val entry = save(dose, total).data.single() as JournalEntry
        assertTrue(entry.note.contains("Liquid · 1.25 ml/L → 3.00 ml"))
        assertTrue(entry.note.contains("Packet · 1 pc"))
        assertEquals(entry, save(dose, total).data.single())
        assertEquals("careConflict", save(dose, total.copy(quantity = "2")).error)
        assertEquals(200L, balance(liquid))
        assertEquals(0L, balance(packet))
    }

    @Test
    fun localCareIsAtomicAndReplayingAnEntryNeverIssuesStockTwice() {
        val plant = local.plant(local.site())
        val item = local.run(CreateItem("Supply", "ml", 2)).data.single() as StockItem
        local.run(MoveStock(item.id, 100))
        val care = LocalCare(Uuid.random().toString(), "wateringWithFertilizer", "Arrosage", "1,5", item.id, "1,00")
        val request = AddEntry(plant.id, "Done", care = care)
        fun save(change: LocalCare) = local.run(request.copy(care = change), png)
        assertEquals("stageCareUnavailable", save(care).error)
        assertTrue(local.run(Documents()).data.isEmpty())
        assertEquals(1, local.run(Movements(item.id)).data.size)
        assertEquals(201, local.run(RecordStage(plant.id, "growth")).status)
        assertEquals(item.id, local.run(Entries(plant.id)).careItems.single().id)
        assertEquals("invalidQuantity", save(care.copy(quantity = "0.001")).error)
        assertEquals("careInvalid", save(care.copy(kind = "wateringPlain")).error)
        assertEquals("insufficientStock", save(care.copy(quantity = "1.01")).error)
        var checks = 0
        assertEquals(499, local.run(request, png) { ++checks == 3 }.status)
        assertTrue(local.run(Entries(plant.id)).data.isEmpty())
        assertTrue(local.run(Documents()).data.isEmpty())
        assertEquals(1, local.run(Movements(item.id)).data.size)
        val entry = save(care).data.single() as JournalEntry
        assertEquals(entry, save(care).data.single())
        assertEquals("careConflict", save(care.copy(detail = "2")).error)
        assertEquals("careConflict", local.run(request).error)
        assertEquals("1.5", entry.care?.detail)
        assertTrue(entry.note.contains("Supply · 1.00 ml"))
        val entries = local.run(Entries(plant.id))
        assertTrue(entries.careItems.isEmpty())
        assertEquals(entry.care, (entries.data.single() as JournalEntry).care)
        assertEquals(1, local.run(Documents()).data.size)
        val moves = local.run(Movements(item.id)).data.filterIsInstance<Movement>()
        assertEquals(2, moves.size)
        assertEquals(-100L, moves.single { it.id == entry.id }.delta)
        assertEquals(0L, (local.run(GetItem(item.id)).data.single() as StockItem).balance)
        local.open().use {
            val database = ProfileDatabase(it)
            assertEquals(plant.id, database.standalonePlants().single().id)
            assertEquals(entry.note, database.recordsQueries.standaloneNotes(plant.id).executeAsOne().note)
            assertTrue(database.recordsQueries.importedEntries(plant.id).executeAsList().isEmpty())
        }
    }

    @Test
    fun entryFilesAreValidatedAsOneBoundedSelection() {
        val plant = local.plant(local.site())
        val pdf = "%PDF-1.6".encodeToByteArray()
        val file = EntryFile("plan.pdf", pdf.size)
        val note = AddEntry(plant.id, "Survey", files = listOf(file))
        assertEquals(422, local.run(note).status)
        for (request in listOf(
            note.copy(files = listOf(file.copy(name = "../plan.pdf"))),
            note.copy(files = listOf(file.copy(size = 0))),
            note.copy(files = listOf(file.copy(size = pdf.size - 1))),
            note.copy(files = listOf(file.copy(size = Int.MAX_VALUE), file)),
        )) assertEquals("entryFilesInvalid", local.run(request, pdf).error)
        assertEquals("entryFilesInvalid", local.run(note.copy(files = listOf(file, file)), pdf + ByteArray(pdf.size)).error)
        assertEquals("entryFilesLimit", local.run(note.copy(files = List(11) { file }), pdf).error)
        assertEquals("entryFilesLimit", local.run(note, ByteArray(MAX_MEDIA_BYTES + 1)).error)
        assertTrue(local.run(Documents()).data.isEmpty())
        assertTrue(local.run(Entries(plant.id)).data.isEmpty())

        val files = List(10) { file.copy(name = "plan-$it.pdf") }
        val row = local.run(note.copy(files = files), files.fold(byteArrayOf()) { data, _ -> data + pdf })
            .data.single() as JournalEntry
        val summary = local.run(Entries(plant.id)).data.single() as JournalEntry
        assertNull(summary.photoPath)
        assertEquals(10L, summary.attachmentCount)
        assertEquals(row, summary)
        val links = local.run(Workspace("entryReview", row.id)).panel!!.rows.filter { it.screen == "entryFile" }
        assertEquals(files.map { it.name }.toSet(), links.map { it.name }.toSet())
    }

    @Test
    fun multiFileCareRollsBackOnInterruptionAndComparesEveryFileOnRetry() {
        val plant = local.plant(local.site())
        local.run(RecordStage(plant.id, "growth"))
        val item = local.run(CreateItem("Supply", "ml", 0)).data.single()
        local.run(MoveStock(item.id, 3))
        val care = LocalCare(Uuid.random().toString(), "wateringWithFertilizer", "Water", "1", item.id, "2")
        val plan = "%PDF-1.6".encodeToByteArray()
        val files = listOf(EntryFile("Plan.pdf", plan.size), EntryFile("Picture.png", png.size))
        val request = AddEntry(plant.id, "Check", care = care, files = files)
        val bytes = plan + png
        val media = java.nio.file.Path.of(local.path.toString(), "media")
        fun hasFiles() = Files.isDirectory(media) && Files.list(media).use { it.findAny().isPresent }
        assertEquals(499, local.run(request, bytes) { hasFiles() }.status)
        assertFalse(hasFiles())
        assertEquals("insufficientStock", local.run(request.copy(care = care.copy(quantity = "4")), bytes).error)
        assertFalse(hasFiles())
        assertTrue(local.run(Documents()).data.isEmpty())
        assertTrue(local.run(Entries(plant.id)).data.isEmpty())
        val entry = local.run(request, bytes).data.single() as JournalEntry
        val saved = local.run(Entries(plant.id)).data.single() as JournalEntry
        assertEquals(entry.documentId, saved.documentId)
        assertEquals(2L, entry.attachmentCount)
        assertEquals(entry, saved.copy(photoPath = null))
        assertEquals("wateringWithFertilizer", saved.journalTitleKey)
        assertEquals("1 L · Supply · 2 ml\nCheck", saved.journalText)
        assertFalse(saved.corrected)
        assertContentEquals(png, Files.readAllBytes(java.nio.file.Path.of(assertNotNull(saved.photoPath))))
        assertEquals(entry, local.run(request, bytes).data.single())
        assertEquals("careConflict", local.run(request, "%PDF-1.7".encodeToByteArray() + png).error)
        assertEquals("careConflict", local.run(request.copy(files = files.reversed()), png + plan).error)
        assertEquals("careConflict", local.run(request.copy(files = emptyList()), png).error)
        assertEquals(1L, (local.run(GetItem(item.id)).data.single() as StockItem).balance)
        assertEquals(2, local.run(Documents()).data.size)
        assertEquals(1, local.run(Entries(plant.id)).data.size)
    }

    @Test
    fun standaloneMaintenanceAndWateringNeedNoItemOrComment() {
        val plant = local.plant(local.site())
        assertEquals(201, local.run(RecordStage(plant.id, "growth")).status)
        val care = LocalCare(Uuid.random().toString(), "maintenance", "Maintenance", "Inspection")
        assertEquals("careInvalid", local.run(AddEntry(plant.id, "", care = care.copy(detail = " "))).error)
        assertEquals(201, local.run(AddEntry(plant.id, "", care = care)).status)
        val water = LocalCare(Uuid.random().toString(), "wateringPlain", "Water", "0.25")
        assertEquals(201, local.run(AddEntry(plant.id, "", care = water)).status)
        assertEquals(setOf("Inspection", "0.25"), local.run(Entries(plant.id)).data
            .map { (it as JournalEntry).care!!.detail }.toSet())
    }

    @Test
    fun plantPhotosAreReusableAcrossPlantsWithoutDuplicatingFilesOrJournalEntries() {
        val site = local.site()
        val first = local.run(CreatePlant(site.id, "Rose", "Florence")).data.single()
        val second = local.run(CreatePlant(site.id, "Mint", "Betty")).data.single()
        val image = local.run(AddPhoto("Sunset.png", first.id), png).data.single()
        val entry = local.run(AddEntry(first.id, "Field note"), png).data.single() as JournalEntry
        val picker = PhotoLibrary(plantId = second.id)
        val images = local.run(picker).data
        assertEquals(setOf(image.id, entry.documentId), images.map { it.id }.toSet())
        for (search in listOf("roSE", "FLOrence", "#" + first.id.take(8), "# " + first.id.take(8).uppercase())) {
            assertEquals(images, local.run(picker.copy(search = search)).data)
        }
        assertTrue(local.run(picker.copy(plantId = first.id)).data.isEmpty())
        assertEquals(image.id, local.run(picker.copy(search = "sunset")).data.single().id)
        assertEquals(200, local.run(AttachPhoto(first.id, entry.documentId!!)).status)
        repeat(2) { assertEquals(200, local.run(AttachPhoto(second.id, image.id)).status) }
        assertEquals(entry.documentId, local.run(picker).data.single().id)
        assertEquals(image.id, local.run(PhotoLibrary(search = "Betty")).data.single().id)
        assertTrue(local.run(Entries(second.id)).data.isEmpty())
        assertEquals(2, local.run(Documents()).data.size)
        assertEquals(2, java.io.File(local.path.toString(), "media").listFiles()!!.size)
        assertEquals(image.id, local.run(Documents(plantId = second.id)).data.single().id)
        local.open().use { driver ->
            val links = ProfileDatabase(driver).recordsQueries
            val stored = links.plantFiles(first.id, listOf(image.id, checkNotNull(entry.documentId))).executeAsList()
            assertEquals(image.id, stored.single().document_id)
        }
    }

    private fun folder(name: String, parent: Folder? = null): Folder =
        local.run(SaveFolder(name, parent?.id)).data.single() as Folder

    @Test
    fun fileExplorerKeepsPathsDistinctAndRejectsCyclesAndStaleChanges() {
        val root = folder("  Été  ")
        val nested = folder("Été", root)
        val leaf = folder("July", nested)
        assertEquals("Été", root.name)
        assertEquals("folderNameTaken", local.run(SaveFolder("été")).error)
        assertEquals("folderNameTaken", local.run(SaveFolder("ÉTÉ", root.id)).error)
        assertEquals(listOf(root, nested, leaf), local.run(BrowseFolder(leaf.id)).folderPath)
        for (invalid in listOf(".", "..", "  ", "a/b", "a\\b", "a\tb", "a".repeat(121))) {
            assertEquals("invalidFolderName", local.run(SaveFolder(invalid)).error)
        }
        assertEquals("folderInvalid", local.run(SaveFolder("Child", "missing")).error)
        assertEquals("folderInvalid", local.run(SaveFolder("Loop", leaf.id, root.id, 1)).error)
        assertEquals("folderInvalid", local.run(SaveFolder("Loop", root.id, root.id, 1)).error)
        assertEquals("folderNotEmpty", local.run(DeleteFolder(root.id, 1)).error)
        val change = SaveFolder("Season", null, nested.id, 1)
        val moved = local.run(change).data.single() as Folder
        assertEquals(2L, moved.version)
        assertEquals(listOf(moved, leaf), local.run(BrowseFolder(leaf.id)).folderPath)
        assertEquals("folderConflict", local.run(change).error)
        assertEquals("folderConflict", local.run(DeleteFolder(nested.id, 1)).error)
        assertEquals(200, local.run(DeleteFolder(root.id, 1)).status)
        assertEquals("folderInvalid", local.run(BrowseFolder(root.id)).error)
        assertEquals(listOf(moved), local.run(BrowseFolder()).data)
    }

    @Test
    fun movingFilesIsAtomicAndDoesNotBreakPlantOrGalleryLinks() {
        val plant = local.plant(local.site())
        val from = folder("Original")
        val to = folder("Destination")
        val image = local.run(AddDocument("Photo.png", from.id), png).data.single()
        local.run(AttachPhoto(plant.id, image.id))
        assertEquals("folderNotEmpty", local.run(DeleteFolder(from.id, 1)).error)
        assertEquals("folderInvalid", local.run(MoveDocument(image.id, "missing", from.id)).error)
        assertEquals("folderInvalid", local.run(AddDocument("Lost.png", "missing"), png).error)
        assertEquals(1, local.run(Documents()).data.size)
        val move = MoveDocument(image.id, to.id, from.id)
        var calls = 0
        assertEquals(499, local.run(move) { ++calls == 3 }.status)
        assertEquals(image.id, local.run(BrowseFolder(from.id)).data.single().id)
        repeat(2) { assertEquals(200, local.run(move).status) }
        assertEquals("fileConflict", local.run(MoveDocument(image.id, null, from.id)).error)
        assertTrue(local.run(BrowseFolder(from.id)).data.isEmpty())
        val current = local.run(BrowseFolder(to.id)).data.single() as Document
        assertNotNull(current.path)
        assertEquals(current, local.run(Documents(plantId = plant.id, photosOnly = true)).data.single())
        assertEquals(200, local.run(MoveDocument(image.id, fromFolderId = to.id)).status)
        assertEquals(image.id, local.run(BrowseFolder(search = "Photo")).data.single().id)
        assertEquals(200, local.run(DeleteFolder(to.id, 1)).status)
    }

    @Test
    fun movingASelectionChecksTheEntirePageBeforeChangingAnyFolder() {
        val source = folder("From")
        val target = folder("To")
        val ids = (1..20).map { local.run(AddDocument("$it.png", source.id), png).data.single().id }
        val move = MoveDocuments(ids, source.id, target.id)
        fun contents(folder: Folder) = local.run(BrowseFolder(folder.id)).data.map { it.id }.toSet()
        for (invalid in listOf(emptyList(), ids + "extra", listOf(ids[0], ids[0]))) {
            assertEquals(422, local.run(move.copy(ids = invalid)).status)
        }
        assertEquals(404, local.run(move.copy(ids = ids.take(1) + "missing")).status)
        assertEquals("folderInvalid", local.run(move.copy(folderId = "missing")).error)
        var calls = 0
        assertEquals(499, local.run(move) { ++calls == 3 }.status)
        assertEquals(ids.toSet(), contents(source))
        assertTrue(contents(target).isEmpty())
        val first = ids.first()
        assertEquals(200, local.run(MoveDocument(first, null, source.id)).status)
        assertEquals("fileConflict", local.run(move).error)
        assertEquals("fileConflict", local.run(SetDocumentsArchived(ids, source.id, true)).error)
        assertEquals(ids.drop(1).toSet(), contents(source))
        assertEquals(200, local.run(MoveDocument(first, source.id)).status)
        repeat(2) { assertEquals(200, local.run(move).status) }
        assertTrue(contents(source).isEmpty())
        assertEquals(ids.toSet(), contents(target))
    }

    @Test
    fun archivedFilesKeepExistingJournalAndGalleryLinksButCannotBeAttachedAgainUntilRestored() {
        val site = local.site()
        val plant = local.plant(site)
        val other = local.run(CreatePlant(site.id, "Mint", "B")).data.single()
        val note = local.run(AddEntry(plant.id, "Photo"), png).data.single() as JournalEntry
        val image = local.run(AddPhoto("Rose.png", strainId = plant.strainId), png).data.single()
        val ids = listOf(image.id, checkNotNull(note.documentId))
        val archive = SetDocumentsArchived(ids, archived = true)
        val target = folder("Archive")
        var calls = 0
        assertEquals(499, local.run(archive) { ++calls == 3 }.status)
        assertEquals(2, local.run(PhotoLibrary()).data.size)
        repeat(2) { assertEquals(200, local.run(archive).status) }
        assertEquals(listOf(target), local.run(BrowseFolder()).data)
        assertTrue(local.run(PhotoLibrary()).data.isEmpty())
        assertEquals(ids.toSet(), local.run(Documents(plantId = plant.id)).data.map { it.id }.toSet())
        assertEquals(image.id, local.run(BrowseFolder(archived = true, search = "rose")).data.single().id)
        val link = AttachPhoto(other.id, image.id)
        assertEquals("fileArchived", local.run(link).error)
        assertTrue(local.run(Documents(plantId = other.id)).data.isEmpty())
        val move = MoveDocuments(ids, folderId = target.id)
        assertEquals("batchChanged", local.run(move).error)
        assertEquals(200, local.run(move.copy(archived = true)).status)
        assertTrue(local.run(BrowseFolder(target.id)).data.isEmpty())
        assertEquals("folderNotEmpty", local.run(DeleteFolder(target.id, 1)).error)
        val restore = archive.copy(folderId = target.id, archived = false)
        repeat(2) { assertEquals(200, local.run(restore).status) }
        assertTrue(local.run(BrowseFolder(target.id, archived = true)).data.isEmpty())
        assertEquals(ids.toSet(), local.run(BrowseFolder(target.id)).data.map { it.id }.toSet())
        assertEquals(200, local.run(link).status)
        assertEquals(2, local.run(Documents()).data.size)
    }

    @Test
    fun documentDetailsValidateUnicodeLimitsAndRejectStaleSelections() {
        val folder = folder("Pictures")
        val photo = local.run(AddDocument("Photo.png", folder.id), png).data.single() as Document
        assertEquals(0L, photo.metadataVersion)
        val title = "A".repeat(159) + "🌿"
        val notes = "B".repeat(1999) + "🌿"
        val edit = UpdateDocumentInfo(photo.id, title, notes, 0, folder.id)
        for (invalid in listOf("  ", "Title\nNext", title + "C")) {
            assertEquals("fileTitleInvalid", local.run(edit.copy(title = invalid)).error)
        }
        for (invalid in listOf("Line\u0000Break", notes + "C")) {
            assertEquals("fileDescriptionInvalid", local.run(edit.copy(description = invalid)).error)
        }
        assertEquals("fileChanged", local.run(edit.copy(folderId = null)).error)
        var calls = 0
        assertEquals(499, local.run(edit) { ++calls == 3 }.status)
        assertEquals(photo, local.run(Documents()).data.single())
        val saved = local.run(edit).data.single() as Document
        assertEquals(photo.copy(title = title, description = notes, metadataVersion = 1), saved.copy(path = null))
        assertEquals("fileChanged", local.run(edit.copy(title = "Stale")).error)
        assertEquals(200, local.run(SetDocumentsArchived(listOf(photo.id), folder.id, true)).status)
        val clear = edit.copy(title = "  Record  A  ", description = " \n\t ", metadataVersion = 1)
        assertEquals("fileChanged", local.run(clear).error)
        val updated = local.run(clear.copy(archived = true)).data.single() as Document
        assertEquals(saved.copy(title = "Record  A", description = null, metadataVersion = 2), updated)
        assertEquals(updated, local.run(BrowseFolder(folder.id, archived = true)).data.single())
    }

    @Test
    fun replacingAnnotatedFilesCopiesDetailsWithoutExposingOldVersionsInSearch() {
        val photo = local.run(AddPhoto("IMG_01.png"), png).data.single()
        local.run(UpdateDocumentInfo(photo.id, "First", metadataVersion = 0))
        val edit = UpdateDocumentInfo(photo.id, "  ÉTÉ  ", "  À Lyon\nRéférence  B  ", 1)
        val saved = local.run(edit).data.single() as Document
        assertEquals("ÉTÉ", saved.title)
        assertEquals("À Lyon\nRéférence  B", saved.description)
        assertEquals(2L, saved.metadataVersion)
        val terms = listOf("été", "RÉFÉRENCE")
        for (term in terms) {
            assertEquals(saved, local.run(BrowseFolder(search = term)).data.single())
            assertEquals(saved, local.run(PhotoLibrary(search = term)).data.single())
        }
        val folder = folder("Pictures")
        assertEquals(200, local.run(MoveDocument(photo.id, folder.id)).status)
        val replacement = local.run(ReplaceDocument(photo.id, "IMG_02.png", folder.id), png).data.single() as Document
        assertEquals(saved.title, replacement.title)
        assertEquals(saved.description, replacement.description)
        assertEquals(1L, replacement.metadataVersion)
        for (term in terms) {
            assertEquals(replacement.id, local.run(BrowseFolder(folder.id, search = term)).data.single().id)
            assertEquals(replacement.id, local.run(PhotoLibrary(search = term)).data.single().id)
        }
        val change = UpdateDocumentInfo(replacement.id, "Autumn", "Shelves", 1, folder.id)
        val current = local.run(change).data.single()
        assertEquals("fileChanged", local.run(change.copy(id = photo.id, metadataVersion = 2)).error)
        assertEquals(listOf(current, saved), local.run(DocumentVersions(replacement.id)).data)
        for (term in terms) {
            assertTrue(local.run(BrowseFolder(folder.id, search = term)).data.isEmpty())
            assertTrue(local.run(PhotoLibrary(search = term)).data.isEmpty())
        }
        local.open().use { driver ->
            val offered = ProfileDatabase(driver).sharingQueries.shareableDocuments(20, 0).executeAsList()
            assertEquals("IMG_02.png", offered.single().name)
        }
        assertEquals(200, local.run(SetDocumentsArchived(listOf(current.id), folder.id, true)).status)
        assertEquals(200, local.run(DeleteDocument(current.id, folder.id)).status)
        local.open().use { driver ->
            assertTrue(ProfileDatabase(driver).backupQueries.fileInfo("", 10).executeAsList().isEmpty())
        }
    }

    @Test
    fun versionHistoryPagesNewestFirstAndOnlyTheCurrentFileCanBePicked() {
        val plant = local.plant(local.site())
        val folder = folder("Photos")
        val first = local.run(AddDocument("Original.png", folder.id), png).data.single()
        val ids = mutableListOf(first.id)
        assertEquals(1L, (local.run(DocumentVersions(first.id)).data.single() as Document).version)
        for (number in 2..21) {
            val result = local.run(ReplaceDocument(ids.last(), "$number.png", folder.id), png)
            assertEquals(201, result.status)
            ids.add(result.data.single().id)
        }
        assertEquals(21, ids.distinct().size)
        val current = ids.last()
        val history = DocumentVersions(current)
        val newest = local.run(history)
        val oldest = local.run(history.copy(page = 2))
        assertTrue(newest.hasNext)
        assertEquals(20, newest.data.size)
        assertFalse(oldest.hasNext)
        assertEquals(422, local.run(history.copy(page = 0)).status)
        val versions = (newest.data + oldest.data).map { it as Document }
        assertEquals(ids.reversed(), versions.map { it.id })
        assertEquals((21L downTo 1L).toList(), versions.map { it.version })
        assertTrue(versions.all { it.path != null })
        assertEquals(listOf(folder), local.run(BrowseFolder()).data)
        assertEquals(current, local.run(BrowseFolder(folder.id)).data.single().id)
        assertEquals(current, local.run(Documents()).data.single().id)
        assertEquals(current, local.run(PhotoLibrary()).data.single().id)
        local.open().use { driver ->
            val shareable = ProfileDatabase(driver).sharingQueries.shareableDocuments(20, 0).executeAsList()
            assertEquals(current, shareable.single().id)
        }
        assertEquals("fileChanged", local.run(AttachPhoto(plant.id, first.id)).error)
        assertTrue(local.run(Documents(plantId = plant.id)).data.isEmpty())
        assertEquals(200, local.run(AttachPhoto(plant.id, current)).status)
    }

    @Test
    fun versionChangesRollBackOnCancellationAndDeletionRemovesEveryArchivedCopy() {
        val folder = folder("Reports")
        val media = root.resolve("media").toFile()
        val original = local.run(AddDocument("First.png", folder.id), png).data.single()
        val replace = ReplaceDocument(original.id, "Second.png", folder.id)
        // Cancel only once the new bytes are on disk, before the new version is committed.
        assertEquals(499, local.run(replace, png) { media.listFiles()!!.size > 1 }.status)
        assertEquals(original.id, media.listFiles()!!.single().name)
        assertEquals(original.id, local.run(DocumentVersions(original.id)).data.single().id)
        val current = local.run(replace, png).data.single()
        val delete = DeleteDocument(current.id, folder.id)
        assertEquals("fileChanged", local.run(replace, png).error)
        assertEquals("fileChanged", local.run(delete).error)
        assertEquals(200, local.run(SetDocumentsArchived(listOf(current.id), folder.id, true)).status)
        assertEquals("fileChanged", local.run(replace.copy(id = current.id), png).error)
        assertEquals("fileChanged", local.run(delete.copy(folderId = null)).error)
        var calls = 0
        assertEquals(499, local.run(delete) { ++calls == 3 }.status)
        val ids = listOf(current.id, original.id)
        assertEquals(ids, local.run(DocumentVersions(current.id)).data.map { it.id })
        assertEquals(current.id, local.run(BrowseFolder(folder.id, archived = true)).data.single().id)
        for (id in ids) assertContentEquals(png, media.resolve(id).readBytes())
        assertEquals(200, local.run(delete).status)
        assertTrue(media.listFiles()!!.isEmpty())
        for (id in ids) assertEquals(404, local.run(ExportDocument(id)).status)
        assertEquals(200, local.run(DeleteFolder(folder.id, folder.version)).status)
    }

    @Test
    fun attachedAndSharedFilesCannotBeReplacedOrPermanentlyDeleted() {
        val site = local.site()
        val plant = local.plant(site)
        val shared = local.run(AddDocument("Shared.png"), png).data.single()
        val note = local.run(AddEntry(plant.id, "Observation"), png).data.single() as JournalEntry
        val ids = listOf(
            shared.id, checkNotNull(note.documentId),
            local.run(AddPhoto("Plant.png", plant.id), png).data.single().id,
            local.run(AddPhoto("Strain.png", strainId = plant.strainId), png).data.single().id,
        )
        local.open().use { driver ->
            val grants = ProfileDatabase(driver).sharingQueries
            grants.invite("phone", site.id, "code", Long.MAX_VALUE, 1)
            grants.grantFile("phone", shared.id, "a".repeat(64))
        }
        for (id in ids) assertEquals("fileProtected", local.run(ReplaceDocument(id, "New.png"), png).error)
        assertEquals(200, local.run(SetDocumentsArchived(ids, archived = true)).status)
        for (id in ids) {
            assertEquals("fileProtected", local.run(DeleteDocument(id)).error)
            assertEquals(200, local.run(ExportDocument(id)).status)
        }
        assertEquals(ids.toSet(), local.run(BrowseFolder(archived = true)).data.map { it.id }.toSet())
    }

    @Test
    fun upgradingFromFolderOnlyProfilesKeepsAllFilesActive() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 27)
            driver.execute(null, "PRAGMA user_version=27", 0)
            val db = ProfileDatabase(driver)
            db.foldersQueries.insertFolder("folder", "Store", null, 1, 1, "store")
            for (i in 1..22) {
                db.recordsQueries.insertDocument("id$i", "Page $i.pdf", "application/pdf", 100, i.toLong())
                db.foldersQueries.placeFile("id$i", "folder")
            }
        }
        val request = BrowseFolder("folder")
        val page = local.run(request)
        assertTrue(page.hasNext)
        assertEquals(20, page.data.size)
        assertTrue(local.run(request.copy(archived = true)).data.isEmpty())
        val ids = page.data.map { it.id }
        assertEquals(200, local.run(SetDocumentsArchived(ids, "folder", true)).status)
        val visible = local.run(request)
        assertFalse(visible.hasNext)
        assertEquals(listOf("id2", "id1"), visible.data.map { it.id })
        assertEquals(page.data, local.run(request.copy(archived = true)).data)
    }

    @Test
    fun depthLimitIncludesTheSubtreeBeingMoved() {
        val root = folder("Root")
        val nested = folder("Nested", root)
        local.open().use { driver ->
            val queries = ProfileDatabase(driver).foldersQueries
            queries.transaction {
                for (i in 1 until MAX_FOLDER_DEPTH) {
                    queries.insertFolder("f$i", "Branch", if (i == 1L) null else "f" + (i - 1), 1, i, "branch")
                }
            }
        }
        val destination = "f" + (MAX_FOLDER_DEPTH - 1)
        assertEquals("folderTooDeep", local.run(SaveFolder("Root", destination, root.id, 1)).error)
        assertEquals(listOf(root, nested), local.run(BrowseFolder(nested.id)).folderPath)
        assertEquals(200, local.run(SaveFolder("Nested", destination, nested.id, 1)).status)
        assertEquals(MAX_FOLDER_DEPTH.toInt(), local.run(BrowseFolder(nested.id)).folderPath.size)
        assertEquals("folderTooDeep", local.run(SaveFolder("Child", nested.id)).error)
    }

    @Test
    fun explorerFiltersByContentAndSortsByVisibleTitleOrSizeBeforePaging() {
        val top = folder("Archive")
        val small = "%PDF-2.0".toByteArray()
        val larger = small + ByteArray(100)
        for (parent in listOf(null, top.id)) {
            val location = BrowseFolder(parent)
            fun list(request: BrowseFolder) = local.run(request).data.filterIsInstance<Document>().map { it.id }
            val first = local.run(AddDocument("Z.pdf", parent), small).data.single()
            local.run(UpdateDocumentInfo(first.id, "Annual report", "Budget", 0, parent))
            val image = local.run(AddDocument("B.pdf", parent), png).data.single()
            val large = local.run(AddDocument("C.pdf", parent), larger).data.single()
            val newer = (1..20).map { local.run(AddDocument("Memo $it.pdf", parent), small).data.single().id }
            val photos = location.copy(format = "image")
            assertEquals(listOf(image.id), list(photos))
            assertFalse(local.run(photos).hasNext)
            assertEquals(listOf(first.id, image.id, large.id), list(location.copy(sort = "name")).take(3))
            val bySize = location.copy(format = "pdf", sort = "size")
            val allPages = list(bySize) + list(bySize.copy(page = 2))
            assertEquals(large.id, allPages.first())
            assertEquals(22, allPages.size)
            assertEquals(newer.toSet() + first.id + large.id, allPages.toSet())
            assertEquals(listOf(first.id), list(bySize.copy(search = "budget")))
            assertEquals(200, local.run(SetDocumentsArchived(listOf(first.id), parent, true)).status)
            assertEquals(listOf(first.id), list(bySize.copy(archived = true)))
            assertTrue(list(bySize.copy(search = "budget")).isEmpty())
            assertTrue(list(photos.copy(archived = true)).isEmpty())
        }
        assertEquals(422, local.run(BrowseFolder(sort = "unknown")).status)
        assertEquals(422, local.run(BrowseFolder(format = "%")).status)
    }

    @Test
    fun explorerPagesFoldersBeforeFilesAndFiltersInsideOneFolder() {
        val parent = folder("Top")
        val children = (1..21).map { folder("Project " + it.toString().padStart(2, '0'), parent) }
        val pdf = "%PDF-1.6\n%%EOF".toByteArray()
        val files = (1..20).map { local.run(AddDocument("Project $it.pdf", parent.id), pdf).data.single() }
        local.run(AddDocument("Project hidden.pdf"), pdf)
        val query = BrowseFolder(parent.id, search = "PROJECT")
        val first = local.run(query)
        val second = local.run(query.copy(page = 2))
        val last = local.run(query.copy(page = 3))
        assertEquals(children.take(20), first.data)
        assertTrue(first.hasNext && second.hasNext && !last.hasNext)
        assertEquals(children.last(), second.data.first())
        assertEquals(1, last.data.size)
        assertEquals(files.toSet(), (second.data.drop(1) + last.data).toSet())
        val oldest = query.copy(sort = "oldest", format = "pdf")
        val sorted = local.run(oldest.copy(page = 2)).data.drop(1) + local.run(oldest.copy(page = 3)).data
        assertEquals(files.sortedWith(compareBy({ it.createdAt }, { it.id })), sorted)
        val folders = local.run(query.copy(page = 2, foldersOnly = true))
        assertEquals(listOf(children.last()), folders.data)
        assertFalse(folders.hasNext)
        assertEquals(422, local.run(query.copy(page = 0)).status)
        assertEquals(422, local.run(query.copy(search = "x".repeat(241))).status)
    }

    @Test
    fun strainPhotosAreInheritedOnceAcrossExistingAndFuturePlants() {
        val site = local.site()
        val strain = local.run(SaveStrain("Rose")).data.single()
        val cover = local.run(AddPhoto("Cover.png", strainId = strain.id), png).data.single()
        assertEquals(cover.id, local.run(PhotoLibrary(search = "roSE")).data.single().id)
        val plant = local.run(CreatePlant(site.id, "Rose", "Florence")).data.single()
        val other = local.run(CreatePlant(site.id, "Mint", "Betty")).data.single()
        val own = local.run(AddPhoto("Own.png", plant.id), png).data.single()
        val note = local.run(AddEntry(plant.id, "Note"), png).data.single() as JournalEntry
        val strainLink = AttachPhoto(documentId = own.id, strainId = strain.id)
        repeat(2) { assertEquals(200, local.run(strainLink).status) }
        assertEquals(200, local.run(AttachPhoto(plant.id, cover.id)).status)
        val gallery = Documents(photosOnly = true, strainId = strain.id)
        val ids = setOf(cover.id, own.id)
        val photos = local.run(gallery).data
        assertEquals(ids, photos.map { it.id }.toSet())
        assertTrue(photos.all { (it as Document).path != null })
        assertEquals(note.documentId, local.run(PhotoLibrary(strainId = strain.id)).data.single().id)
        assertTrue(local.run(PhotoLibrary(plantId = plant.id)).data.isEmpty())
        assertTrue(local.run(Documents(plantId = other.id)).data.isEmpty())
        val visible = local.run(Documents(plantId = plant.id)).data
        assertEquals(3, visible.size)
        assertEquals(ids + note.documentId, visible.map { it.id }.toSet())
        val future = local.run(CreatePlant(site.id, "Rose", "Future")).data.single()
        assertEquals(photos, local.run(Documents(plantId = future.id, photosOnly = true)).data)
        val card = local.run(Strains(search = "Rose", includeCovers = true)).data.single() as Strain
        assertEquals((photos.first() as Document).path, card.coverPath)
        assertEquals(photos, local.run(PhotoLibrary(search = "Future")).data)
        assertTrue(local.run(Entries(future.id)).data.isEmpty())
        local.open().use { driver ->
            val db = ProfileDatabase(driver)
            assertTrue(db.sharingQueries.shareableDocuments(20, 0).executeAsList().isEmpty())
            assertTrue(db.recordsQueries.plantFiles(plant.id, listOf(cover.id)).executeAsList().isEmpty())
        }
    }

    @Test
    fun locationGalleryFiltersBeforePagingAndKeepsLinkedPhotosPrivate() {
        val site = local.site()
        val target = AddPhoto("View.png", locationType = "site", locationId = site.id)
        val gallery = Documents(photosOnly = true, locationType = "site", locationId = site.id)
        val picker = PhotoLibrary(locationType = "site", locationId = site.id)
        val original = local.run(AddPhoto("Library.png"), png).data.single()
        repeat(21) { local.run(target, png) }
        val link = AttachPhoto(documentId = original.id, locationType = "site", locationId = site.id)
        assertEquals(original.id, local.run(picker).data.single().id)
        var calls = 0
        assertEquals(499, local.run(link) { ++calls == 3 }.status)
        assertEquals(original.id, local.run(picker).data.single().id)
        repeat(2) { assertEquals(200, local.run(link).status) }
        assertTrue(local.run(picker).data.isEmpty())
        val first = local.run(gallery)
        assertTrue(first.hasNext)
        val photos = first.data + local.run(gallery.copy(page = 2)).data
        assertEquals(22, photos.size)
        assertEquals(22, photos.map { it.id }.distinct().size)
        assertTrue(photos.all { (it as Document).path != null })
        local.open().use { assertTrue(ProfileDatabase(it).sharingQueries.shareableDocuments(20, 0).executeAsList().isEmpty()) }
        assertEquals("fileProtected", local.run(ReplaceDocument(original.id, "Changed.png"), png).error)
        local.run(SetDocumentsArchived(listOf(original.id), archived = true))
        assertEquals("fileProtected", local.run(DeleteDocument(original.id)).error)
        assertEquals(photos, local.run(gallery).data + local.run(gallery.copy(page = 2)).data)
    }

    @Test
    fun invalidLocationTargetsDoNotCreateOrExposePhotos() {
        val site = local.site()
        val plant = local.plant(site)
        val request = AddPhoto("Room.png", locationType = "room", locationId = site.id)
        assertEquals(404, local.run(request, png).status)
        assertEquals(422, local.run(request.copy(locationId = null), png).status)
        assertEquals(422, local.run(request.copy(locationType = "unknown"), png).status)
        assertEquals(422, local.run(request.copy(locationType = null), png).status)
        assertEquals(422, local.run(request.copy(locationType = "site", strainId = plant.strainId), png).status)
        assertTrue(local.run(Documents()).data.isEmpty())
        val photo = local.run(AddPhoto("View.png", plant.id), png).data.single()
        assertEquals(422, local.run(Documents(plantId = plant.id, locationType = "site", locationId = site.id)).status)
        assertEquals(404, local.run(PhotoLibrary(locationType = "zone", locationId = site.id)).status)
        assertEquals(422, local.run(AttachPhoto(plant.id, photo.id, locationType = "site", locationId = site.id)).status)
        val file = local.run(AddDocument("Map.pdf"), "%PDF-1.7".encodeToByteArray()).data.single()
        assertEquals("invalidMedia", local.run(AttachPhoto(documentId = file.id, locationType = "site", locationId = site.id)).error)
    }

    @Test
    fun invalidGalleryTargetsAndCanceledLinksLeaveNoPartialChanges() {
        val plant = local.plant(local.site())
        val both = AddPhoto("Bad.png", plant.id, plant.strainId)
        assertEquals(422, local.run(both, png).status)
        assertEquals(404, local.run(AddPhoto("Bad.png", strainId = "missing"), png).status)
        assertTrue(local.run(Documents()).data.isEmpty())
        val photo = local.run(AddPhoto("Photo.png"), png).data.single()
        val link = AttachPhoto(documentId = photo.id, strainId = plant.strainId)
        assertEquals(422, local.run(link.copy(plantId = plant.id)).status)
        assertEquals(422, local.run(link.copy(strainId = null)).status)
        assertEquals(404, local.run(link.copy(strainId = "missing")).status)
        assertEquals(422, local.run(PhotoLibrary(plantId = plant.id, strainId = plant.strainId)).status)
        assertEquals(422, local.run(Documents(plantId = plant.id, strainId = plant.strainId)).status)
        var calls = 0
        assertEquals(499, local.run(link) { ++calls == 3 }.status)
        assertTrue(local.run(Documents(strainId = plant.strainId)).data.isEmpty())
        assertEquals(photo.id, local.run(PhotoLibrary(strainId = plant.strainId)).data.single().id)
    }

    @Test
    fun photoLibraryProtectsSharedFilesAndRejectsFailedImports() {
        val site = local.site()
        val plant = local.plant(site)
        val pdf = "%PDF-1.7".encodeToByteArray()
        val upload = AddPhoto("Cover.png", plant.id)
        assertEquals("invalidMedia", local.run(upload, pdf).error)
        assertEquals("invalidMedia", local.run(upload).error)
        assertEquals("invalidName", local.run(upload.copy(name = "../cover.png"), png).error)
        assertEquals(404, local.run(upload.copy(plantId = "missing"), png).status)
        var calls = 0
        assertEquals(499, local.run(upload, png) { ++calls == 3 }.status)
        assertTrue(local.run(Documents()).data.isEmpty())
        val plan = local.run(AddDocument("Plan.pdf"), pdf).data.single()
        assertEquals("invalidMedia", local.run(AttachPhoto(plant.id, plan.id)).error)
        val image = local.run(AddPhoto("test.png"), png).data.single()
        val attach = AttachPhoto(plant.id, image.id)
        val picker = PhotoLibrary(plantId = plant.id)
        val other = Profile(ProfileKey.local(Uuid.random()))
        assertEquals(404, other.run(attach.copy(plantId = other.plant(other.site()).id)).status)
        assertEquals(404, local.run(picker.copy(plantId = "missing")).status)
        assertEquals(422, local.run(picker.copy(search = "x".repeat(241))).status)
        local.open().use { driver ->
            val grants = ProfileDatabase(driver).sharingQueries
            grants.invite("phone", site.id, "code", Long.MAX_VALUE, 1)
            grants.grantFile("phone", image.id, "a".repeat(64))
        }
        assertEquals(image.id, local.run(PhotoLibrary()).data.single().id)
        assertTrue(local.run(picker).data.isEmpty())
        assertEquals("photoShared", local.run(attach).error)
        assertTrue(local.run(PhotoLibrary(locationType = "site", locationId = site.id)).data.isEmpty())
        assertEquals("photoShared", local.run(AttachPhoto(documentId = image.id, locationType = "site", locationId = site.id)).error)
        assertEquals("photoShared", local.run(AttachPhoto(documentId = image.id, strainId = plant.strainId)).error)
        assertTrue(local.run(PhotoLibrary(strainId = plant.strainId)).data.isEmpty())
        local.open().use { ProfileDatabase(it).sharingQueries.removeFile("phone", image.id) }
        calls = 0
        assertEquals(499, local.run(attach) { ++calls == 3 }.status)
        assertEquals(image.id, local.run(picker).data.single().id)
        assertEquals(200, local.run(attach).status)
    }

    @Test
    fun photoPagesExcludePdfsBeforePaginationAndTolerateUnavailableImages() {
        val pdf = "%PDF-1.7".encodeToByteArray()
        repeat(21) { index ->
            local.run(AddDocument("Photo $index"), png)
            local.run(AddDocument("File $index"), pdf)
        }
        val filter = Documents(photosOnly = true)
        val first = local.run(filter)
        val last = local.run(filter.copy(page = 2))
        assertTrue(first.hasNext)
        assertFalse(last.hasNext)
        assertEquals(20, first.data.size)
        assertEquals(1, last.data.size)
        val images = (first.data + last.data).filterIsInstance<Document>()
        assertEquals(21, images.map { it.id }.distinct().size)
        assertTrue(images.all { it.mimeType == "image/png" && it.path != null })
        val plant = local.plant(local.site())
        local.run(AttachPhoto(plant.id, images.first().id))
        val available = local.run(PhotoLibrary(search = "PHOTO", plantId = plant.id))
        assertEquals(images.drop(1), available.data)
        assertFalse(available.hasNext)
        assertEquals(last.data, local.run(PhotoLibrary(page = 2)).data)
        for (image in images) {
            assertEquals(200, local.run(AttachPhoto(documentId = image.id, strainId = plant.strainId)).status)
        }
        assertEquals(first, local.run(Documents(strainId = plant.strainId, photosOnly = true)))
        assertEquals(last, local.run(Documents(page = 2, plantId = plant.id, photosOnly = true)))
        Files.delete(java.nio.file.Path.of(images.first().path!!))
        assertNull((local.run(filter).data.first() as Document).path)
        assertTrue(local.run(Documents()).data.all { (it as Document).path == null })
    }

    @Test
    fun reopenLinkedRecordsAndKeepAccountAndServerProfilesSeparate() {
        val site = local.site()
        val plant = local.plant(site)
        val second = local.run(CreatePlant(site.id, "  ROSE ")).data.single() as Plant
        assertEquals(plant.strainId, second.strainId)
        assertEquals("Rose", second.strain)
        assertNull(second.name)
        assertEquals(plant.strainId, local.run(Strains()).data.single().id)
        val event = local.run(AddEntry(plant.id, "Test", 1700000000000), png).data.single() as JournalEntry
        assertEquals(1700000000000L, event.occurredAt)
        val fileId = checkNotNull(event.documentId)
        val reopened = Profile(ProfileKey.Default)
        val saved = reopened.run(Entries(plant.id)).data.single() as JournalEntry
        assertEquals(event, saved.copy(photoPath = null))
        assertTrue(plant in reopened.run(Plants(site.id)).data)
        val document = reopened.run(OpenDocument(fileId)).data.single() as Document
        assertEquals("image/png", document.mimeType)
        val listed = reopened.run(Documents(plantId = saved.plantId)).data.single() as Document
        assertEquals(document.copy(path = null), listed)
        val exported = reopened.run(ExportDocument(fileId)).data.single() as ExportedDocument
        assertEquals("Canabicultarr-$fileId.png", exported.file.name)
        assertContentEquals(png, Base64.getDecoder().decode(exported.file.content))
        val file = java.io.File(checkNotNull(document.path))
        assertEquals(file.canonicalPath, saved.photoPath)
        assertContentEquals(png, file.readBytes())

        val server = Uuid.random()
        val account = Uuid.random()
        val remote = Profile(ProfileKey.remote(server, account))
        val remoteSite = remote.site()
        assertEquals(404, remote.run(CreatePlant(site.id, "Rose")).status)
        assertEquals(404, remote.run(OpenDocument(fileId)).status)
        assertEquals(404, remote.run(ExportDocument(fileId)).status)
        assertEquals(404, remote.run(AddEntry(plant.id, "Cross-profile"), png).status)
        remote.plant(remoteSite)
        for (key in listOf(ProfileKey.local(account), ProfileKey.remote(server, Uuid.random()),
                ProfileKey.remote(Uuid.random(), account))) {
            val other = Profile(key)
            assertTrue(other.run(Plants(remoteSite.id)).data.isEmpty())
            assertTrue(other.run(Documents()).data.isEmpty())
        }
        val link = ProfileKey.local(Uuid.random())
        Files.createSymbolicLink(root.resolve(link.folder), java.nio.file.Path.of(remote.path.toString()))
        assertFailsWith<IllegalStateException> { Profile(link) }
        assertNull(ProfileKey.parse(""))
        assertNull(ProfileKey.parse("server:../:$account"))
        assertNull(ProfileKey.parse("local:../../profile.sqlite"))
        val external = Files.createTempFile(root, "unrelated", ".png")
        Files.write(external, png)
        assertTrue(file.delete())
        Files.createSymbolicLink(file.toPath(), external)
        assertEquals("missingFile", reopened.run(OpenDocument(fileId)).error)
        assertEquals(listOf(event), reopened.run(Entries(plant.id)).data)
        Files.delete(file.toPath())
        assertEquals("missingFile", reopened.run(OpenDocument(fileId)).error)
        assertEquals(listOf(event), reopened.run(Entries(plant.id)).data)
    }

    @Test
    fun interruptedMigrationRollsBackAndRetryKeepsOriginalSites() {
        DriverManager.getConnection(local.url).use { connection ->
            connection.createStatement().use { sql ->
                sql.execute("CREATE TABLE site(id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, name_key TEXT NOT NULL UNIQUE, created_at TEXT NOT NULL)")
                sql.execute("INSERT INTO site VALUES('old','Existing','existing','2026-01-01T00:00:00Z')")
                sql.execute("PRAGMA user_version=1")
            }
        }
        assertFailsWith<IllegalStateException> {
            JdbcSqliteDriver(local.url, Properties(), ProfileDatabase.Schema, false, AfterVersion(1) {
                error("Interrupted migration")
            })
        }
        DriverManager.getConnection(local.url).use { connection ->
            connection.createStatement().use { sql ->
                assertEquals(1, sql.executeQuery("PRAGMA user_version").getInt(1))
                assertEquals(0, sql.executeQuery("SELECT count(*) FROM sqlite_master WHERE name='plant'").getInt(1))
            }
        }
        val sites = localSites(SiteRequest.ListPage(), { false }, { local.path }, local::open)
        assertEquals(listOf(Site("old", "Existing")), sites.data)
        assertEquals("old", local.plant(sites.data.single()).siteId)
    }

    @Test
    fun stockUpgradeKeepsAllThreeSnapshotsAndExistingDrafts() {
        val resources = listOf("journal", "files", "gallery")
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 7)
            driver.execute(null, "PRAGMA user_version=7", 0)
            val database = ProfileDatabase(driver)
            val snapshots = database.snapshotsQueries
            for (resource in resources) {
                snapshots.initialize("scope", resource, "generation", "v")
                snapshots.publish("v", 1, 2, resource.encodeToByteArray(), "scope", resource, "generation")
            }
            database.siteNotesQueries.enqueue("draft", "scope", "site", "title", "body", 1)
            database.galleryUploadsQueries.enqueue("photo", "scope", "plant", 1, 2, 3)
        }
        local.open().use { driver ->
            val database = ProfileDatabase(driver)
            val snapshots = database.snapshotsQueries
            for (resource in resources) {
                val stored = snapshots.snapshotSlice(0, "scope", resource, "generation").executeAsOne()
                assertContentEquals(resource.encodeToByteArray(), stored.content)
            }
            snapshots.initialize("scope", "stock", "generation", "v")
            database.stockUploadsQueries.enqueue("issue", "scope", "item", byteArrayOf(1))
            assertEquals(3L, database.siteNotesQueries.pendingCount("scope").executeAsOne())
            assertEquals(0L, database.siteNotesQueries.pendingCount("other").executeAsOne())
        }
    }

    @Test
    fun upgradeRetainsExistingFileGrantsAndInvalidatesLegacyReceiptsOnRemoval() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 14)
            driver.execute(null, "PRAGMA user_version=14", 0)
            val database = ProfileDatabase(driver)
            database.siteQueries.insertSite("site", "North", "north", "2026-01-01T00:00:00Z")
            database.recordsQueries.insertDocument("file", "Test.pdf", "application/pdf", 100, 1)
            driver.execute(null, """INSERT INTO shared_device(id,site_id,label,token_digest,expires_at,
                resource_revision,selection_digest,selection_until)
                VALUES ('phone','site','Phone','token',9000,7,'ticket',8000)""", 0)
            database.sharingQueries.grantFile("phone", "file", "a".repeat(64))
        }
        local.open().use { driver ->
            val grants = ProfileDatabase(driver).sharingQueries
            assertEquals(7L, grants.authorized("site", "token", 1).executeAsOne().file_revision)
            assertTrue(grants.validSelection("phone", "ticket", 1).executeAsOne())
            grants.invalidateSelectedFile("phone", "file")
            assertFalse(grants.validSelection("phone", "ticket", 1).executeAsOne())
            assertEquals(8L, grants.authorized("site", "token", 1).executeAsOne().file_revision)
        }
    }

    @Test
    fun upgradePreservesExistingAttachmentReceiptsAndScopesNewConfirmations() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 15)
            driver.execute(null, "PRAGMA user_version=15", 0)
            val care = ProfileDatabase(driver).careUploadsQueries
            for (id in listOf("first", "second")) {
                care.enqueue(id, "scope", "plant", 1, 2, 1, byteArrayOf(1))
            }
            driver.execute(null, "UPDATE care_upload SET document_id='same'", 0)
        }
        local.open().use { driver ->
            val care = ProfileDatabase(driver).careUploadsQueries
            assertEquals(listOf("same", "same"), care.pending("scope").executeAsList().map { it.document_id })
            care.enqueue("third", "scope", "plant", 1, 3, 1, byteArrayOf(2))
            assertEquals(0L, care.attached("same", "scope", "third").value)
            care.enqueue("other", "separate", "plant", 1, 3, 1, byteArrayOf(2))
            assertEquals(1L, care.attached("same", "separate", "other").value)
            assertEquals(0L, care.pauseAttachment("receiptConflict", "separate", "other", 0, 1).value)
        }
    }

    @Test
    fun upgradeBuildsDashboardFromExistingStagesAndRemindersWithoutInventingTraitsOrRooms() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 17)
            driver.execute(null, "PRAGMA user_version=17", 0)
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite("site", "North", "north", "2026-01-01T00:00:00Z")
            with(db.recordsQueries) {
                insertStrain("strain", "Rose", "rose", 1)
                insertPlant("plant", "site", "strain", "Rose 1", 1)
                insertStage("planned", "plant", "planned", 1, 1)
                insertStage("active", "plant", "growth", 2, 2)
                insertReminder("task", "plant", "Check", 3, 2)
            }
        }
        val page = local.run(Plants("site", filter = "due"))
        val row = page.data.single() as Plant
        assertEquals("growth", row.stage)
        val history = local.run(Stages(row.id)).data.map { it as Stage }
        assertEquals(listOf("growth", "planned"), history.map { it.stage })
        assertTrue(history.all { it.actionName == null })
        assertEquals("Check", row.nextReminder)
        assertNull(row.nextReminderStage)
        assertEquals(1L, page.plantCounts!!.active)
        assertNull(row.room)
        assertNull(row.zone)
        assertEquals(StrainTraits(), row.traits)
        val saved = local.run(SaveStrain("Rose", StrainTraits(isF1 = true), row.strainId, 1))
        assertEquals(200, saved.status)
        assertEquals(row.copy(traits = StrainTraits(isF1 = true)), local.run(GetPlant("plant")).data.single())
    }

    @Test
    fun upgradePreservesReadOnlySharesWithoutGrantingNewPermissions() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 16)
            driver.execute(null, "PRAGMA user_version=16", 0)
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite("site", "North", "north", "2026-01-01T00:00:00Z")
            db.recordsQueries.insertItem("item", "Test", "kg", 2, 1)
            driver.execute(null, """INSERT INTO shared_device(id,site_id,label,token_digest,expires_at,share_plants)
                VALUES ('phone','site','Phone','token',9000,1)""", 0)
            db.sharingQueries.grantItem("phone", "item")
        }
        local.open().use { driver ->
            val grants = ProfileDatabase(driver).sharingQueries
            assertEquals(1L, grants.authorized("site", "token", 1).executeAsOne().share_plants)
            assertEquals("item", grants.sharedItems("phone").executeAsOne().id)
            assertTrue(grants.managedItems("phone").executeAsList().isEmpty())
        }
    }

    @Test
    fun upgradeKeepsSharingPrivate() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 12)
            driver.execute(null, "PRAGMA user_version=12", 0)
            ProfileDatabase(driver).siteQueries.insertSite("site", "North", "north", "2026-01-01T00:00:00Z")
            driver.execute(null, """INSERT INTO shared_device(id,site_id,label,token_digest,expires_at)
                VALUES ('phone','site','Phone','token',9000)""", 0)
            driver.execute(null, """INSERT INTO shared_device(id,site_id,code_digest,expires_at)
                VALUES ('pending','site','code',9000)""", 0)
        }
        local.open().use { driver ->
            val grants = ProfileDatabase(driver).sharingQueries
            val previous = grants.authorized("site", "token", 1).executeAsOne()
            assertEquals(0L, previous.share_plants)
            assertEquals(0L, previous.resource_revision)
            assertTrue(grants.sharedItems("phone").executeAsList().isEmpty())
            assertTrue(grants.grantedFiles("phone").executeAsList().isEmpty())
            assertEquals(1L, grants.redeem("Tablet", "another", 9000, "pending", "site", "code", 1).value)
            assertEquals(0L, grants.authorized("site", "another", 1).executeAsOne().share_plants)
        }
    }

    @Test
    fun plantHistoryUpgradeKeepsExistingNotesIndependentOfServerEvents() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 9)
            driver.execute(null, "PRAGMA user_version=9", 0)
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite("site", "North", "north", "2026-01-01T00:00:00Z")
            db.recordsQueries.insertStrain("strain", "Sample", "sample", 1)
            db.recordsQueries.insertPlant("plant", "site", "strain", null, 2)
            driver.execute(null, "INSERT INTO journal_entry VALUES ('old','plant','Local note',NULL,3,4)", 0)
        }
        val note = local.run(Entries("plant")).data.single() as JournalEntry
        assertEquals("Local note", note.note)
        assertNull(note.action)
        assertEquals(201, local.run(AddEntry("plant", "Another note")).status)
        local.open().use {
            assertTrue(ProfileDatabase(it).recordsQueries.importedEntries("plant", ::journalEntry).executeAsList().isEmpty())
        }
    }

    @Test
    fun careUpgradePreservesUnsentStockAndKeepsTheSharedQueueCount() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 8)
            driver.execute(null, "PRAGMA user_version=8", 0)
            ProfileDatabase(driver).stockUploadsQueries.enqueue("issue", "scope", "item", byteArrayOf(1))
        }
        local.open().use { driver ->
            val database = ProfileDatabase(driver)
            assertContentEquals(byteArrayOf(1), database.stockUploadsQueries.pending("scope").executeAsOne().payload)
            database.careUploadsQueries.enqueue("care", "scope", "plant", 1, 2, 0, byteArrayOf(3))
            assertEquals(2L, database.siteNotesQueries.pendingCount("scope").executeAsOne())
            assertEquals(0L, database.siteNotesQueries.pendingCount("other").executeAsOne())
        }
    }

    @Test
    fun strainGalleryUpgradeKeepsPreviousPhotosPrivateAndPagesDistinctAttachments() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 25)
            driver.execute(null, "PRAGMA user_version=25", 0)
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite("site", "North", "north", "2026-01-01T00:00:00Z")
            with(db.recordsQueries) {
                insertStrain("rose", "Rose", "rose", 1)
                insertPlant("parent", "site", "rose", "Parent", 1)
                insertPlant("other", "site", "rose", "Other", 2)
                for (i in 1..21) {
                    insertDocument("photo$i", "$i.png", "image/png", 100, i.toLong())
                    linkPlantFile("parent", "photo$i", null)
                }
                driver.execute(null, """
                    INSERT INTO journal_entry(id, plant_id, note, document_id, occurred_at, created_at)
                    VALUES ('note', 'parent', 'First photo', 'photo1', 1, 1)
                """.trimIndent(), 0)
            }
        }
        assertTrue(local.run(Documents(strainId = "rose")).data.isEmpty())
        assertTrue(local.run(Documents(plantId = "other")).data.isEmpty())
        local.open().use { ProfileDatabase(it).recordsQueries.linkStrainPhoto("rose", "photo21") }
        val parent = Documents(plantId = "parent")
        val first = local.run(parent)
        val second = local.run(parent.copy(page = 2))
        assertTrue(first.hasNext)
        assertFalse(second.hasNext)
        assertEquals((21 downTo 1).map { "photo$it" }, (first.data + second.data).map { it.id })
        assertEquals("photo21", local.run(Documents(plantId = "other")).data.single().id)
    }

    @Test
    fun galleryMigrationPreservesTheJournalAndOutboxButRequiresNewFileTickets() {
        JdbcSqliteDriver(local.url).use { driver ->
            ProfileDatabase.Schema.migrate(driver, 0, 4)
            driver.execute(null, "PRAGMA user_version=4", 0)
            for (resource in listOf("journal", "files")) {
                driver.execute(null, "INSERT INTO sync_snapshot VALUES ('scope', ?, 'generation', 'v', 1, 2, X'01')", 1) {
                    bindString(0, resource)
                }
            }
            ProfileDatabase(driver).galleryUploadsQueries.enqueue("upload", "scope", "plant", 1, 2, 3)
        }
        local.open().use { driver ->
            val database = ProfileDatabase(driver)
            val snapshots = database.snapshotsQueries
            val journal = snapshots.snapshotSlice(0, "scope", "journal", "generation").executeAsOne()
            assertContentEquals(byteArrayOf(1), journal.content)
            assertNull(snapshots.snapshotInfo("scope", "files").executeAsOneOrNull())
            snapshots.initialize("scope", "gallery", "generation", "v")
            assertEquals("v", snapshots.snapshotInfo("scope", "gallery").executeAsOne().directory_version)
            assertEquals("upload", database.galleryUploadsQueries.pendingPhotos("scope").executeAsOne().upload_id)
        }
    }

    @Test
    fun cancelledWritesAndInterruptedFilesLeaveNoBrokenLinks() {
        val plant = local.plant(local.site())
        var checks = 0
        val canceled = local.run(AddEntry(plant.id, "cancel"), png) { ++checks == 3 }
        assertEquals(499, canceled.status)
        assertTrue(local.run(Entries(plant.id)).data.isEmpty())
        assertTrue(local.run(Documents()).data.isEmpty())
        val media = root.resolve("media").toFile()
        assertTrue(media.listFiles()!!.isEmpty())

        val stale = Uuid.random().toString()
        local.open().use { ProfileDatabase(it).recordsQueries.reserveFile(stale) }
        media.resolve(stale).writeBytes(png)
        val pdf = "%PDF-1.7\n%%EOF".toByteArray()
        assertEquals("invalidMedia", local.run(AddEntry(plant.id, "photo"), pdf).error)
        assertTrue(media.listFiles()!!.isEmpty())
        assertEquals("invalidMedia", local.run(AddDocument("Empty"), byteArrayOf()).error)
        val document = local.run(AddDocument("Plan"), pdf).data.single()
        assertEquals(document.id, local.run(Documents()).data.single().id)
    }

    @Test
    fun reschedulingMovesTheSameReminderAndNeverReopensCompletedWork() {
        val plant = local.plant(local.site())
        val before = 1_800_000_000_000L
        val after = before + 86_400_000L
        val original = local.run(AddReminder(plant.id, "Review", before)).data.single() as Reminder
        val change = UpdateReminder(original.id, "  Review notes  ", after)
        assertEquals("invalidName", local.run(change.copy(label = " ")).error)
        assertEquals(422, local.run(change.copy(dueAt = 0)).status)
        assertEquals(original, local.run(Reminders(plant.id)).data.single())

        assertEquals(200, local.run(change).status)
        assertTrue(local.run(Agenda(before, after)).data.isEmpty())
        val updated = local.run(Agenda(after, after + 1)).data.single() as ScheduledReminder
        assertEquals(original.id, updated.id)
        assertEquals(original.copy(label = "Review notes", dueAt = after), local.run(Reminders(plant.id)).data.single())

        assertEquals(200, local.run(CompleteReminder(original.id)).status)
        assertEquals("notFound", local.run(change).error)
        assertTrue(local.run(Agenda()).data.isEmpty())
    }

    @Test
    fun agendaUsesLocalProfileAndExclusiveEndWithStablePagesAfterCompletion() {
        val plant = local.plant(local.site())
        val north = localSites(SiteRequest.Create("North"), { false }, { local.path }, local::open).data.single()
        val other = local.run(CreatePlant(north.id, "Lavender")).data.single() as Plant
        val start = 1800000000000L
        local.run(AddReminder(plant.id, "Before", start - 1))
        val first = local.run(AddReminder(other.id, "Open", start)).data.single()
        val sameTime = List(20) { local.run(AddReminder(plant.id, "Task $it", start + 1)).data.single().id }
        local.run(AddReminder(other.id, "After", start + 2))

        val filter = Agenda(start, start + 2)
        val rows = local.run(filter)
        assertTrue(rows.hasNext)
        val entry = rows.data.first() as ScheduledReminder
        assertEquals(first.id, entry.id)
        assertEquals("North", entry.siteName)
        assertEquals("Lavender", entry.strain)
        assertNull(entry.plantName)
        val last = local.run(filter.copy(page = 2))
        assertFalse(last.hasNext)
        assertEquals(sameTime.sorted(), (rows.data.drop(1) + last.data).map { it.id })
        assertEquals(200, local.run(CompleteReminder(first.id)).status)
        val reopened = Profile(ProfileKey.Default)
        val pending = reopened.run(filter)
        assertFalse(pending.hasNext)
        assertEquals(sameTime.sorted(), pending.data.map { it.id })
        assertTrue(pending.data.all { (it as ScheduledReminder).plantName == "A" })
        assertEquals("Before", (reopened.run(Agenda()).data.first() as ScheduledReminder).label)
        assertTrue(Profile(ProfileKey.local(Uuid.random())).run(Agenda()).data.isEmpty())
        assertEquals(422, local.run(Agenda(start, start)).status)
        assertEquals(422, local.run(Agenda(until = Long.MAX_VALUE)).status)
    }

    @Test
    fun stageHistoryRejectsAdjacentDuplicatesButAllowsReturningToAnEarlierStage() {
        val plant = local.plant(local.site())
        assertEquals("sameStage", local.run(RecordStage(plant.id, "planned")).error)
        assertEquals("sameStage", local.run(RecordStage(plant.id, "planned", plant.createdAt - 1)).error)
        assertEquals(201, local.run(RecordStage(plant.id, "growth")).status)
        assertEquals("sameStage", local.run(RecordStage(plant.id, " growth ")).error)
        assertEquals(201, local.run(RecordStage(plant.id, "custom")).status)
        assertEquals(201, local.run(RecordStage(plant.id, "growth")).status)
        val rows = local.run(Stages(plant.id)).data.map { (it as Stage).stage }
        assertEquals(listOf("growth", "custom", "growth", "planned"), rows)
    }

    @Test
    fun stageDeadlineFollowsTheCurrentStageAndLeavesManualTasksAlone() {
        val plant = local.plant(local.site())
        val due = plant.createdAt + 86_400_000
        val manual = local.run(AddReminder(plant.id, "Review", due)).data.single()
        val change = RecordStage(plant.id, "growth", dueAt = due, reminderLabel = "Review")
        val stage = local.run(change).data.single() as Stage
        assertEquals(due, stage.stageDueAt)
        assertEquals(setOf(manual.id, stage.id), local.run(Agenda()).data.map { it.id }.toSet())
        assertEquals("sameStage", local.run(change).error)
        assertEquals("invalidStageDeadline", local.run(UpdateReminder(stage.id, "Check", stage.startedAt)).error)
        assertEquals(due, (local.run(Stages(plant.id)).data.first() as Stage).stageDueAt)
        assertEquals(200, local.run(UpdateReminder(stage.id, "Check", due + 1000)).status)
        assertEquals(due + 1000, (local.run(Stages(plant.id)).data.first() as Stage).stageDueAt)
        val earlier = change.copy(stage = "old", startedAt = plant.createdAt - 1)
        assertEquals("invalidStageDeadline", local.run(earlier).error)
        assertEquals(201, local.run(earlier.copy(dueAt = null, reminderLabel = null)).status)
        assertEquals(2, local.run(Reminders(plant.id)).data.size)
        assertEquals("invalidName", local.run(change.copy(stage = "custom", reminderLabel = " ")).error)
        assertEquals(stage.id, local.run(Stages(plant.id)).data.first().id)
        assertEquals(2, local.run(Reminders(plant.id)).data.size)
        val next = local.run(change.copy(stage = "custom")).data.single() as Stage
        assertEquals(setOf(manual.id, next.id), local.run(Agenda()).data.map { it.id }.toSet())
        assertEquals(200, local.run(CompleteReminder(next.id)).status)
        assertTrue(local.run(Stages(plant.id)).data.all { (it as Stage).stageDueAt == null })
        assertEquals(manual, local.run(Reminders(plant.id)).data.single())
    }

    @Test
    fun rejectsInvalidStageDeadlinesBeforeChangingHistory() {
        val plant = local.plant(local.site())
        val change = RecordStage(plant.id, "growth", dueAt = plant.createdAt + 10000, reminderLabel = "Check")
        for (invalid in listOf(change.copy(dueAt = null), change.copy(reminderLabel = null),
            change.copy(dueAt = plant.createdAt), change.copy(stage = "archived"), change.copy(dueAt = Long.MAX_VALUE))) {
            assertEquals("invalidStageDeadline", local.run(invalid).error)
        }
        assertEquals(1, local.run(Stages(plant.id)).data.size)
        assertTrue(local.run(Agenda()).data.isEmpty())
    }

    @Test
    fun cycleReminderAndImmutableStockLedgerSurviveReopening() {
        val plant = local.plant(local.site())
        assertEquals("planned", plant.stage)
        local.run(RecordStage(plant.id, "custom"))
        assertEquals("custom", (local.run(Plants(plant.siteId)).data.single() as Plant).stage)
        assertEquals(2, local.run(Stages(plant.id)).data.size)
        val reminder = local.run(AddReminder(plant.id, "Inspect", 1800000000000)).data.single()
        assertEquals(reminder, local.run(Reminders(plant.id)).data.single())
        assertEquals(200, local.run(CompleteReminder(reminder.id)).status)
        assertTrue(local.run(Reminders(plant.id)).data.isEmpty())

        val item = local.run(CreateItem("Containers", "units")).data.single() as StockItem
        val first = local.run(MoveStock(item.id, 12)).data.single()
        assertEquals(422, local.run(MoveStock(item.id, Long.MAX_VALUE)).status)
        assertEquals("insufficientStock", local.run(MoveStock(item.id, -13)).error)
        var checks = 0
        assertEquals(499, local.run(MoveStock(item.id, -5)) { ++checks == 3 }.status)
        assertEquals(12L, (local.run(Items()).data.single() as StockItem).balance)
        assertEquals(item.copy(balance = 12L), local.run(GetItem(item.id)).data.single())
        assertEquals(404, Profile(ProfileKey.local(Uuid.random())).run(GetItem(item.id)).status)
        assertEquals(listOf(first), local.run(Movements(item.id)).data)
    }

    @Test
    fun standaloneStockUsesTheStoredPrecisionAndRejectsRoundingOrOverdrawing() {
        val roll = local.run(CreateItem("Wire", "m", 3)).data.single()
        fun record(kind: String, quantity: String) = local.run(RecordMovement(roll.id, kind, quantity))
        assertEquals(2375L, (record("receipt", "2,375").data.single() as Movement).delta)
        assertEquals(-125L, (record("issue", "0.125").data.single() as Movement).delta)
        assertEquals("insufficientStock", record("issue", "2.251").error)
        assertEquals(422, record("invalid", "2").status)
        for (invalid in listOf("0", "-1", "1.5,2", ".015", "1.0001", "1e2", "99999999999999999")) {
            assertEquals("invalidQuantity", record("receipt", invalid).error)
        }
        assertEquals(2250L, (local.run(GetItem(roll.id)).data.single() as StockItem).balance)
        assertEquals(2, local.run(Movements(roll.id)).data.size)
        val piece = local.run(CreateItem("Box", "piece", 0)).data.single()
        assertEquals("invalidQuantity", local.run(RecordMovement(piece.id, "receipt", "1.5")).error)
        val fine = local.run(CreateItem("Powder", "kg", 6)).data.single()
        val movement = local.run(RecordMovement(fine.id, "receipt", "0.000001")).data.single() as Movement
        assertEquals(1L, movement.delta)
    }

    @Test
    fun sqliteFullDoesNotPartiallyWriteARecord() {
        JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema).use { driver ->
            val db = ProfileDatabase(driver)
            val store = RecordStore(db, Path(root.toString())) {}
            fun pragma(sql: String) = driver.executeQuery(null, sql, { cursor ->
                check(cursor.next().value)
                QueryResult.Value(checkNotNull(cursor.getLong(0)))
            }, 0).value
            db.siteQueries.insertSite("site", "Example", "example", "2026-01-01T00:00:00Z")
            val plant = store.execute(CreatePlant("site", "Rose")).data.single()
            // Table rebuilds during migration can leave reusable pages below the page cap.
            driver.execute(null, "VACUUM", 0)
            assertEquals(0, pragma("PRAGMA freelist_count"))
            val pages = pragma("PRAGMA page_count")
            assertEquals(pages, pragma("PRAGMA max_page_count=$pages"))
            // SQLite auto-rolls back on SQLITE_FULL. Observe that first error before JDBC retries rollback.
            var sqliteCode: Int? = null
            val observed = object : SqlDriver by driver {
                override fun close() = Unit // Keep the connection alive to check the in-memory database.
                override fun execute(
                    identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?,
                ): QueryResult<Long> = try {
                    driver.execute(identifier, sql, parameters, binders)
                } catch (failure: java.sql.SQLException) {
                    sqliteCode = failure.errorCode
                    throw failure
                }
            }
            val response = localCall({ false }, { observed }) { database, check ->
                RecordStore(database, local.path, check).execute(AddEntry(plant.id, "界".repeat(2000)), png)
            }
            assertEquals(13, sqliteCode) // SQLITE_FULL
            assertEquals(RecordResult(500, error = "storageUnavailable"), response)
            assertTrue(store.execute(Entries(plant.id)).data.isEmpty())
            assertTrue(store.execute(Documents()).data.isEmpty())
            assertTrue(root.resolve("media").toFile().listFiles()!!.isEmpty())
            pragma("PRAGMA max_page_count=500")
            assertEquals(201, store.execute(AddEntry(plant.id, "Retry"), png).status)
            assertNotNull((store.execute(Entries(plant.id)).data.single() as JournalEntry).photoPath)
        }
    }
}
