package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.util.sha256
import java.nio.file.Files
import java.util.Properties
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.io.files.Path
import kotlinx.serialization.json.*

class GuestPermissionsTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val grants = db.sharingQueries
    private val now = 1_798_500_000_000L
    private val site = RemoteSite(idForRecord(), "Garden")
    private val device = idForRecord()
    private val plants = PlantBrowser(db) {}
    private val token = "b".repeat(64)

    init {
        db.siteQueries.insertSite(site.id, site.name, "garden", "2026-01-01T00:00:00Z")
        grants.invite(device, site.id, "pending", now + 100, 1)
        grants.redeem("Tablet", digest(token), now + 1000, device, site.id, "pending", now)
        grants.setWorkspaceAccess(1, site.id, device, now)
    }

    @AfterTest fun close() = driver.close()

    private fun host(query: Workspace) = db.transactionWithResult {
        WorkspaceController(db, query, now, plants, RecordStore(db, null, now) {}, {}, deviceSchedules = true).execute()
    }

    private fun enable(vararg rights: GuestPrivilege): Workspace {
        val link = host(Workspace("sharedDevices", site.id)).panel!!.rows.single { it.screen == "sharedDeviceAccess" }
        val fields = GuestPrivilege.entries.associate { it.name to (it in rights).toString() } + ("confirm" to "true")
        val request = Workspace(link.screen, link.id, save = true, values = fields)
        assertEquals(200, host(request).status)
        return request
    }

    private fun guest(query: Workspace) = db.transactionWithResult { db.guestWorkspace(site, device, query, now) }

    private fun panel(screen: String, id: String = "") = guest(Workspace(screen, id)).panel()
    private fun SharingReply.panel() = Json.decodeFromJsonElement<Panel>(assertNotNull(data, error).jsonObject.getValue("panel"))
    private fun Panel.link(screen: String) = rows.single { it.screen == screen }
    private fun Row.open() = panel(screen, id)
    private fun Row.save(vararg changes: Pair<String, String>) {
        val values = open().fields.associate { it.key to it.value } + changes
        assertEquals(200, guest(Workspace(screen, id, save = true, values = values)).status)
    }

    private fun plant() = (plants.create(RecordRequest.CreatePlant(site.id, "Rose", "Flora"), now).data.single() as Plant).id

    @Test fun roomEditorsAndDestinationsAreRestrictedToThePairedSiteAndRequireFreshConsent() {
        assertTrue(panel("guestLocations").rows.none { it.screen == "guestNewRoom" })
        assertFailsWith<LocalFailure> { panel("guestNewRoom") }
        val change = enable(GuestPrivilege.PLACES)
        assertEquals(409, assertFailsWith<LocalFailure> { host(change) }.status)
        panel("guestLocations").link("guestNewRoom").save("name" to "East")
        val room = panel("guestLocations").link("guestRoom")
        room.open().link("guestNewZone").save("name" to "Upper")
        val zone = room.open().link("guestZone")
        zone.open().link("guestEditZone").save("name" to "Upper shelf")
        val moves = panel("guestHome").link("guestStageMoves").open()
        val targets = moves.rows.first { it.screen == "guestMoveTargets" }.open()
        val target = targets.rows.single { it.id.endsWith(zone.id) }
        target.save()
        val destination = db.stagePlanQueries.stageDestinations(site.id).executeAsOne()
        assertEquals("Upper shelf", destination.zone)

        val other = idForRecord()
        val foreign = idForRecord()
        db.siteQueries.insertSite(other, "Private", "private", "2026-01-01T00:00:00Z")
        db.dashboardQueries.insertRoom(foreign, other, "West", "west")
        assertFailsWith<LocalFailure> { panel("guestEditRoom", foreign) }
        assertFailsWith<LocalFailure> { panel("guestMoveTarget", target.id.substringBefore(':') + ":r$foreign") }
        assertFailsWith<LocalFailure> { panel("guestOwnNewEventType") }
        enable()
        assertFailsWith<LocalFailure> { target.open() }
        assertFailsWith<LocalFailure> { panel("guestEditRoom", room.id) }
    }

    @Test fun entryCorrectionsRequireBothGrantsAndNeverExposeThePrivateRevisionHistory() {
        val id = plant()
        val entry = idForRecord()
        db.recordsQueries.insertEntry(entry, id, "Original", null, now, now, null)
        db.journalReviewQueries.correct(entry, "Updated", "Private reason", now)
        enable(GuestPrivilege.CORRECTIONS)
        assertFailsWith<LocalFailure> { panel("guestEntryReview", entry) }
        grants.grantHistory(device, id)
        val review = panel("guestPlantHistory", id).link("guestEntryReview").open()
        assertFalse(review.toString().contains("Private reason"))
        val correction = review.link("guestEntryCorrect")
        correction.save("note" to "Revised", "reason" to "Copy error")
        assertEquals("Revised", db.journalReviewQueries.entry(entry).executeAsOne().note)
        assertEquals(409, assertFailsWith<LocalFailure> { correction.open() }.status)
        grants.removeHistory(device, id)
        assertFailsWith<LocalFailure> { panel("guestEntryReview", entry) }
    }

    @Test fun deviceMayWithdrawOnlyItsOwnUnchangedDraftsWithConfirmation() {
        val privatePlant = plant()
        enable(GuestPrivilege.REMOVAL)
        assertTrue(panel("guestPlant", privatePlant).rows.none { it.screen == "guestRemovePlant" })
        panel("guestPlants").link("guestNewPlant").save("strain" to "Linden", "quantity" to "2")
        val added = panel("guestPlants").rows.filter { it.screen == "guestPlant" && it.id != privatePlant }
        val remove = added.first().open().link("guestRemovePlant")
        assertFailsWith<LocalFailure> { remove.save("confirm" to "false") }
        remove.save("confirm" to "true")
        assertFailsWith<LocalFailure> { plants.get(added.first().id) }
        val stale = added.last().open().link("guestRemovePlant")
        db.recordsQueries.insertEntry(idForRecord(), added.last().id, "Private", null, now, now, null)
        assertFailsWith<LocalFailure> { stale.save("confirm" to "true") }
        assertEquals(added.last().id, plants.get(added.last().id).id)
    }

    @Test fun onlyOwnStrainsCanBeEditedArchivedOrRestoredAndCrossSiteUseClosesTheGrant() {
        val hostOwned = plants.get(plant()).strainId
        assertFailsWith<LocalFailure> { panel("guestNewStrain") }
        enable(GuestPrivilege.STRAINS)
        assertFailsWith<LocalFailure> { panel("guestEditStrain", "$hostOwned:1") }
        panel("guestStrains").link("guestNewStrain").save("name" to "Own", "classification" to "hybrid")
        fun mine() = panel("guestContributions").link("guestEditStrain")
        val first = mine()
        first.save("f1" to "true")
        assertTrue(db.localStrainById(first.id.substringBefore(':')).traits.isF1)
        assertFailsWith<LocalFailure> { first.open() }
        val plan = mine().open().link("guestStrainPlan").open()
        plan.rows.single { it.label == "growth" }.save("days" to "30", "reminder" to "Review")
        val archive = mine().open().link("guestArchiveStrain")
        assertFailsWith<LocalFailure> { archive.save("confirm" to "false") }
        archive.save("confirm" to "true")
        mine().open().link("guestRestoreStrain").save("confirm" to "true")
        val previous = mine()
        val second = idForRecord()
        db.siteQueries.insertSite(second, "Private", "private", "2026-01-01T00:00:00Z")
        plants.create(RecordRequest.CreatePlant(second, "Own"), now)
        assertFailsWith<LocalFailure> { previous.open() }
        assertTrue(panel("guestContributions").rows.none { it.screen == "guestEditStrain" })
    }

    @Test fun seedStockLinkMirrorsTheLiveItemScope() {
        val id = plant()
        val strain = plants.get(id).strainId
        val stock = idForRecord()
        db.recordsQueries.insertItem(stock, "Shared seeds", "piece", 0, now)
        db.workspaceQueries.linkStock(strain, stock)
        fun seeds() = panel("guestStrain", strain).rows.singleOrNull { it.label == "stockForStrain" }
        assertNull(seeds())
        grants.grantItem(device, stock)
        assertTrue(assertNotNull(seeds()).name.contains("Shared seeds"))
        assertTrue(assertNotNull(seeds()).screen.isEmpty())
        grants.setManagement(1, device, stock)
        assertEquals(stock, panel("guestStrain", strain).link("guestStockPlaces").id)
        grants.removeItem(device, stock)
        assertNull(seeds())
    }

    @Test fun reminderSourcesArePerDeviceAndDoNotChangeThePlantDeadline() {
        val id = plant()
        val cycle = idForRecord()
        db.recordsQueries.insertStage(cycle, id, "growth", now, now)
        db.recordsQueries.insertReminder(idForRecord(), id, "Manual", now - 1, now)
        db.recordsQueries.insertReminder(cycle, id, "Cycle", now + 60_000, now)
        fun reminders() = panel("guestReminders").rows.filter { it.screen == "guestPlant" }.map { it.detail }
        val sources = panel("guestReminderSettings").link("guestReminderSources")
        assertEquals(listOf("Manual", "Cycle"), reminders())
        sources.save("manual" to "false")
        assertEquals(listOf("Cycle"), reminders())
        sources.save("manual" to "true", "cycle" to "false")
        assertEquals(listOf("Manual"), reminders())
        assertEquals("Cycle", panel("guestPlant", id).rows.single { it.label == "nextReminder" }.detail)
        assertEquals(1, panel("guestDashboard").link("guestPlants").locationCounts?.total)
        assertNull(db.siteNotificationsQueries.settings(site.id).executeAsOneOrNull())
    }

    @Test fun onlyExplicitlyManagedItemsGainMetadataEditing() {
        val editable = idForRecord()
        val readOnly = idForRecord()
        for (item in listOf(editable, readOnly)) {
            db.recordsQueries.insertItem(item, item.take(8), "ml", 2, now)
            grants.grantItem(device, item)
        }
        grants.setManagement(1, device, editable)
        assertFailsWith<LocalFailure> { panel("guestItem", editable) }
        enable(GuestPrivilege.STOCK)
        assertFailsWith<LocalFailure> { panel("guestItem", readOnly) }
        val edit = panel("guestStockPlaces", editable).link("guestItem").open().link("guestStockIdentity")
        edit.save("name" to "New name")
        assertEquals("New name", db.recordsQueries.item(editable, ::StockItem).executeAsOne().name)
        grants.setManagement(0, device, editable)
        assertFailsWith<LocalFailure> { panel("guestItem", editable) }
    }

    @Test fun contributionsCanBeEditedAndRemovedUntilTheHostTakesOverOrRevokesAccess() {
        enable(GuestPrivilege.PRESETS)
        for (kind in listOf("Template", "CareType", "EventType", "MeasureType")) {
            fun own() = panel("guest${kind}s").link("guestOwn$kind")
            val add = panel("guest${kind}s").link("guestOwnNew$kind")
            if (kind == "Template") add.save("name" to kind, "body" to "{plant}")
            else add.save("name" to kind)
            own().save("name" to "New $kind")
            val changed = own()
            assertEquals("New $kind", changed.name)
            val delete = changed.open().rows.single { it.screen.startsWith("guestOwn") }
            if (kind == "CareType") delete.save() else delete.save("confirm" to "true")
            assertFailsWith<LocalFailure> { changed.open() }
        }
        panel("guestTemplates").link("guestOwnNewTemplate").save("name" to "Note", "body" to "{plant}")
        val link = panel("guestTemplates").link("guestOwnTemplate")
        val id = link.id.substringBefore(':')
        db.workspaceQueries.editPreset("Host", "host", "Host content", id, "templates")
        assertFailsWith<LocalFailure> { link.open() }
        assertEquals("Host", panel("guestTemplates").link("guestTemplate").name)
        enable()
        assertFailsWith<LocalFailure> { panel("guestOwnNewTemplate") }
        assertEquals(0, db.guestPermissionsQueries.countOwned(device).executeAsOne())
    }

    @Test fun sharedFilesUsePrivateCopiesAndRollBackFailedSubmissions() {
        val dir = Files.createTempDirectory("guest-media").toFile()
        try {
            val storage = MediaStore(Path(dir.path), db.recordsQueries)
            val host = SharedSite(db, site.id, object : Clock {
                override fun now() = Instant.fromEpochMilliseconds(now)
            }, storage)
            val bytes = byteArrayOf(-1, -40, -1, -39)
            val doc = Document(idForRecord(), "Image.jpg", "image/jpeg", bytes.size.toLong(), now)
            storage.save(listOf(PendingDocument(doc, bytes)), {}) { Unit }
            grants.grantFile(device, doc.id, sha256(bytes).toHexString())
            val id = plant()
            grants.grantHistory(device, id)
            enable(GuestPrivilege.FILES, GuestPrivilege.PLACES)
            val access = host.execute("""{"operation":"sites","token":"$token"}""", false).data!!.jsonObject
            val version = access.getValue("version").jsonPrimitive.content
            fun run(request: Workspace, envelope: GuestRequest = GuestRequest(version, request)): SharingReply {
                val body = Json.encodeToString(envelope)
                return host.execute("""{"operation":"workspace","token":"$token","body":$body}""", false)
            }
            val library = run(Workspace("serverHome")).panel().link("guestFiles")
            val file = run(Workspace(library.screen)).panel().link("guestFileInfo")
            assertEquals(doc.id, file.id)
            val edit = run(Workspace(file.screen, file.id)).panel()
            val fields = edit.fields.associate { it.key to it.value } + ("description" to "Original")
            val metadata = Workspace(file.screen, file.id, save = true, values = fields)
            assertEquals(200, run(metadata).status)
            assertEquals(409, run(metadata).status)
            assertEquals("Original", db.recordsQueries.localDocument(doc.id).executeAsOne().description)
            val privateFolder = FileExplorer(db.foldersQueries, storage)
                .save(RecordRequest.SaveFolder("Private"), now).data.single()
            fun Row.openRemote() = run(Workspace(screen, this.id)).panel()
            fun Row.submitRemote(vararg values: Pair<String, String>) =
                run(Workspace(screen, this.id, save = true, values = values.toMap()))
            val move = file.openRemote().link("guestMoveFile")
            val destinations = move.openRemote()
            assertFalse(destinations.toString().contains("Private"))
            assertEquals(422, move.submitRemote("destination" to privateFolder.id).status)
            assertEquals(200, destinations.link("guestNewFolder").submitRemote("name" to "Album").status)
            assertEquals(409, move.submitRemote("destination" to "root").status)
            val filter = Workspace("guestFiles", search = "album")
            assertEquals(file.id, run(filter).panel().link("guestFileInfo").id)
            val archive = file.openRemote().link("guestFileArchive")
            assertEquals(200, archive.submitRemote("confirm" to "true").status)
            assertEquals("archivedFiles", run(filter).panel().link("guestFileInfo").badge)
            assertEquals(409, archive.submitRemote("confirm" to "true").status)
            assertEquals(200, file.openRemote().link("guestFileArchive").submitRemote("confirm" to "true").status)

            val note = Workspace("guestUseTemplate", id, save = true, values = mapOf("note" to "Sample", "guestFile" to doc.id))
            val noteForm = run(note.readOnly()).panel()
            assertEquals(doc.id, noteForm.fields.single { it.key == "guestFile" }.options.single().value)
            val stale = GuestRequest(version, note, idForRecord(), noteForm.guestRevision(), now - 60_000)
            assertEquals(409, run(note, stale).status)
            assertEquals(0, db.guestPermissionsQueries.copyCount(device).executeAsOne())
            val operation = GuestRequest(version, note, idForRecord(), noteForm.guestRevision(), now)
            repeat(2) { assertEquals(200, run(note, operation).status) }
            assertEquals(1, db.guestPermissionsQueries.copyCount(device).executeAsOne())
            assertEquals(doc.id, grants.grantedFiles(device).executeAsOne().id)
            assertTrue(db.recordsQueries.plantFiles(id, listOf(doc.id)).executeAsList().isEmpty())
            db.recordsQueries.insertStage(idForRecord(), id, "growth", now, now)
            val water = run(Workspace("guestPlant", id)).panel().link("guestWater")
            val waterForm = water.openRemote().fields.associate { it.key to it.value } + mapOf(
                "caption" to "Water", "detail" to "1", "guestFile" to doc.id)
            assertEquals(200, run(Workspace(water.screen, water.id, save = true, values = waterForm)).status)
            assertEquals(2, db.guestPermissionsQueries.copyCount(device).executeAsOne())
            grants.removeHistory(device, id)
            assertFalse(run(note).status in 200..299)
            assertEquals(2, db.guestPermissionsQueries.copyCount(device).executeAsOne())
            val photo = run(Workspace("guestLocations")).panel().link("guestSitePhoto")
            assertEquals(200, photo.submitRemote("guestFile" to doc.id, "confirm" to "true").status)
            fun cover() = db.locationEditQueries.locationCoverLinks("site", site.id, null).executeAsList().first().id
            val first = cover()
            assertNotEquals(doc.id, first)
            assertEquals(200, photo.submitRemote("guestFile" to doc.id, "confirm" to "true", "cover" to "true").status)
            assertNotEquals(first, cover())
            grants.removeFile(device, doc.id)
            assertFalse(run(Workspace(file.screen, file.id)).status in 200..299)
        } finally {
            dir.deleteRecursively()
        }
    }
}
