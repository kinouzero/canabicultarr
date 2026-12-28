package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.test.*

class GuestHistoryTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val grants = db.sharingQueries
    private val now = 1_798_500_000_000L
    private val site = idForRecord()
    private val other = idForRecord()
    private val plants = PlantBrowser(db) {}

    init {
        db.siteQueries.insertSite(site, "Shared", "shared", "2026-01-01T00:00:00Z")
        db.siteQueries.insertSite(other, "Private", "private", "2026-01-01T00:00:00Z")
    }

    private fun pair() = idForRecord().also {
        grants.invite(it, site, "pending", now + 100, 1)
        grants.redeem("Tablet", it, now + 1000, it, site, "pending", now)
        grants.setWorkspaceAccess(1, site, it, now)
    }

    private val device = pair()

    @AfterTest fun close() = driver.close()

    private fun controller(query: Workspace, at: Long = now) =
        WorkspaceController(db, query, at, plants, RecordStore(db, null, at) {}, {})

    private fun read(query: Workspace, phone: String = device, location: String = site) = db.transactionWithResult {
        assertNotNull(controller(query).guestHistory(location, phone)).also { result ->
            val panel = assertNotNull(result.panel)
            assertTrue(panel.searchable && panel.fields.isEmpty() && panel.action.isEmpty() && !panel.canExport)
            assertTrue(panel.rows.all { it.id.isEmpty() && it.screen.isEmpty() && it.thumbnail == null })
        }
    }

    private fun plant(parent: String = site, createdAt: Long = now - 100) =
        (plants.create(CreatePlant(parent, "Rose", "Flora"), createdAt).data.single() as Plant).id

    private fun periods(screen: String, id: String = ""): List<Row> {
        val picker = controller(Workspace(screen, id))
        val menu = if (screen.startsWith("guest")) picker.guestHistory(site, device) else picker.execute()
        val panel = assertNotNull(menu?.panel)
        assertEquals(listOf("stockLast7", "stockLast30", "stockLast90", "stockAllTime"), panel.rows.map { it.label })
        assertTrue(panel.rows.all { it.screen == screen.removeSuffix("Periods") })
        return panel.rows
    }

    @Test fun sitePeriodsFilterBeforePagingAndKeepTheOriginalCutoffOnRefresh() {
        val since = now - 7 * STAGE_DAY_MS
        fun note(at: Long, text: String = "Sample") {
            grants.insertNote(idForRecord(), site, device, idForRecord(), text, "Reading", at)
        }
        note(since - 1)
        note(since)
        repeat(50) { note(now - it) }
        note(now, "Unrelated")
        val week = periods("guestJournalPeriods").first()
        val query = Workspace(week.screen, week.id, search = "sample")
        val first = read(query)
        assertTrue(first.hasNext)
        assertEquals(50, first.panel!!.rows.size)
        note(now + 1)
        val next = controller(query.copy(page = 2), now + 10).guestHistory(site, device)!!
        assertFalse(next.hasNext)
        assertEquals(since, next.panel!!.rows.single().at)
        for (invalid in listOf("8:$now", "7:", "7:${now + 1}", "$other:7:$now")) {
            assertEquals(422, assertFailsWith<LocalFailure> { read(query.copy(id = invalid)) }.status)
        }
    }

    @Test fun grantedHistoryShowsOnlyTheLatestTextAndNoCorrectionControls() {
        val id = plant()
        grants.grantHistory(device, id)
        val event = idForRecord()
        db.recordsQueries.insertEntry(event, id, "Original", null, now, now, null)
        db.journalReviewQueries.correct(event, "Updated", "Private reason", now)
        val link = periods("guestPlantHistoryPeriods", id).first()
        val result = read(Workspace(link.screen, link.id, search = "updated")).panel!!
        assertEquals(listOf("Updated"), result.rows.map { it.detail })
        assertTrue(result.rows.single().screen.isEmpty())
        assertFalse(result.toString().contains("Private reason"))
        assertFalse(result.toString().contains("Original"))
    }

    @Test fun localAndGuestWindowLinksScopeNotesAndRecheckAccessOnEveryRequest() {
        val id = plant(createdAt = now - 120 * STAGE_DAY_MS)
        grants.grantHistory(device, id)
        for (days in listOf(7, 30, 90, 91)) {
            val at = now - days * STAGE_DAY_MS
            db.recordsQueries.insertEntry(idForRecord(), id, "Note $days", null, at, at, null)
        }
        db.recordsQueries.insertStage(idForRecord(), id, "growth", now - 8 * STAGE_DAY_MS, now)
        db.recordsQueries.insertEntry(idForRecord(), plant(other), "Note foreign", null, now, now, null)
        for ((screen, scope) in listOf("guestPlantHistoryPeriods" to id, "journalPeriods" to site, "plantHistoryPeriods" to id)) {
            periods(screen, scope).forEachIndexed { index, row ->
                val request = Workspace(row.screen, row.id, search = "note")
                val result = if (screen.startsWith("guest")) read(request) else controller(request).execute()
                assertEquals(index + 1, result.panel!!.rows.size, screen)
            }
        }
        val choices = periods("guestPlantHistoryPeriods", id)
        val week = Workspace(choices[0].screen, choices[0].id)
        assertEquals(listOf("Note 7"), read(week).panel!!.rows.map { it.detail })
        assertEquals("growth", read(week.copy(id = choices[1].id)).panel!!.rows.single { it.badge.isNotEmpty() }.badge)
        grants.removeHistory(device, id)
        assertFailsWith<LocalFailure> { read(week) }
        assertFailsWith<LocalFailure> { periods("guestPlantHistoryPeriods", id) }
        grants.grantHistory(device, id)
        db.recordsQueries.insertStage(idForRecord(), id, "archived", now, now)
        assertFailsWith<LocalFailure> { read(week) }
        assertFailsWith<LocalFailure> { periods("guestPlantHistoryPeriods", id) }
    }

    @Test fun siteJournalFiltersBeforePagingAndNeverIncludesOtherSitesOrPlantNotes() {
        repeat(51) {
            grants.insertNote(idForRecord(), site, device, idForRecord(), "Visit $it", "Checked", now - it)
        }
        grants.insertNote(idForRecord(), site, device, idForRecord(), "Reading", "50%_full", now - 100)
        grants.insertNote(idForRecord(), other, device, idForRecord(), "Visit private", "Checked", now + 1)
        db.recordsQueries.insertEntry(idForRecord(), plant(), "Visit plant", null, now, now, null)
        val query = Workspace("guestJournal", search = "VISIT")
        val first = read(query)
        assertTrue(first.hasNext)
        assertEquals((0..49).map { "Visit $it" }, first.panel!!.rows.map { it.name })
        val second = read(query.copy(page = 2))
        assertFalse(second.hasNext)
        assertEquals("Visit 50", second.panel!!.rows.single().name)
        val match = read(query.copy(search = "%_")).panel!!.rows.single()
        assertEquals(Row(name = "Reading", detail = "50%_full", at = now - 100), match)
        assertFailsWith<LocalFailure> { read(query.copy(id = other)) }
        assertFailsWith<LocalFailure> { read(query, location = other) }
        assertFailsWith<LocalFailure> { read(query.copy(save = true)) }
    }

    @Test fun timelineMergesStagesAndNotesWithoutSharingDocumentMetadataOrOtherStages() {
        val id = plant()
        val document = idForRecord()
        val stage = "local-" + idForRecord()
        val event = idForRecord()
        db.customStagesQueries.add(stage, "Visible", "visible", 2)
        db.customStagesQueries.add("local-" + idForRecord(), "Private", "private", 3)
        with(db.recordsQueries) {
            insertDocument(document, "Private.png", "image/png", 64, now)
            insertEntry(idForRecord(), id, "Note", document, now, now, null)
            insertStage(event, id, stage, now - 10, now - 10)
            insertEntry(idForRecord(), plant(), "Other plant", null, now, now, null)
        }
        grants.grantHistory(device, id)
        val query = Workspace("guestPlantHistory", id)
        assertTrue(controller(query).canReadHistory(device, id))
        val page = read(query).panel!!
        assertEquals(mapOf(stage to "Visible"), page.stageNames)
        assertEquals(listOf("", stage, "planned"), page.rows.map { it.badge })
        assertEquals(Row("noteBody", detail = "Note", at = now), page.rows.first())
        assertEquals(now - 10, page.rows[1].at)
        assertEquals(stage, read(query.copy(search = "visible")).panel!!.rows.single().badge)
        assertTrue(read(query.copy(search = "Private")).panel!!.rows.isEmpty())
        assertFailsWith<LocalFailure> { read(query.copy(save = true)) }
    }

    @Test fun previewsRequireIndividualHistoryAndOnlyExpandSharedProperties() {
        val traits = StrainTraits("hybrid", "regular", notes = "Private", sourceUrl = "https://private.example.test/")
        db.saveStrain(RecordRequest.SaveStrain("Rose", traits), now - 200)
        val current = plant()
        val body = "{plant} · {location} · {strain} · {genetics} {strainNotes}{link}{nextReminder}{actionName}"
        db.workspaceQueries.insertPreset(idForRecord(), "templates", "Shared", "shared", body)
        db.workspaceQueries.insertPreset(idForRecord(), "templates", "Other", "other", "{ref}")
        db.recordsQueries.insertReminder(idForRecord(), current, "Private reminder", now + 1000, now)
        val query = Workspace("guestTemplatePreviews", current, search = "shared")
        fun links() = controller(Workspace("guestPlant", current)).guestPlants(site, device, emptySet())!!.panel!!.rows
        assertTrue(links().none { it.screen == query.screen })
        assertFailsWith<LocalFailure> { read(query) }
        grants.grantHistory(device, current)
        assertEquals(current, links().single { it.screen == query.screen }.id)
        assertEquals("Flora · Shared · Rose · hybrid", read(query).panel!!.rows.single { it.name == "Shared" }.detail)
        assertFailsWith<LocalFailure> { read(query, pair()) }
        assertFailsWith<LocalFailure> { read(query.copy(id = plant(other))) }
        assertFailsWith<LocalFailure> { read(query.copy(save = true)) }
        grants.removeHistory(device, current)
        assertFailsWith<LocalFailure> { read(query) }
    }

    @Test fun directLinksRequireTheSameLivePlantAndDeviceGrantOnEveryRead() {
        val id = plant()
        val query = Workspace("guestPlantHistory", id)
        fun denied(request: Workspace = query, phone: String = device) {
            assertFalse(controller(request).canReadHistory(phone, request.id))
            assertEquals(404, assertFailsWith<LocalFailure> { read(request, phone) }.status)
        }
        denied()
        grants.grantHistory(device, id)
        denied(phone = pair())
        denied(query.copy(id = plant(other)))
        denied(query.copy(id = plant()))
        grants.removeHistory(device, id)
        denied()
        grants.grantHistory(device, id)
        grants.setWorkspaceAccess(0, site, device, now)
        denied()
        grants.setWorkspaceAccess(1, site, device, now)
        db.recordsQueries.insertStage(idForRecord(), id, "archived", now, now)
        denied()
        val imported = plant()
        grants.grantHistory(device, imported)
        db.recordsQueries.insertJournal(idForRecord(), imported, "Remote", null, now, now, "{}", null, null)
        denied(query.copy(id = imported))
        assertEquals(422, assertFailsWith<LocalFailure> { read(query.copy(id = "")) }.status)
    }
}
