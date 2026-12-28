package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.CreatePlant
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*

class GuestMonitoringTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private val db = ProfileDatabase(driver)
    private val root = createTempDirectory()
    private val store = RecordStore(db, ProfileKey.Default.directory(root.toString())) {}
    private val now = 1_798_500_000_000L
    private val site = idForRecord()
    private val other = idForRecord()
    private val q = db.workspaceQueries

    init {
        db.siteQueries.insertSite(site, "Shared", "shared", "2026-01-01T00:00:00Z")
        db.siteQueries.insertSite(other, "Private", "private", "2026-01-01T00:00:00Z")
    }

    @AfterTest fun close() {
        driver.close()
        root.toFile().deleteRecursively()
    }

    private fun guest(query: Workspace, plants: Boolean = true) = db.transactionWithResult {
        WorkspaceController(db, query, now, PlantBrowser(db) {}, store, {}).guestMonitoring(site, plants)
    }

    private fun panel(screen: String, id: String = "") = assertNotNull(guest(Workspace(screen, id))?.panel, screen)

    private fun save(screen: String, id: String, vararg edits: Pair<String, String>) {
        val fields = panel(screen, id).fields.associate { it.key to it.value }
        val result = guest(Workspace(screen, id, save = true, values = fields + edits))
        assertEquals(200, result?.status)
        assertNull(result?.panel)
    }

    @Test fun sitePlanReadingsAndAlertsUseTheHostsRecords() {
        val plant = store.execute(CreatePlant(site, "Rose", "First")).data.single().id
        val menu = panel("guestMonitoring")
        assertTrue(menu.rows.all { it.screen.startsWith("guest") && it.id.isEmpty() })
        assertEquals("Shared", menu.subject)
        val create = panel("guestPlantDevices", plant).rows.single { it.screen == "guestNewDevice" }
        assertEquals(plant, panel(create.screen, create.id).fields.single { it.key == "plant" }.value)
        save(create.screen, create.id, "name" to "Lamp", "kind" to "light")
        val device = panel("guestDevices").rows.single { it.screen == "guestDevice" }
        val batch = panel("guestDevices").rows.filter { it.screen in setOf("guestDisableEquipment", "guestEnableEquipment", "guestAssignSite") }
        assertEquals(3, batch.size)
        assertTrue(batch.all { it.id.isEmpty() })
        assertEquals(plant, panel("guestPlantDevices", plant).rows.single { it.screen == "guestAssignPlant" }.id)
        assertEquals(device, panel("guestPlantDevices", plant).rows.single { it.screen == "guestDevice" })
        assertEquals("", panel("guestPlantDevices", plant).rows.single { it.screen == "guestDevices" }.id)
        assertEquals("First", device.detail)
        assertTrue(panel("guestDevice", device.id).rows.all { it.screen.isEmpty() || it.screen.startsWith("guest") })
        save("guestWindow", device.id, "start" to "20:00", "end" to "06:00")
        assertEquals("windowOvernight", panel("guestSchedules").rows.single().badge)
        save("guestNewChannel", device.id, "name" to "Room", "unit" to "°C", "high" to "25", "rank" to "1")
        val channel = panel("guestMeasurements").rows.single()
        assertEquals("guestChannel", channel.screen)
        val rules = panel("guestChannel", channel.id).rows.single { it.screen == "guestChannelAlertPolicy" }
        assertFailsWith<LocalFailure> { save(rules.screen, rules.id, "missingMinutes" to "0") }
        save(rules.screen, rules.id, "severity" to "critical", "missingMinutes" to "60")
        assertEquals("critical", panel(rules.screen, rules.id).fields.single { it.key == "severity" }.value)
        assertNull(guest(Workspace("guestSiteNotifications", channel.id, save = true, values = mapOf("enabled" to "false"))))
        save("guestReading", channel.id, "value" to "25.5")
        assertEquals(plant, q.historyData(channel.id, 0, Long.MAX_VALUE, 1, 0).executeAsOne().plant_id)
        assertEquals("25.5 °C", panel("guestAlerts").rows.single().detail)
        val plantRows = panel("guestPlantMeasurements", plant).rows
        assertEquals(channel.id, plantRows.single { it.screen == "guestChannel" }.id)
        assertTrue(plantRows.any { it.screen == "guestChannelLayout" })
        assertEquals(channel.id, panel("guestPlantSuggestions", plant).rows.single().id)
        assertEquals(channel.id, panel("guestFavoriteChannels").rows.single().id)
        val alert = panel("guestChannel", channel.id).rows.single { it.screen == "guestAcknowledge" }
        save(alert.screen, alert.id)
        assertTrue(panel("guestAlerts").rows.isEmpty())
        val episode = panel("guestAlertEpisodes", channel.id).rows.single { it.screen == "guestAlertEpisode" }
        assertTrue(panel(episode.screen, episode.id).rows.any { it.badge == "acknowledged" })
        val readings = panel("guestReadings", channel.id)
        assertFalse(readings.canExport)
        assertTrue(readings.rows.any { it.name == "25.5 °C" && it.screen.isEmpty() })
        val report = panel("guestReadingPeriods", channel.id).rows.first()
        assertTrue(panel(report.screen, report.id).rows.any { it.name == "25.5 °C" })
    }

    @Test fun assignmentBatchesCheckSourceTargetAndCurrentPageBeforeWriting() {
        val plant = store.execute(CreatePlant(site, "Rose", "Visible", room = "Room", zone = "Zone")).data.single().id
        val old = store.execute(CreatePlant(site, "Rose", "Archived")).data.single().id
        val foreign = store.execute(CreatePlant(other, "Iris", "Private", room = "Room", zone = "Zone")).data.single().id
        val room = db.dashboardQueries.findRoom(site, "room").executeAsOne()
        val zone = db.dashboardQueries.findZone(room, "zone").executeAsOne()
        val otherRoom = db.dashboardQueries.findRoom(other, "room").executeAsOne()
        val otherZone = db.dashboardQueries.findZone(otherRoom, "zone").executeAsOne()
        val device = idForRecord()
        val hidden = idForRecord()
        val privateDevice = idForRecord()
        q.insertAsset(device, site, null, "Probe", "sensor", 1)
        q.insertAsset(hidden, site, old, "Archived probe", "sensor", 1)
        q.insertAsset(privateDevice, other, null, "Private probe", "sensor", 1)
        store.execute(RecordRequest.RecordStage(old, "archived"))
        for ((target, key) in listOf("Room" to otherRoom, "Zone" to otherZone, "Plant" to foreign, "Plant" to old)) {
            for (action in listOf("Assign", "Detach")) assertFailsWith<LocalFailure> { panel("guest$action$target", key) }
        }
        assertFailsWith<LocalFailure> { panel("guestAssignSite", other) }
        assertFailsWith<LocalFailure> { panel("guestDevice", hidden) }
        val choices = panel("guestAssignRoom", room).fields
        assertEquals("$device:$site", choices.single().key)
        val write = Workspace("guestAssignRoom", room, save = true, values = mapOf(choices.single().key to "true"))
        assertFailsWith<LocalFailure> { guest(write, plants = false) }
        for (extra in listOf("$hidden:$old", "$privateDevice:$other")) {
            assertFailsWith<LocalFailure> { guest(write.copy(values = write.values + (extra to "true"))) }
        }
        assertNull(q.assetPlace(device).executeAsOneOrNull())
        assertEquals(200, guest(write)?.status)
        assertEquals("Room", q.assetPlace(device).executeAsOne().room)
        save("guestAssignZone", zone, "$device:$room" to "true")
        assertFailsWith<LocalFailure> { guest(write) }
        assertEquals("Zone", q.assetPlace(device).executeAsOne().zone)
        save("guestAssignPlant", plant, "$device:$zone" to "true")
        assertNull(q.assetPlace(device).executeAsOneOrNull())
        val detach = panel("guestAssignPlant", plant).rows.single { it.screen == "guestDetachPlant" }
        assertFailsWith<LocalFailure> { save(detach.screen, detach.id, device to "true") }
        assertEquals(plant, q.asset(device).executeAsOne().plant_id)
        save(detach.screen, detach.id, device to "true", "confirm" to "true")
        assertNull(q.asset(device).executeAsOne().plant_id)
        save("guestDisableEquipment", "", "$device:$site" to "true", "confirm" to "true")
        assertEquals(0, q.asset(device).executeAsOne().enabled)
        save("guestEnableEquipment", "", "$device:$site" to "true", "confirm" to "true")
        assertEquals(1, q.asset(device).executeAsOne().enabled)
        assertEquals(old, q.asset(hidden).executeAsOne().plant_id)
        assertNull(q.assetPlace(privateDevice).executeAsOneOrNull())
    }

    @Test fun pageBoundSelectionRejectsAnUnseenKeyAndHonorsTheSearch() {
        val ids = List(21) { index ->
            idForRecord().also { q.insertAsset(it, site, null, "Probe " + index.toString().padStart(2, '0'), "sensor", 1) }
        }
        val screen = "guestDisableEquipment"
        val first = assertNotNull(guest(Workspace(screen, search = "probe")))
        assertTrue(first.hasNext)
        val fields = first.panel!!.fields.associate { it.key to it.value } + ("confirm" to "true")
        val key = ids.first() + ":" + site
        val write = Workspace(screen, search = "probe", save = true, values = fields + (key to "true"))
        assertFailsWith<LocalFailure> { guest(write.copy(values = write.values + (ids.last() + ":" + site to "true"))) }
        assertEquals(1, q.asset(ids.first()).executeAsOne().enabled)
        val saved = assertNotNull(guest(write))
        assertFalse(saved.hasNext)
        assertNull(saved.panel)
        assertEquals(0, q.asset(ids.first()).executeAsOne().enabled)
        val exact = Workspace(screen, search = "20")
        val card = guest(exact)!!.panel!!
        assertEquals(2, card.fields.size)
        val choice = card.fields.associate { it.key to "true" }
        assertFailsWith<LocalFailure> { guest(Workspace(screen, save = true, values = choice)) }
        assertEquals(200, guest(exact.copy(save = true, values = choice))?.status)
        assertEquals(0, q.asset(ids.last()).executeAsOne().enabled)
    }

    @Test fun archivedAssignmentsAreNotNavigableThroughMeasurementsOrComparisons() {
        val old = store.execute(CreatePlant(site, "Rose", "Archived")).data.single().id
        val attached = idForRecord()
        val free = idForRecord()
        val hidden = idForRecord()
        val visible = idForRecord()
        q.insertAsset(attached, site, old, "Archived sensor", "sensor", 1)
        q.insertAsset(free, site, null, "Shared sensor", "sensor", 1)
        q.insertChannel(hidden, attached, "Hidden", "temperature", "°C", null, 25.0, 1, 1)
        q.insertChannel(visible, free, "Visible", "temperature", "°C", null, 25.0, 1, 2)
        q.recordReading(idForRecord(), hidden, old, now - 100, now, 30.0, "manual", "good")
        assertEquals(1, panel("guestComparisons").rows.size)
        store.execute(RecordRequest.RecordStage(old, "archived"))
        for (screen in listOf("guestMeasurements", "guestFavoriteChannels", "guestStaleMeasurements")) {
            assertEquals(visible, panel(screen).rows.single().id)
        }
        assertTrue(panel("guestComparisons").rows.isEmpty())
        assertTrue(panel("guestAlerts").rows.isEmpty())
        assertFailsWith<LocalFailure> { panel("guestChannelAlertPolicy", hidden) }
        assertFailsWith<LocalFailure> { panel("guestAlertEpisodes", hidden) }
    }

    @Test fun reassignmentAlsoRemovesPreviousAlertEpisodesFromListsAndDirectRoutes() {
        val plant = store.execute(CreatePlant(site, "Rose", "First")).data.single().id
        val device = idForRecord()
        val channel = idForRecord()
        q.insertAsset(device, site, plant, "Probe", "sensor", 1)
        q.insertChannel(channel, device, "Temperature", "temperature", "°C", null, 25.0, 1, null)
        q.recordReading(idForRecord(), channel, plant, now - 100, now, 30.0, "manual", "good")
        val past = panel("guestAlertEpisodes", channel).rows.single { it.screen == "guestAlertEpisode" }
        save("guestAssignSite", "", "$device:$plant" to "true")
        assertTrue(panel("guestAlertEpisodes", channel).rows.none { it.screen == past.screen })
        assertFailsWith<LocalFailure> { panel(past.screen, past.id) }
        q.recordReading(idForRecord(), channel, null, now, now, 27.0, "manual", "good")
        val active = panel("guestAlertEpisodes", channel).rows.single { it.screen == past.screen }
        assertEquals(now, active.at)
        assertTrue(panel(active.screen, active.id).rows.none { it.at == now - 100 })
    }

    @Test fun channelTypePickerScopesBothTheDeviceAndTheComposedChannelIdToTheSharedSite() {
        val device = idForRecord()
        val foreign = idForRecord()
        val custom = idForRecord()
        q.insertAsset(device, site, null, "Shared sensor", "sensor", 1)
        q.insertAsset(foreign, other, null, "Private sensor", "sensor", 1)
        repeat(100) { q.insertPreset(idForRecord(), "measureTypes", "Type $it", "type $it", "") }
        q.insertPreset(custom, "measureTypes", "Zinc", "zinc", "")
        val deviceRows = panel("guestDevice", device).rows
        assertTrue(deviceRows.none { it.screen == "guestNewChannel" })
        val picker = deviceRows.single { it.screen == "guestChannelTypes" }
        assertEquals(device, picker.id)
        val search = Workspace(picker.screen, picker.id, search = "zinc")
        val result = assertNotNull(guest(search)?.panel)
        val create = result.rows.single { it.screen == "guestNewChannel" && it.id == "$device:$custom" }
        val values = panel(create.screen, create.id).fields.associate { it.key to it.value } +
            mapOf("name" to "Reading", "unit" to "mg")
        val write = Workspace(create.screen, create.id, save = true, values = values)
        assertFailsWith<LocalFailure> { guest(search.copy(id = foreign)) }
        assertFailsWith<LocalFailure> { guest(Workspace(create.screen, "$foreign:$custom")) }
        assertFailsWith<LocalFailure> { guest(write.copy(id = "$foreign:$custom")) }
        assertFailsWith<LocalFailure> { guest(write, plants = false) }
        assertTrue(q.channels(foreign, "", 1, 0).executeAsList().isEmpty())
        assertEquals(200, guest(write)?.status)
        assertEquals(custom, q.channels(device, "", 1, 0).executeAsOne().kind)
    }

    @Test fun guestMayUseExistingTypesButCannotMutateTheCatalogOrAccessOtherSites() {
        val foreign = idForRecord()
        val sensor = idForRecord()
        val local = idForRecord()
        val custom = idForRecord()
        q.insertAsset(foreign, other, null, "Private device", "light", 1)
        q.insertChannel(sensor, foreign, "Private channel", "temperature", "°C", null, 22.0, 1, null)
        q.insertAsset(local, site, null, "Lamp", "light", 1)
        q.insertPreset(custom, "measureTypes", "Shared type", "shared type", "")
        val hidden = store.execute(CreatePlant(other, "Iris", "Hidden", room = "Room")).data.single().id
        val archived = store.execute(CreatePlant(site, "Rose", "Old")).data.single().id
        store.execute(RecordRequest.RecordStage(archived, "archived"))
        for (screen in listOf("guestPlantDevices", "guestPlantMeasurements", "guestPlantSuggestions", "guestNewDevice")) {
            assertFailsWith<LocalFailure>(screen) { guest(Workspace(screen, hidden)) }
            assertFailsWith<LocalFailure>(screen) { guest(Workspace(screen, archived)) }
        }
        val room = db.dashboardQueries.findRoom(other, "room").executeAsOne()
        assertNull(guest(Workspace("guestMeasureTypes")))
        assertNull(guest(Workspace("devices", other)))
        assertTrue(panel("guestMeasurements").rows.isEmpty())
        assertTrue(panel("guestDevices").rows.none { it.id == foreign })
        val editor = panel("guestEditDevice", local)
        assertTrue(editor.stageIcons.isEmpty())
        assertTrue(editor.fields.single { it.key == "plant" }.options.none { it.value == hidden })
        assertTrue(panel("guestNewChannel", local).fields.single { it.key == "kind" }.options.any { it.value == custom })
        val reading = Workspace("guestReading", sensor, save = true, values = mapOf("value" to "25"))
        for (request in listOf(
            Workspace("guestDevices", other), Workspace("guestChannel", sensor), Workspace("guestDevice", foreign),
            Workspace("guestChannelAlertPolicy", sensor), Workspace("guestReadingReport", "$sensor:all"), Workspace("guestAcknowledge", "$sensor:${idForRecord()}"),
            Workspace("guestAssetTarget", "$local:r$room", save = true), reading,
            Workspace("guestWindow", foreign, save = true, values = mapOf("start" to "11:00", "end" to "22:00")),
        )) assertFailsWith<LocalFailure>(request.screen) { guest(request) }
        assertFailsWith<LocalFailure> { save("guestNewChannel", local, "kind" to idForRecord(), "name" to "X", "unit" to "s") }
        save("guestNewChannel", local, "kind" to custom, "name" to "X", "unit" to "s")
        assertEquals(custom, q.channel(panel("guestMeasurements").rows.single().id).executeAsOne().kind)
        assertFailsWith<LocalFailure> { save("guestEditDevice", local, "plant" to hidden) }
        assertFailsWith<LocalFailure> { guest(Workspace("guestDevice", local), plants = false) }
        assertNull(q.asset(local).executeAsOne().plant_id)
        assertNull(q.windowForAsset(foreign).executeAsOneOrNull())
        assertNull(q.assetPlace(local).executeAsOneOrNull())
        assertEquals(0L, q.stats(sensor, 0, Long.MAX_VALUE).executeAsOne().count)
    }
}
