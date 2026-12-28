package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlinx.coroutines.runBlocking
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class WorkspaceMonitoringTest {
    private val root = createTempDirectory()
    private val path = ProfileKey.Default.directory(root.toString())
    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private fun site(name: String) = localSites(SiteRequest.Create(name), { false }, { path }, ::open).data.single()
    private fun execute(request: RecordRequest, desktop: Boolean = true) = localCall({ false }, ::open) { db, check ->
        RecordStore(db, path, check).execute(request, deviceSchedules = desktop)
    }
    private fun panel(screen: String, id: String) = assertNotNull(execute(Workspace(screen, id)).panel, screen)
    private fun save(screen: String, id: String, vararg edits: Pair<String, String>): RecordResult {
        val fields = panel(screen, id).fields.associate { it.key to it.value }
        return execute(Workspace(screen, id, save = true, values = fields + edits))
    }

    private val site = site("South")
    private val first = execute(CreatePlant(site.id, "Rose", "A")).data.single() as Plant

    @AfterTest fun cleanUp() {
        root.toFile().deleteRecursively()
    }

    private fun device(): String {
        assertEquals(200, save("newDevice", first.id, "name" to "Probe").status)
        return panel("plantDevices", first.id).rows.single { it.screen == "device" }.id
    }

    @Test fun desktopCommandsVerifyStateAndRequireSeparateConsentForScheduling() = runBlocking {
        val asset = device()
        assertEquals(200, save("editDevice", asset, "kind" to "light").status)
        assertEquals(200, save("window", asset, "start" to "22:01", "end" to "05:09").status)
        var state = "off"
        var write = true
        val calls = mutableListOf<String>()
        val hub = DesktopControls {
            MockEngine { request ->
                val url = request.url.encodedPath
                calls += url
                if (url.startsWith("/api/services/")) {
                    if (write) state = url.substringAfterLast('_')
                    respond("[]")
                } else respond("""{"entity_id":"light.office","state":"$state"}""")
            }
        }
        open().use { driver ->
            val db = ProfileDatabase(driver)
            val yes = mapOf("confirm" to "true")
            suspend fun request(screen: String, id: String = asset, values: Map<String, String> = emptyMap()) =
                hub.handle("test", db, Workspace(screen, id, save = values.isNotEmpty(), values = values)) {}
            val bind = yes + mapOf("origin" to "https://example.org", "entity" to "light.office", "token" to "sample")
            assertEquals("desktopControlInput", request("desktopConnect", asset, bind + ("origin" to "http://example.org")).error)
            assertFalse(hub.needsTick())
            assertTrue(calls.isEmpty())
            assertEquals(200, request("desktopConnect", asset, bind).status)
            val panel = request("desktopControl").panel!!
            assertFalse(panel.toString().contains("sample"))
            val id = panel.rows.single { it.screen == "desktopOn" }.id
            assertEquals("equipmentChanged", request("desktopOn", asset, yes).error)
            assertEquals(200, request("desktopControlTick", "202612272201").status)
            assertEquals(1, calls.size)
            assertEquals(200, request("desktopOn", id, yes).status)
            assertEquals("on", state)
            assertEquals(200, request("desktopOn", id, yes).status)
            assertEquals(1, calls.count { it.endsWith("/turn_on") })
            assertEquals(200, request("desktopArm", id, yes).status)
            repeat(2) { assertEquals(200, request("desktopControlTick", "202612280509").status) }
            assertEquals("off", state)
            assertEquals(1, calls.count { it.endsWith("/turn_off") })
            write = false
            assertEquals("desktopNotConfirmed", request("desktopOn", id, yes).error)
            assertEquals(2, calls.count { it.endsWith("/turn_on") })
            assertEquals(200, save("window", asset, "start" to "", "end" to "").status)
            assertEquals("equipmentChanged", request("desktopOn", id, yes).error)
            assertFalse(hub.needsTick())
        }
    }

    @Test fun customMeasurementTypesAreLinkedAndRenamable() {
        val asset = device()
        assertEquals(200, save("newMeasureType", "", "name" to "Depth").status)
        val type = panel("measureTypes", "").rows.single { it.screen == "measureType" }.id
        assertEquals(200, save("newChannel", asset, "name" to "A", "unit" to "cm", "kind" to type).status)
        assertTrue(panel("device", asset).rows.single { it.screen == "channel" }.name.contains("Depth"))
        assertEquals(200, save("measureType", type, "name" to "Height").status)
        val row = panel("measurements", site.id).rows.single()
        assertTrue(row.name.contains("Height"))
        assertTrue(row.label.isEmpty())
        assertEquals(422, save("newChannel", asset, "name" to "B", "unit" to "mm", "kind" to first.id).status)
    }

    @Test fun dailyPlansAreExplicitAndKeepOvernightTimesAcrossReopens() {
        val asset = device()
        assertTrue(panel("schedules", site.id).rows.none { it.id == asset })
        assertEquals(200, save("editDevice", asset, "kind" to "light").status)
        for ((start, end) in listOf("08:30" to "08:30", "24:00" to "07:00", "" to "03:00", "13:20" to "11:60")) {
            assertEquals("windowInvalid", save("window", asset, "start" to start, "end" to end).error)
        }
        assertEquals(200, save("window", asset, "start" to "22:01", "end" to "05:09").status)
        val window = panel("schedules", site.id).rows.single()
        assertEquals("22:01 – 05:09", window.detail)
        assertEquals("windowOvernight", window.badge)
        assertEquals("windowInUse", save("editDevice", asset, "kind" to "sensor").error)
        assertEquals(200, save("window", asset, "start" to "", "end" to "").status)
        assertEquals(200, save("editDevice", asset, "kind" to "sensor").status)
    }

    @Test fun mobileKeepsManualReadingsAndCannotOpenOrOverwriteADesktopWindow() {
        val asset = device()
        val probe = channel(asset)
        assertEquals(200, save("editDevice", asset, "kind" to "light").status)
        assertEquals(200, save("window", asset, "start" to "21:30", "end" to "03:00").status)
        fun mobile(request: Workspace) = execute(request, desktop = false)
        val links = mobile(Workspace("site", site.id)).panel!!.rows
        assertTrue(links.none { it.screen == "schedules" })
        assertTrue(links.any { it.screen == "measurements" })
        assertTrue(mobile(Workspace("device", asset)).panel!!.rows.none { it.screen == "window" })
        assertEquals(404, mobile(Workspace("schedules", site.id)).status)
        assertEquals(404, mobile(Workspace("window", asset)).status)
        val reset = mapOf("start" to "", "end" to "")
        assertEquals(404, mobile(Workspace("window", asset, save = true, values = reset)).status)
        val edit = panel("editDevice", asset).fields.associate { it.key to it.value } + ("kind" to "sensor")
        assertEquals("deviceKindDesktop", mobile(Workspace("editDevice", asset, save = true, values = edit)).error)
        assertEquals(200, mobile(Workspace("reading", probe, save = true, values = mapOf("value" to "20"))).status)
        assertEquals("20 °C", mobile(Workspace("plantMeasurements", first.id)).panel!!.rows.single { it.screen == "channel" }.detail)
        assertEquals("21:30 – 03:00", panel("schedules", site.id).rows.single().detail)
    }

    private fun channel(asset: String): String {
        assertEquals(200, save("newChannel", asset, "name" to "Air", "unit" to "°C",
            "low" to "-5", "high" to "22.5").status)
        val details = panel("device", asset)
        assertTrue(details.searchable && details.fields.isEmpty())
        assertEquals(asset, details.rows.single { it.screen == "editDevice" }.id)
        return details.rows.single { it.screen == "channel" }.id
    }

    @Test fun suggestedChecksFollowTheLatestOpenReadingWithoutChangingReminders() {
        val probe = device()
        val air = channel(probe)
        val now = System.currentTimeMillis() - 1000
        val other = execute(CreatePlant(site.id, "Rose", "B")).data.single() as Plant
        assertEquals(201, execute(RecordRequest.AddReminder(first.id, "Review", now + 60_000)).status)
        open().use { driver ->
            val queries = ProfileDatabase(driver).workspaceQueries
            queries.insertChannel("soil", probe, "Pot", "soil_moisture", "%", 30.0, null, 1, null)
            queries.recordReading("a", air, first.id, now - 2, now - 2, 26.0, "manual", "good")
            queries.recordReading("b", "soil", first.id, now - 1, now - 1, 21.5, "manual", "good")
        }
        fun detail() = execute(RecordRequest.GetPlant(first.id)).data.single() as Plant
        val page = execute(RecordRequest.Plants(site.id), desktop = false)
        val top = assertNotNull(detail().readingSuggestion)
        assertEquals(ReadingSuggestion("checkMoisture", "soil", "Probe · Pot", "21.5 %", "30 %",
            "belowThreshold", now - 1), top)
        assertEquals(top, (page.data.single { it.id == first.id } as Plant).readingSuggestion)
        assertNull((page.data.single { it.id == other.id } as Plant).readingSuggestion)
        assertEquals(0L, page.plantCounts!!.due)
        assertEquals(top, (execute(RecordRequest.UpdatePlant(first.id, "A2")).data.single() as Plant).readingSuggestion)
        val rows = panel("plantSuggestions", first.id).rows
        assertEquals(listOf("soil", air), rows.map { it.id })
        assertEquals("21.5 % < 30 %", rows.first().detail)
        assertEquals("26 °C > 22.5 °C", rows.last().detail)
        assertEquals(rows, panel("readingSuggestions", site.id).rows)
        assertTrue(panel("readingSuggestions", site("North").id).rows.isEmpty())
        assertTrue(panel("plantSuggestions", other.id).rows.isEmpty())
        val link = panel(rows.first().screen, rows.first().id).rows.single { it.screen == "acknowledge" }
        assertEquals(200, save(link.screen, link.id).status)
        assertEquals(air, detail().readingSuggestion?.channelId)
        assertEquals(200, save("reading", air, "value" to "22.5").status)
        assertNull(detail().readingSuggestion)
        assertTrue(panel("plantSuggestions", first.id).rows.isEmpty())
        assertEquals("Review", detail().nextReminder)
        assertEquals(1, execute(RecordRequest.Reminders(first.id)).data.size)
    }

    @Test fun suggestedChecksPageSearchAndExcludeArchivedPlantsButKeepSiteEquipment() {
        val probe = device()
        val now = System.currentTimeMillis()
        open().use { driver ->
            val queries = ProfileDatabase(driver).workspaceQueries
            queries.insertAsset("fixed", site.id, null, "Room", "sensor", 1)
            for (index in 0..21) {
                val key = "meter-${index.toString().padStart(2, '0')}"
                val local = index == 21
                queries.insertChannel(key, if (local) "fixed" else probe, key, "temperature", "°C", null, 23.0, 1, null)
                queries.recordReading("r$index", key, if (local) null else first.id, now, now, 24.0, "manual", "good")
            }
        }
        val page = execute(Workspace("plantSuggestions", first.id))
        assertTrue(page.hasNext)
        assertEquals(20, page.panel!!.rows.size)
        assertEquals("meter-00", (execute(RecordRequest.GetPlant(first.id)).data.single() as Plant).readingSuggestion?.channelId)
        val next = execute(Workspace("plantSuggestions", first.id, page = 2))
        assertFalse(next.hasNext)
        assertEquals("meter-20", next.panel!!.rows.single().id)
        assertEquals("meter-20", execute(Workspace("plantSuggestions", first.id, search = "METER-20")).panel!!.rows.single().id)
        assertEquals("meter-21", execute(Workspace("readingSuggestions", site.id, search = "room")).panel!!.rows.single().id)
        open().use { driver ->
            ProfileDatabase(driver).recordsQueries.insertStage("archive", first.id, "archived", now, now)
        }
        assertEquals("meter-21", panel("readingSuggestions", site.id).rows.single().id)
        assertTrue(panel("plantSuggestions", first.id).rows.isEmpty())
        assertNull((execute(RecordRequest.GetPlant(first.id)).data.single() as Plant).readingSuggestion)
    }

    @Test fun suggestionsRespectAssignmentsEnabledStateAndTimeBoundaries() {
        val probe = device()
        val other = execute(CreatePlant(site.id, "Rose", "B")).data.single() as Plant
        val now = System.currentTimeMillis() - 1000
        open().use { driver ->
            val db = ProfileDatabase(driver)
            val queries = db.workspaceQueries
            val browser = PlantBrowser(db) {}
            fun top(at: Long) = (browser.detail(first.id, at).data.single() as Plant).readingSuggestion
            queries.insertChannel("battery", probe, "Cell", "battery", "%", 20.0, null, 1, null)
            queries.recordReading("one", "battery", first.id, now, now, 12.0, "manual", "good")
            assertNull(top(now - 1))
            assertEquals("checkBattery", top(now)?.action)
            assertNotNull(top(now + READING_FRESHNESS_MS))
            assertNull(top(now + READING_FRESHNESS_MS + 1))
            queries.recordReading("two", "battery", first.id, now + 1, now + 1, 9.0, "manual", "invalid")
            assertNull(top(now + 1))
        }
        assertEquals(200, save("reading", "battery", "value" to "10").status)
        assertEquals(1, panel("plantSuggestions", first.id).rows.size)
        assertEquals(200, save("channel", "battery", "enabled" to "false").status)
        assertTrue(panel("plantSuggestions", first.id).rows.isEmpty())
        assertEquals(200, save("channel", "battery", "enabled" to "true").status)
        assertEquals(200, save("editDevice", probe, "plant" to other.id).status)
        assertTrue(panel("readingSuggestions", site.id).rows.isEmpty())
    }

    @Test fun channelReadingsStayWithTheirOriginalPlantAndOnlyCurrentReadingsRaiseAlerts() {
        val second = execute(CreatePlant(site.id, "Rose", "B")).data.single() as Plant
        val foreign = execute(CreatePlant(site("North").id, "Rose", "C")).data.single() as Plant
        val device = device()
        assertEquals(422, save("editDevice", device, "plant" to foreign.id).status)
        val channel = channel(device)
        assertEquals(200, save("reading", channel, "value" to "-5,5").status)
        assertEquals("belowThreshold", panel("alerts", site.id).rows.single().badge)
        assertEquals(200, save("editDevice", device, "plant" to second.id).status)
        assertTrue(panel("alerts", site.id).rows.isEmpty())
        assertEquals("waitingForValue", panel("measurements", site.id).rows.single().badge)
        assertEquals(first.id, panel("readings", channel).rows.single { it.screen == "plant" }.id)
        assertEquals(200, save("reading", channel, "value" to "22.5").status)
        assertTrue(panel("alerts", site.id).rows.isEmpty())
        val history = panel("readings", channel).rows
        assertEquals(listOf(second.id, first.id), history.filter { it.screen == "plant" }.map { it.id })
        assertEquals("8.5 °C", history.single { it.label == "average" }.name)
        assertEquals(200, save("channel", channel, "high" to "20").status)
        assertEquals("aboveThreshold", panel("alerts", site.id).rows.single().badge)
    }

    @Test fun channelHistoryScopesTotalsTrendAndPagesToOnePeriod() {
        val key = channel(device())
        val day = STAGE_DAY_MS
        open().use { driver ->
            val queries = ProfileDatabase(driver).workspaceQueries
            fun sample(time: Long, value: Double) =
                queries.recordReading(idForRecord(), key, first.id, time, time, value, "manual", "good")
            sample(day - 1, -70.0)
            repeat(20) { sample(day + it, it.toDouble()) }
            sample(2 * day - 1, 20.0)
            sample(2 * day, 90.0)
        }
        val period = panel("readings", key).rows.single { it.screen == "readingPeriods" }
        val picker = panel(period.screen, period.id).rows.single { it.screen == "readingDates" }
        fun filtered(dates: String): Workspace {
            val row = execute(Workspace(picker.screen, picker.id, search = dates)).panel!!
                .rows.single { it.screen == "readingReport" }
            return Workspace(row.screen, row.id)
        }
        val query = filtered("1970-01-02")
        val response = execute(query)
        assertTrue(response.hasNext)
        val rows = response.panel!!.rows
        assertEquals("21", rows.single { it.label == "measurements" }.name)
        assertEquals("10 °C", rows.single { it.label == "average" }.name)
        assertEquals("1 → 20 °C", rows.single { it.label == "readingTrend" }.detail)
        assertEquals(20, rows.count { it.at != null })
        assertEquals(day, execute(query.copy(page = 2)).panel!!.rows.single().at)
        val export = RecordRequest.ExportReport(query.screen, query.id)
        val csv = execute(export).csv().trimEnd().split("\r\n")
        assertEquals(22, csv.size)
        assertTrue(csv.drop(1).all { it.startsWith("\"1970-01-02T") && it.contains("\"°C\"") })
        assertTrue(execute(RecordRequest.ExportReport("readings", key)).csv().contains("\"-70.0\""))
        val emptyReport = execute(filtered("1970-01-04")).panel!!
        assertFalse(emptyReport.canExport)
        val empty = emptyReport.rows
        assertEquals("0", empty.single { it.label == "measurements" }.name)
        assertTrue(empty.none { it.at != null || it.label == "readingTrend" })
    }

    @Test fun readingPdfIncludesTheWholePeriodAndKeepsTheCsvAndUtcBoundaries() {
        val key = channel(device())
        val day = STAGE_DAY_MS
        open().use { driver ->
            val queries = ProfileDatabase(driver).workspaceQueries
            fun sample(id: String, time: Long, value: Double) =
                queries.recordReading(id, key, first.id, time, time, value, "manual", "good")
            sample("outside", day - 1, 150.0)
            sample("low", day, -5.0)
            repeat(20) { sample("middle-$it", day + it + 1, 0.0) }
            sample("high", 2 * day - 1, 5.0)
            queries.acknowledge("high", 2 * day)
            sample("after", 2 * day, -100.0)
        }
        val export = RecordRequest.ExportReport("readingReport", "$key:1970-01-02..1970-01-02", format = "pdf")
        val response = execute(export, desktop = false)
        val pdf = assertNotNull(response.overviewPdf, response.error)
        assertTrue(response.data.isEmpty())
        assertEquals("readingHistory", pdf.title)
        assertEquals("Probe · Air (°C)", pdf.site)
        assertTrue(pdf.filename.startsWith("Canabicultarr-readings-") && pdf.filename.endsWith(".pdf"))
        val lines = pdf.pages.flatten()
        assertEquals("1970-01-02 UTC", lines.first().name)
        val metrics = lines.filter { it.kind == "metric" }.associate { it.label to it.value }
        assertEquals(mapOf("measurements" to "22", "minimum" to "-5", "maximum" to "5", "average" to "0"), metrics)
        val trend = lines.single { it.kind == "trend" }.bars
        assertEquals(listOf(0) + List(20) { 500 } + 1000, trend)
        val data = lines.filter { it.kind == "reading" }
        assertEquals(22, data.size)
        assertEquals("1970-01-02 23:59:59.999 · #" + first.id.take(8), data.first().name)
        assertEquals("acknowledged", data.first().label)
        assertEquals("-5", data.last().value)
        assertTrue(data.last().name.startsWith("1970-01-02 00:00:00 · "))
        assertTrue(pdf.pages.all { page -> page.any { it.label == "pdfReadings" && it.name == "°C" } })
        assertEquals(23, execute(export.copy(format = "csv")).csv().trimEnd().lines().size)
        assertEquals("waitingForValue", execute(export.copy(id = "$key:1970-01-04")).error)
        assertEquals("stockDatesInvalid", execute(export.copy(id = "$key:1970-02-31")).error)
        assertEquals(422, execute(export.copy(format = "html")).status)
        assertEquals(422, execute(export.copy(screen = "activeStrains", id = site.id)).status)
        assertEquals(422, execute(export.copy(search = "test")).status)
        assertEquals(404, execute(export.copy(id = "missing:7")).status)
    }

    @Test fun readingPdfCapsSamplesBeforeRenderingAndHandlesFlatOrSingleReadings() {
        val key = channel(device())
        val request = RecordRequest.ExportReport("readings", key, format = "pdf")
        fun add(range: LongRange) = open().use { driver ->
            val db = ProfileDatabase(driver)
            db.transaction {
                for (time in range) db.workspaceQueries.recordReading(
                    idForRecord(), key, first.id, time, time, 2.5, "manual", "good")
            }
        }
        assertEquals("waitingForValue", execute(request).error)
        add(1L..1L)
        val single = assertNotNull(execute(request).overviewPdf).pages.single()
        assertTrue(single.none { it.kind == "trend" })
        assertEquals("2.5", single.single { it.kind == "reading" }.value)
        add(2L..500L)
        val pages = assertNotNull(execute(request).overviewPdf).pages
        assertTrue(pages.all { it.size <= 23 && it.first().kind == "heading" })
        assertEquals(List(500) { 500 }, pages.first().single { it.kind == "trend" }.bars)
        val readings = pages.flatten().filter { it.kind == "reading" }
        assertEquals(500, readings.map { it.name }.toSet().size)
        add(501L..501L)
        val large = execute(request)
        assertEquals("pdfReadingsLimit", large.error)
        assertTrue(large.data.isEmpty())
        assertNull(large.overviewPdf)
        assertEquals(502, execute(request.copy(format = "")).csv().trimEnd().lines().size)
    }

    @Test fun reportSizeLimitsNeverReturnPartialFiles() {
        val key = channel(device())
        val request = RecordRequest.ExportReport("readings", key)
        open().use { driver ->
            val db = ProfileDatabase(driver)
            db.transaction {
                for (time in 1L..10_001L) {
                    db.workspaceQueries.recordReading(idForRecord(), key, first.id, time, time, 1.0, "manual", "good")
                }
                val longNote = "é".repeat(2000)
                for (time in 1L..1100L) {
                    db.recordsQueries.insertEntry(idForRecord(), first.id, longNote, null, time, time, null)
                }
            }
        }
        for (export in listOf(request, RecordRequest.ExportReport("siteActivity", "${site.id}:all"))) {
            val result = execute(export)
            assertEquals("reportTooLarge", result.error)
            assertTrue(result.data.isEmpty())
        }
    }

    @Test fun plantTilesCanBeReorderedHiddenAndRestoredWithoutChangingAlertsOrFavorites() {
        val probe = device()
        val air = channel(probe)
        assertEquals(200, save("reading", air, "value" to "25").status)
        assertEquals(200, save("newChannel", probe, "name" to "Water", "unit" to "°C", "rank" to "2").status)
        fun card() = panel("plantMeasurements", first.id).rows
        fun tiles() = card().filter { it.screen == "channel" }.map { it.id }
        val water = panel("favoriteChannels", site.id).rows.single().id
        assertEquals(listOf(water, air), tiles())
        val layout = card().single { it.screen == "channelLayout" }
        val edit = panel(layout.screen, layout.id).rows.single { it.id.endsWith(":$air") }
        assertEquals(422, save(edit.screen, edit.id, "position" to "0").status)
        assertEquals(200, save(edit.screen, edit.id, "position" to "1").status)
        assertEquals(listOf(air, water), tiles())
        assertEquals(200, save(edit.screen, edit.id, "visible" to "false").status)
        assertEquals(listOf(water), tiles())
        assertEquals(air, panel("alerts", site.id).rows.single().id)
        assertEquals(water, panel("favoriteChannels", site.id).rows.single().id)
        val second = panel(layout.screen, layout.id).rows.single { it.id.endsWith(":$water") }
        assertEquals(200, save(second.screen, second.id, "visible" to "false").status)
        assertTrue(tiles().isEmpty())
        assertTrue(layout in card())
        val reset = panel(layout.screen, layout.id).rows.single { it.screen == "resetChannelLayout" }
        assertEquals(422, save(reset.screen, reset.id).status)
        assertTrue(tiles().isEmpty())
        assertEquals(200, save(reset.screen, reset.id, "confirm" to "true").status)
        assertEquals(listOf(water, air), tiles())
    }

    @Test fun sharedLayoutRechecksSiteAndDirectChannelAssignmentOnSave() {
        val probe = device()
        val key = channel(probe)
        val other = site("North")
        val privatePlant = execute(CreatePlant(other.id, "Rose", "Private")).data.single().id
        fun guest(request: Workspace) = open().use { driver ->
            val db = ProfileDatabase(driver)
            val now = System.currentTimeMillis()
            db.transactionWithResult {
                val controller = WorkspaceController(db, request, now, PlantBrowser(db) {}, RecordStore(db, null, now) {}, {})
                assertNotNull(controller.guestMonitoring(site.id, true) ?: controller.guestOverview(site.id))
            }
        }
        fun openLink(link: Row) = guest(Workspace(link.screen, link.id)).panel!!.rows
        fun editor(card: Workspace): Row {
            val layout = guest(card).panel!!.rows.single { it.screen == "guestChannelLayout" }
            return openLink(layout).single { it.screen == "guestEditChannelTile" }
        }
        fun hide(edit: Row) = guest(Workspace(edit.screen, edit.id, save = true,
            values = mapOf("visible" to "false", "position" to "1")))
        val plant = editor(Workspace("guestPlantMeasurements", first.id))
        assertEquals(200, save("editDevice", probe, "plant" to "").status)
        assertFailsWith<LocalFailure> { hide(plant) }
        val place = editor(Workspace("guestSiteChannels"))
        assertFailsWith<LocalFailure> { hide(place.copy(id = "site:${other.id}:$key")) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestChannelLayout", "plant:$privatePlant")) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestResetChannelLayout", "site:${other.id}",
            save = true, values = mapOf("confirm" to "true"))) }
        assertEquals(200, hide(place).status)
        assertTrue(panel("siteChannels", site.id).rows.none { it.screen == "readings" })
        assertEquals(200, save("editDevice", probe, "plant" to first.id).status)
        assertEquals(key, panel("plantMeasurements", first.id).rows.single { it.screen == "channel" }.id)
    }

    @Test fun favoritesAreOrderedFilteredAndScopedToTheCurrentAssignment() {
        val probe = device()
        val air = channel(probe)
        val other = execute(CreatePlant(site.id, "Rose", "B")).data.single() as Plant
        assertEquals(200, save("newChannel", probe, "name" to "Water", "unit" to "°C", "rank" to "2").status)
        val airPanel = panel("channel", air)
        assertEquals("", airPanel.fields.single { it.key == "rank" }.value)
        val selected = panel("favoriteChannels", site.id).rows.single().id
        assertNotEquals(air, selected)
        for (invalid in listOf("-1", "0", "1.5", "10000")) {
            assertEquals("invalidFavoriteRank", save("channel", air, "rank" to invalid).error)
        }
        assertEquals(200, save("channel", air, "rank" to "10").status)
        val order = listOf(selected, air)
        assertEquals(order, panel("favoriteChannels", site.id).rows.map { it.id })
        assertEquals(order, panel("plantMeasurements", first.id).rows.filter { it.screen == "channel" }.map { it.id })
        assertTrue(panel("plantMeasurements", other.id).rows.isEmpty())
        assertTrue(panel("favoriteChannels", site("North").id).rows.isEmpty())
        assertEquals(200, save("channel", air, "rank" to "").status)
        assertEquals(selected, panel("favoriteChannels", site.id).rows.single().id)
        assertEquals(200, save("editDevice", probe, "plant" to other.id).status)
        assertTrue(panel("plantMeasurements", first.id).rows.isEmpty())
        assertEquals(order, panel("plantMeasurements", other.id).rows.filter { it.screen == "channel" }.map { it.id })
        assertEquals(200, save("channel", selected, "enabled" to "false").status)
        assertTrue(panel("favoriteChannels", site.id).rows.isEmpty())
    }

    @Test fun overviewPdfDistinguishesOpenAlertsFromMeasuredChannelsInEachProfileSite() {
        val north = site("North")
        val channel = channel(device())
        val layout = panel("overviewLayout", site.id).fields.single().options
        val selected = layout.joinToString(",") {
            if (it.value in listOf("alerts", "measurements")) it.value else "-" + it.value
        }
        for (siteId in listOf(north.id, site.id)) {
            assertEquals(200, save("overviewLayout", siteId, "sections" to selected).status)
        }
        fun export(siteId: String): List<OverviewPdfLine> {
            val result = execute(RecordRequest.ExportReport("overview", siteId), desktop = false)
            return assertNotNull(result.overviewPdf).pages.flatten()
        }
        assertEquals(200, save("reading", channel, "value" to "23.5").status)
        val lines = export(site.id)
        assertEquals("1", lines.single { it.label == "pdfOpenAlerts" }.value)
        assertEquals("23.5", lines.single { it.name == "Probe · Air · °C" }.value)
        val other = export(north.id)
        assertTrue(other.none { "Probe" in it.name })
        assertEquals("0", other.single { it.label == "channels" }.value)
        val review = panel("channel", channel).rows.single { it.screen == "acknowledge" }
        assertEquals(200, save(review.screen, review.id).status)
        val reviewed = export(site.id)
        assertTrue(reviewed.none { "Probe" in it.name })
        assertEquals("0", reviewed.single { it.label == "pdfOpenAlerts" }.value)
        assertEquals("1", reviewed.single { it.label == "pdfMeasured" }.value)
    }

    @Test fun missingReadingsUseTheFirstActivationAndThenTheLatestSample() {
        val key = channel(device())
        val link = panel("channel", key).rows.single { it.screen == "channelAlertPolicy" }
        val fields = panel(link.screen, link.id).fields.associate { it.key to it.value }
        fun run(at: Long, request: RecordRequest) = localCall({ false }, ::open) { db, check ->
            RecordStore(db, path, at, checkCancelled = check).execute(request)
        }
        fun configure(at: Long, severity: String = "warning") = run(at, Workspace(link.screen, key,
            save = true, values = fields + mapOf("missingMinutes" to "2", "severity" to severity)))
        fun alerts(at: Long) = assertNotNull(run(at, Workspace("alerts", site.id)).panel).rows
        val start = System.currentTimeMillis() - 600_000L
        assertEquals(200, configure(start).status)
        assertEquals(200, configure(start + 60_000L, "critical").status)
        assertTrue(alerts(start + 119_999L).isEmpty())
        val gap = alerts(start + 120_000L).single()
        assertEquals("serverCritical", gap.label)
        assertEquals("serverReadingsMissing", gap.badge)
        assertEquals(start + 120_000L, gap.at)
        assertTrue(panel("channel", key).rows.any { it.label == gap.badge && it.at == gap.at })
        val firstDay = java.time.LocalDate.of(2026, 1, 1)
        val starts = (0L..7L).map { firstDay.plusDays(it).toEpochDay() * STAGE_DAY_MS }
        val export = RecordRequest.ExportReport("overview", site.id, firstDay = firstDay.toString(), dayStarts = starts)
        val pdf = assertNotNull(execute(export).overviewPdf)
        assertTrue(pdf.pages.flatten().any { it.label == gap.badge && it.name.contains("Air") })
        val next = start + 180_000L
        open().use { driver ->
            ProfileDatabase(driver).workspaceQueries.recordReading(idForRecord(), key, first.id,
                next, next, 20.0, "manual", "good")
        }
        assertTrue(alerts(next).isEmpty())
        assertEquals(next + 120_000L, alerts(next + 120_000L).single().at)
        assertEquals(200, save(link.screen, key, "missingMinutes" to "").status)
        assertTrue(panel("alerts", site.id).rows.isEmpty())
    }

    @Test fun channelRulesValidateLimitsSortBySeverityAndMuteWithoutLosingData() {
        val asset = device()
        val air = channel(asset)
        val rule = "channelAlertPolicy"
        for (invalidDelay in listOf("0", "-1", "3.5", "525601", "abc")) {
            assertEquals("invalidMissingMinutes", save(rule, air, "missingMinutes" to invalidDelay).error)
        }
        assertEquals(422, save(rule, air, "severity" to "other").status)
        assertEquals(404, execute(Workspace(rule, idForRecord())).status)
        assertEquals(200, save("newChannel", asset, "name" to "Water", "unit" to "°C", "high" to "25").status)
        val other = panel("device", asset).rows.single { it.screen == "channel" && it.id != air }.id
        for (key in listOf(air, other)) assertEquals(200, save("reading", key, "value" to "27").status)
        assertEquals(200, save(rule, other, "severity" to "critical").status)
        assertEquals(listOf(other, air), panel("alerts", site.id).rows.map { it.id })
        val previous = panel("channel", other).rows.single { it.screen == "acknowledge" }
        assertEquals(200, save(rule, other, "enabled" to "false").status)
        assertEquals("alertChanged", execute(Workspace(previous.screen, previous.id, save = true)).error)
        assertEquals(air, panel("alerts", site.id).rows.single().id)
        assertEquals(air, panel("readingSuggestions", site.id).rows.single().id)
        assertEquals(2, panel("measurements", site.id).rows.size)
        assertEquals(200, save(rule, other, "enabled" to "true").status)
        assertEquals("27 °C", panel("alerts", site.id).rows.first().detail)
    }

    @Test fun acknowledgmentIsLimitedToTheReadingReviewedByTheUser() {
        val channel = channel(device())
        fun action() = panel("channel", channel).rows.single { it.screen == "acknowledge" }
        assertEquals(200, save("reading", channel, "value" to "23").status)
        val old = action()
        assertEquals(200, save("reading", channel, "value" to "24").status)
        assertEquals("alertChanged", execute(Workspace(old.screen, old.id, save = true)).error)
        assertEquals("24 °C", panel("alerts", site.id).rows.single().detail)
        val alert = action()
        assertEquals(200, save(alert.screen, alert.id).status)
        assertTrue(panel("alerts", site.id).rows.isEmpty())
        assertEquals("24 °C", panel("measurements", site.id).rows.single().detail)
        assertEquals("acknowledged", panel("readings", channel).rows.single { it.name == "24 °C" && it.at != null }.badge)
        assertEquals("alertChanged", execute(Workspace(alert.screen, alert.id, save = true)).error)
        assertEquals(200, save("reading", channel, "value" to "-7").status)
        assertEquals("belowThreshold", panel("alerts", site.id).rows.single().badge)
    }

    @Test fun alertHistorySeparatesDirectionsLimitsAndAssignmentsAndRechecksReceipts() {
        val asset = device()
        val key = channel(asset)
        val history = panel("channel", key).rows.single { it.screen == "alertEpisodes" }
        fun episodes() = panel(history.screen, history.id).rows.filter { it.screen == "alertEpisode" }
        fun Row.detailRows() = panel(screen, id).rows
        assertTrue(episodes().isEmpty())
        open().use { driver ->
            val queries = ProfileDatabase(driver).workspaceQueries
            listOf(-7.0, -6.0, -5.0, -9.0, 23.0, 22.5, 28.0, 25.0).forEachIndexed { index, value ->
                val at = index.toLong()
                queries.recordReading(idForRecord(), key, first.id, at, at, value, "manual", "good")
            }
        }
        val rows = episodes()
        assertEquals(listOf(7L, 4L, 3L, 1L), rows.map { it.at })
        assertEquals(listOf("alertOpen", "alertPast", "alertPast", "alertPast"), rows.map { it.badge })
        assertEquals(listOf("aboveThreshold", "aboveThreshold", "belowThreshold", "belowThreshold"), rows.map { it.label })
        val oldest = rows.last().detailRows()
        assertEquals(listOf(1L, 0L), oldest.filter { it.screen == "plant" }.map { it.at })
        assertEquals(2L, oldest.single { it.label == "alertEnded" }.at)
        assertFalse(oldest.any { it.screen == "acknowledge" })
        val receipt = rows.first().detailRows().single { it.screen == "acknowledge" }
        assertEquals(200, save(receipt.screen, receipt.id).status)
        assertEquals("acknowledged", episodes().first().badge)
        assertEquals(200, save("reading", key, "value" to "26").status)
        assertEquals("alertChanged", execute(Workspace(rows.first().screen, rows.first().id)).error)
        assertEquals("alertChanged", execute(Workspace(receipt.screen, receipt.id, save = true)).error)
        val extended = episodes()
        assertEquals(4, extended.size)
        assertEquals("alertOpen", extended.first().badge)
        val details = extended.first().detailRows()
        assertEquals("3", details.single { it.label == "measurements" }.name)
        assertEquals(7L, details.single { it.badge == "acknowledged" }.at)

        assertEquals(200, save("editDevice", asset, "plant" to "").status)
        assertEquals(200, save("reading", key, "value" to "29").status)
        val reassigned = episodes()
        assertEquals(5, reassigned.size)
        assertEquals("alertPast", reassigned[1].badge)
        assertEquals("1", reassigned.first().detailRows().single { it.label == "measurements" }.name)
        assertEquals(200, save("channel", key, "high" to "").status)
        assertEquals("alertChanged", execute(Workspace(reassigned.first().screen, reassigned.first().id)).error)
        assertEquals(listOf(3L, 1L), episodes().map { it.at })
    }

    @Test fun alertPagesCountEpisodesAndDetailPagesCountSamples() {
        val key = channel(device())
        open().use { driver ->
            val queries = ProfileDatabase(driver).workspaceQueries
            repeat(41) { index ->
                val at = index.toLong()
                val value = if (index >= 20 || index % 2 == 0) 30.0 else -6.0
                queries.recordReading(idForRecord(), key, first.id, at, at, value, "manual", "good")
            }
        }
        val history = Workspace("alertEpisodes", key)
        val firstPage = execute(history, desktop = false)
        assertTrue(firstPage.hasNext)
        val lastPage = execute(history.copy(page = 2))
        assertFalse(lastPage.hasNext)
        assertEquals(0L, lastPage.panel!!.rows.single { it.screen == "alertEpisode" }.at)
        val latest = firstPage.panel!!.rows.first { it.screen == "alertEpisode" }
        val detail = Workspace(latest.screen, latest.id)
        assertTrue(execute(detail).hasNext)
        val lastSample = execute(detail.copy(page = 2))
        assertFalse(lastSample.hasNext)
        assertEquals(20L, lastSample.panel!!.rows.single { it.screen == "plant" }.at)
    }

    @Test fun channelsFollowOnlyTheDirectLocationWithoutReassigningPlantReadings() {
        val asset = device()
        val key = channel(asset)
        assertEquals(200, save("reading", key, "value" to "23").status)
        execute(CreatePlant(site.id, "Rose", "B", "Room", "Shelf"))
        val locations = panel("locations", site.id).rows
        val room = locations.single { it.screen == "room" }
        val zone = panel(room.screen, room.id).rows.single { it.screen == "zone" }
        val siteLink = locations.single { it.screen == "siteChannels" }
        val roomLink = panel(room.screen, room.id).rows.single { it.screen == "roomChannels" }
        val zoneLink = panel(zone.screen, zone.id).rows.single { it.screen == "zoneChannels" }
        fun Row.channels(search: String = "") = execute(Workspace(screen, id, search = search), desktop = false)
            .panel!!.rows.filter { it.screen == "readings" }
        fun move(target: String) {
            val choice = panel("assetTargets", asset).rows.single { it.label == target }
            assertEquals(200, save(choice.screen, choice.id).status)
        }
        assertTrue(siteLink.channels().isEmpty())
        assertEquals(200, save("editDevice", asset, "plant" to "").status)
        assertEquals("waitingForValue", siteLink.channels().single().badge)
        assertTrue(panel("siteChannels", site("North").id).rows.isEmpty())
        move("room")
        assertTrue(siteLink.channels().isEmpty())
        assertEquals(key, roomLink.channels().single().id)
        assertTrue(zoneLink.channels().isEmpty())
        move("zone")
        assertTrue(roomLink.channels().isEmpty())
        assertEquals(200, save("reading", key, "value" to "19").status)
        assertTrue(zoneLink.channels("not present").isEmpty())
        val result = zoneLink.channels("PROBE").single()
        assertEquals("19 °C", result.detail)
        assertEquals(first.id, panel(result.screen, result.id).rows.single { it.screen == "plant" }.id)
        assertEquals(200, save("channel", key, "enabled" to "false").status)
        assertTrue(zoneLink.channels().isEmpty())
    }

    @Test fun batchEquipmentUsesTheVisiblePageAndChecksTheOldAssignmentBeforeWriting() {
        val probe = device()
        val key = channel(probe)
        assertEquals(200, save("reading", key, "value" to "23").status)
        val second = execute(CreatePlant(site.id, "Rose", "B", "Room", "Shelf")).data.single() as Plant
        val room = panel("locations", site.id).rows.single { it.screen == "room" }
        val zone = panel("room", room.id).rows.single { it.screen == "zone" }
        assertEquals(200, save("newDevice", site.id, "name" to "Lamp").status)
        val other = site("North")
        assertEquals(200, save("newDevice", other.id, "name" to "North").status)
        val request = Workspace("assignZone", zone.id)
        val choices = execute(request).panel!!.fields
        assertEquals(2, choices.size)
        val selection = choices.associate { it.key to "true" }
        assertEquals("chooseEquipment", save("assignZone", zone.id).error)
        assertEquals(200, save("editDevice", probe, "plant" to "").status)
        assertNotEquals(200, execute(request.copy(save = true, values = selection)).status)
        assertTrue(panel("devices", site.id).rows.filter { it.screen == "device" }.all { it.detail.isEmpty() })
        fun assign(screen: String, target: String) {
            val values = panel(screen, target).fields.associate { it.key to "true" }
            assertEquals(2, values.size)
            assertEquals(200, execute(Workspace(screen, target, save = true, values = values)).status)
            assertTrue(panel(screen, target).fields.isEmpty())
        }
        assign("assignZone", zone.id)
        assertEquals(key, panel("zoneChannels", zone.id).rows.single { it.screen == "readings" }.id)
        assign("assignRoom", room.id)
        assign("assignSite", site.id)
        assign("assignPlant", second.id)
        assertEquals(2, panel("plantDevices", second.id).rows.count { it.screen == "device" })
        assertEquals(first.id, panel("readings", key).rows.single { it.screen == "plant" }.id)
        assertEquals("North", panel("devices", other.id).rows.single { it.screen == "device" }.name)
    }

    @Test fun batchEquipmentSupportsSearchAndDoesNotSaveOtherPages() {
        repeat(21) { assertEquals(200, save("newDevice", site.id, "name" to "Unit $it").status) }
        val query = Workspace("assignPlant", first.id, search = "UNIT")
        assertTrue(execute(query).hasNext)
        val second = query.copy(page = 2)
        val selected = execute(second).panel!!.fields.single()
        assertEquals(200, execute(second.copy(save = true, values = mapOf(selected.key to "true"))).status)
        assertFalse(execute(query).hasNext)
        assertEquals(20, execute(query).panel!!.fields.size)
        assertEquals(1, panel("plantDevices", first.id).rows.count { it.screen == "device" })
    }

    @Test fun batchesCarryOnlySelectedDevicesAcrossFiltersAndRecheckHiddenSources() {
        val probe = device()
        val key = channel(probe)
        assertEquals(200, save("reading", key, "value" to "23").status)
        execute(CreatePlant(site.id, "Rose", "B", "Room", "Shelf"))
        val room = panel("locations", site.id).rows.single { it.screen == "room" }.id
        assertEquals(200, save("newDevice", site.id, "name" to "Lamp").status)
        val query = Workspace("assignRoom", room, search = "lamp")
        val lamp = execute(query).panel!!.fields.single().key
        val probeKey = execute(query.copy(search = "probe")).panel!!.fields.single().key
        val batch = query.copy(save = true, values = mapOf(lamp to "true", probeKey to "true"))
        val other = site("North")
        assertEquals(200, save("newDevice", other.id, "name" to "North").status)
        val foreign = panel("devices", other.id).rows.single { it.screen == "device" }.id
        assertEquals(422, execute(batch.copy(values = batch.values + ("$foreign:${other.id}" to "true"))).status)
        assertEquals(422, execute(batch.copy(values = batch.values + (probeKey to "false"))).status)
        assertEquals(200, save("editDevice", probe, "plant" to "").status)
        assertEquals("equipmentChanged", execute(batch).error)
        assertTrue(panel("detachRoom", room).fields.isEmpty())
        assertEquals(200, execute(batch.copy(values = mapOf(lamp to "true", "$probe:${site.id}" to "true"))).status)
        val detach = Workspace("detachRoom", room, search = "lamp", save = true,
            values = mapOf(lamp.substringBefore(':') to "true", probe to "true", "confirm" to "true"))
        assertEquals(200, execute(detach).status)
        assertTrue(panel("detachRoom", room).fields.isEmpty())
        assertEquals(first.id, panel("readings", key).rows.single { it.screen == "plant" }.id)
    }

    @Test fun localRegistryUpdatesFiftyDevicesAtomicallyWithoutChangingAssignmentsOrHistory() {
        val probe = device()
        val key = channel(probe)
        assertEquals(200, save("reading", key, "value" to "19").status)
        repeat(69) { assertEquals(200, save("newDevice", site.id, "name" to "Unit $it").status) }
        val screens = panel("devices", site.id).rows.map { it.screen }
        assertTrue("enableEquipment" in screens && "disableEquipment" in screens)
        val query = Workspace("disableEquipment", site.id)
        val choices = (1..4).map { page ->
            execute(query.copy(page = page)).panel!!.fields.filter { it.key != "confirm" }.map { it.key }
        }
        val visible = choices[2].associateWith { "false" }
        val hidden = (choices[0] + choices[1] + choices[3]).associateWith { "true" }
        val batch = query.copy(page = 3, save = true, values = visible + hidden + ("confirm" to "true"))
        assertEquals(71, batch.values.size)
        assertEquals(422, execute(batch.copy(values = batch.values + ("confirm" to "false"))).status)
        assertEquals("equipmentSelectionLimit", execute(batch.copy(values = batch.values + (visible.keys.first() to "true"))).error)
        assertTrue(panel("enableEquipment", site.id).fields.isEmpty())
        assertEquals(200, execute(batch, desktop = false).status)
        assertEquals(visible.keys, panel("disableEquipment", site.id).fields.map { it.key }.toSet() - "confirm")
        assertEquals("disabled", panel("plantDevices", first.id).rows.single { it.id == probe }.badge)
        val enable = Workspace("enableEquipment", site.id, search = "Probe", save = true,
            values = mapOf("$probe:${first.id}" to "true", "confirm" to "true"))
        assertEquals(200, execute(enable).status)
        assertEquals("enabled", panel("plantDevices", first.id).rows.single { it.id == probe }.badge)
        assertEquals(first.id, panel("readings", key).rows.single { it.screen == "plant" }.id)
    }

    @Test fun detachRequiresConfirmationAndRevalidatesTheExactPlantAndLocation() {
        val probe = device()
        val key = channel(probe)
        assertEquals(200, save("reading", key, "value" to "23").status)
        assertEquals(200, save("newDevice", first.id, "name" to "Lamp").status)
        val link = panel("assignPlant", first.id).rows.single { it.screen == "detachPlant" }
        val unconfirmed = panel(link.screen, link.id).fields.associate { it.key to if (it.key == "confirm") "false" else "true" }
        assertEquals(3, unconfirmed.size)
        val request = Workspace(link.screen, link.id, save = true, values = unconfirmed)
        assertEquals(422, execute(request).status)
        assertEquals(2, panel("plantDevices", first.id).rows.count { it.screen == "device" })
        assertEquals(200, save("editDevice", probe, "plant" to "").status)
        assertEquals(422, execute(request.copy(values = unconfirmed + ("confirm" to "true"))).status)
        val lamp = panel("plantDevices", first.id).rows.single { it.screen == "device" }.id
        assertEquals(200, save("detachPlant", first.id, lamp to "true", "confirm" to "true").status)
        assertTrue(panel("plantDevices", first.id).rows.none { it.screen == "device" })

        execute(CreatePlant(site.id, "Rose", "B", "Room", "Shelf"))
        val room = panel("locations", site.id).rows.single { it.screen == "room" }
        val zone = panel("room", room.id).rows.single { it.screen == "zone" }
        assertEquals(200, save("assignZone", zone.id, "$probe:${site.id}" to "true").status)
        assertEquals(200, save("assignRoom", room.id, "$lamp:${site.id}" to "true").status)
        assertEquals(listOf(lamp, "confirm"), panel("detachRoom", room.id).fields.map { it.key })
        assertEquals(200, save("detachRoom", room.id, lamp to "true", "confirm" to "true").status)
        assertEquals(key, panel("zoneChannels", zone.id).rows.single { it.screen == "readings" }.id)
        assertEquals(200, save("detachZone", zone.id, probe to "true", "confirm" to "true").status)
        assertEquals(key, panel("siteChannels", site.id).rows.single { it.screen == "readings" }.id)
        assertEquals(first.id, panel("readings", key).rows.single { it.screen == "plant" }.id)
    }

    @Test fun equipmentLocationCannotCrossSitesOrOverridePlantAssignment() {
        val asset = device()
        assertEquals(200, save("editDevice", asset, "plant" to "").status)
        execute(CreatePlant(site.id, "Rose", "B", "Room", "Shelf"))
        val target = panel("assetTargets", asset).rows.single { it.label == "zone" }
        assertEquals(200, save(target.screen, target.id).status)
        assertEquals("Room › Shelf", panel("devices", site.id).rows.single { it.screen == "device" }.detail)
        val other = site("North")
        assertEquals(200, save("newDevice", other.id, "name" to "North").status)
        val otherAsset = panel("devices", other.id).rows.single { it.screen == "device" }.id
        assertEquals("invalidLocation", execute(Workspace(target.screen, target.id.replace(asset, otherAsset), save = true)).error)
        assertEquals(200, save("editDevice", asset, "plant" to first.id).status)
        assertEquals("invalidLocation", execute(Workspace(target.screen, target.id, save = true)).error)
        assertEquals("A", panel("devices", site.id).rows.single { it.screen == "device" }.detail)
        assertEquals(200, save("editDevice", asset, "plant" to "").status)
        assertTrue(panel("assetTargets", asset).rows.none { it.label == "siteOnly" })
    }

    @Test fun invalidSettingsAndDisabledSensorsNeverWriteReadingsOrRemoveHistory() {
        val device = device()
        val channel = channel(device)
        assertEquals("invalidThresholds", save("channel", channel, "high" to "-5").error)
        for (invalid in listOf("NaN", "Infinity", "-Infinity", "1e320", "not a number")) {
            assertEquals("invalidReading", save("reading", channel, "value" to invalid).error)
            assertEquals("invalidReading", save("channel", channel, "low" to invalid).error)
        }
        assertTrue(panel("readings", channel).rows.isEmpty())
        assertEquals(200, save("reading", channel, "value" to "25").status)
        for ((target, key) in listOf("channel" to channel, "editDevice" to device)) {
            assertEquals(200, save(target, key, "enabled" to "false").status)
            assertTrue(panel("alerts", site.id).rows.isEmpty())
            assertTrue(panel("measurements", site.id).rows.isEmpty())
            val disabled = Workspace("reading", channel, save = true, values = mapOf("value" to "1"))
            assertEquals("channelDisabled", execute(disabled).error)
            assertEquals("1", panel("readings", channel).rows.single { it.label == "measurements" }.name)
            assertEquals(200, save(target, key, "enabled" to "true").status)
            assertTrue(panel("alerts", site.id).rows.single().warning)
        }
    }
}
