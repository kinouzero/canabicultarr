package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlinx.io.files.Path

class WorkspaceMeasurementTypesTest {
    private val work = createTempDirectory()
    private val archive = Path(work.resolve("profile.cana").toString())
    private var root = Path(Files.createDirectory(work.resolve("source")).toString())

    private fun open() = JdbcSqliteDriver("jdbc:sqlite:$root/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    private fun execute(request: RecordRequest) = localCall({ false }, ::open) { db, check ->
        RecordStore(db, root, check).execute(request)
    }
    private fun panel(screen: String, id: String = "") = assertNotNull(execute(Workspace(screen, id)).panel, screen)
    private fun save(screen: String, id: String, vararg changes: Pair<String, String>): RecordResult {
        val fields = panel(screen, id).fields.associate { it.key to it.value }
        return execute(Workspace(screen, id, save = true, values = fields + changes))
    }
    private fun backup(operation: String) = BackupRequest(operation, "").execute(root, archive, ::open) { false }

    private val site = localSites(SiteRequest.Create("Garden"), { false }, { root }, ::open).data.single()
    private val plant = execute(RecordRequest.CreatePlant(site.id, "Rose")).data.single().id

    @AfterTest fun close() { work.toFile().deleteRecursively() }

    private fun probe(): String {
        assertNull(save("newDevice", plant, "name" to "Probe").error)
        return panel("plantDevices", plant).rows.single { it.screen == "device" }.id
    }

    private fun moisture(): String {
        assertNull(save("newMeasureType", "", "name" to "Substrate", "code" to "MOISTURE_1",
            "nature" to "substrate_moisture", "unit" to "%", "decimal_places" to "1").error)
        return panel("measureTypes").rows.single { it.name == "Substrate" }.id
    }

    @Test fun channelPickerFindsAndUsesTypesBeyondTheFirstHundred() {
        val type = moisture()
        open().use { driver ->
            val db = ProfileDatabase(driver)
            db.transaction {
                repeat(100) {
                    val name = "Depth $it"
                    db.workspaceQueries.insertPreset(idForRecord(), "measureTypes", name, name.lowercase(), "")
                }
            }
        }
        val device = probe()
        val picker = panel("device", device).rows.single { it.screen == "channelTypes" }
        val first = panel(picker.screen, picker.id)
        assertTrue(first.searchable)
        assertTrue(first.rows.any { it.id == "$device:temperature" && it.screen == "newChannel" })
        val last = execute(Workspace(picker.screen, picker.id, page = 6))
        assertFalse(last.hasNext)
        val choice = assertNotNull(last.panel).rows.single()
        assertEquals("$device:$type", choice.id)
        assertEquals("newChannel", choice.screen)
        val filtered = execute(Workspace(picker.screen, picker.id, search = "SUBSTRATE"))
        assertEquals(choice, assertNotNull(filtered.panel).rows.single())
        val catalog = execute(Workspace("measureTypes", search = "substrate"))
        assertEquals(type, assertNotNull(catalog.panel).rows.single().id)
        assertEquals(422, save(choice.screen, choice.id, "name" to "North", "kind" to "temperature", "unit" to "°C").status)
        assertNull(save(choice.screen, choice.id, "name" to "North").error)
        val row = panel("device", device).rows.single { it.screen == "channel" }
        assertTrue("Substrate" in row.name)
        assertEquals("%", row.detail)
    }

    @Test fun validatesDefinitionsAndOnlyRemovesConfirmedUnusedTypes() {
        val id = moisture()
        for (code in listOf("1bad", "air humidity", "ph", "a".repeat(51), "moisture_1")) {
            assertEquals("measurementCodeInvalid", save("newMeasureType", "", "name" to "Second", "code" to code).error)
        }
        assertEquals("measurementMoistureUnit", save("measureType", id, "unit" to "m").error)
        assertEquals(422, save("measureType", id, "decimal_places" to "7").status)
        assertEquals(422, save("measureType", id, "nature" to "invented").status)
        assertNull(save("measureType", id, "name" to "Depth", "code" to "depth", "unit" to "cm",
            "nature" to "water_level", "decimal_places" to "2").error)
        val row = panel("measureTypes").rows.single { it.id == id }
        assertEquals("Depth", row.name)
        assertEquals("serverLevel", row.badge)
        assertEquals("depth · 0.00 cm", row.detail)
        assertEquals(422, save("deleteMeasureType", id).status)
        assertNull(save("deleteMeasureType", id, "confirm" to "true").error)
        assertEquals(404, execute(Workspace("measureType", id)).status)
        assertEquals(404, execute(Workspace("deleteMeasureType", "battery")).status)
    }

    @Test fun channelUsesDefinitionWithoutRoundingThresholdsAndPreventsStaleDeletion() {
        val id = moisture()
        val device = probe()
        val delete = panel("measureType", id).rows.single { it.screen == "deleteMeasureType" }
        assertEquals("measurementUnitMismatch", save("newChannel", device, "name" to "North", "kind" to id, "unit" to "cm").error)
        assertNull(save("newChannel", device, "name" to "North", "kind" to id, "low" to "35").error)
        val channel = panel("device", device).rows.single { it.screen == "channel" }.id
        assertNull(save("reading", channel, "value" to "34.98").error)
        assertEquals("35.0 %", panel("measurements", site.id).rows.single().detail)
        assertEquals("checkMoisture", panel("plantSuggestions", plant).rows.single().label)
        val suggestion = assertNotNull((execute(RecordRequest.GetPlant(plant)).data.single() as Plant).readingSuggestion)
        assertEquals("checkMoisture", suggestion.action)
        assertEquals("34.98 %", suggestion.value)
        assertEquals(listOf("name"), panel("measureType", id).fields.map { it.key })
        assertEquals(422, save("measureType", id, "unit" to "cm").status)
        assertNull(save("channel", channel, "enabled" to "false").error)
        assertEquals("measurementInUse", execute(Workspace(delete.screen, delete.id, save = true,
            values = mapOf("confirm" to "true"))).error)
        assertEquals(200, save("measureType", id, "name" to "West").status)
    }

    @Test fun restoresDefinedAndLegacyTypesAndProtectsTheirChannelUnits() {
        val id = moisture()
        val legacy = idForRecord()
        open().use { ProfileDatabase(it).workspaceQueries.insertPreset(legacy, "measureTypes", "Legacy", "legacy", "") }
        val device = probe()
        assertNull(save("newChannel", device, "name" to "Legacy probe", "kind" to legacy, "unit" to "mm").error)
        assertNull(save("newChannel", device, "name" to "Probe", "kind" to id).error)
        val saved = backup("export")
        assertNull(saved.error)
        root = Path(Files.createDirectory(work.resolve("target")).toString())
        assertEquals(saved, backup("restore"))
        assertNull(save("measureType", legacy, "name" to "Original").error)
        val rows = panel("measureTypes").rows
        assertEquals("Original", rows.single { it.id == legacy }.name)
        assertEquals("moisture_1 · 0.0 %", rows.single { it.id == id }.detail)
        open().use {
            val db = ProfileDatabase(it)
            assertEquals("", db.workspaceQueries.preset(legacy, "measureTypes").executeAsOne().body)
            val changed = MeasurementDefinition("depth", "water_level", "cm", 2)
            db.workspaceQueries.editPreset("Substrate", "substrate", wire.encodeToString(changed), id, "measureTypes")
        }
        Files.delete(work.resolve("profile.cana"))
        assertEquals("backupInvalid", backup("export").error)
    }
}
