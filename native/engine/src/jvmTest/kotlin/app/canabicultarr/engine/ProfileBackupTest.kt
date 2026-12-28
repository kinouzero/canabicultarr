package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import java.nio.file.Files
import java.util.Base64
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.uuid.Uuid
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.serialization.json.*

class ProfileBackupTest {

    private fun plantWithCustomStages(): String {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        source.run(RecordStage(plant.id, "growth"))
        fun insert(name: String, next: String): String {
            source.run(Workspace("newStage", save = true, values = mapOf(
                "name" to name, "after" to "growth", "days" to "2", "reminder" to "Check", "next" to next,
                "icon" to "bell", "watering" to "false", "waterLiters" to "1,5", "flushDays" to "0", "maintenance" to "true",
            )))
            return source.execute(Stages(plant.id)).stageOptions.single { it.name == name }.value
        }
        val recovery = insert("Recovery", "flowering")
        val review = insert("Review", recovery)
        source.run(Workspace("newStagePath", "growth", save = true, values = mapOf(
            "requiresHarvestWeight" to "false",
            "name" to "Begin review", "target" to review, "order" to "1",
        )))
        val cycle = assertNotNull(source.execute(Workspace("lifecycle", plant.id)).panel)
        val action = cycle.rows.single { it.screen == "applyStagePath" }
        source.run(Workspace(action.screen, action.id, save = true))
        return plant.id
    }

    @Test fun deletingAPlantKeepsReadingsOutOfCurrentSiteAndGuestMeasurementsAfterRestore() {
        val site = source.site().id
        val plant = source.run(CreatePlant(site, "Rose")).single().id
        val asset = idForRecord()
        val channel = idForRecord()
        source.open().use {
            val db = ProfileDatabase(it)
            val q = db.workspaceQueries
            q.insertAsset(asset, site, plant, "Probe", "sensor", 1)
            q.insertChannel(channel, asset, "Temp", "temperature", "°C", null, 25.0, 1, null)
            q.recordReading(idForRecord(), channel, plant, 1000, 1000, 30.0, "manual", "good")
            db.placeChannelsQueries.setPosition("plant:$plant", channel, 1)
        }
        assertTrue(source.execute(Workspace("alerts", site)).panel!!.rows.any { it.id == channel })
        val link = source.execute(Workspace("plant", plant)).panel!!.rows.single { it.screen == "removeLocalPlant" }
        source.execute(Workspace(link.screen, link.id, save = true, values = mapOf("confirm" to "true")))
        assertNull(source.backup(false).error)
        assertNull(target.backup(true).error)
        for (profile in listOf(source, target)) {
            assertTrue(profile.execute(Workspace("alerts", site)).panel!!.rows.none { it.id == channel })
            profile.open().use {
                val db = ProfileDatabase(it)
                assertNull(db.workspaceQueries.asset(asset).executeAsOne().plant_id)
                val old = db.workspaceQueries.historyData(channel, 0, 2000, 10, 0).executeAsOne()
                assertEquals(plant, old.former_plant_id)
                assertNull(old.plant_id)
                assertEquals(30.0, old.value_)
                assertTrue(db.comparisonQueries.recentSamples(listOf(channel)).executeAsList().isEmpty())
                assertEquals(0L, db.guestChannelHistoryQueries.guestStats(channel, null, 0, 2000).executeAsOne().samples)
                db.workspaceQueries.recordReading(idForRecord(), channel, null, 1500, 1500, 20.0, "manual", "good")
                assertEquals(20.0, db.comparisonQueries.recentSamples(listOf(channel)).executeAsOne().sample)
                assertEquals(1L, db.guestChannelHistoryQueries.guestStats(channel, null, 0, 2000).executeAsOne().samples)
            }
        }
    }

    @Test fun repottingBackupRetainsThePotAndSubstrateWithoutReplayingMovements() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single().id
        source.run(RecordStage(plant, "growth"))
        val pot = source.run(CreateItem("Pot", "pc", 0)).single().id
        val soil = source.run(CreateItem("Mix", "L", 1)).single().id
        fun save(screen: String, key: String, vararg edits: Pair<String, String>) {
            val request = Workspace(screen, key)
            val fields = source.execute(request).panel!!.fields.associate { it.key to it.value }
            assertEquals(200, source.execute(request.copy(save = true, values = fields + edits)).status)
        }
        source.run(MoveStock(pot, 2))
        source.run(MoveStock(soil, 50))
        save("item", pot, "kind" to "stockPot")
        save("item", soil, "kind" to "stockSoil")
        save("potCapacity", pot, "liters" to "3.5")
        save("stageSubstrate", "growth:$soil", "quantity" to "1.5")
        fun route(profile: Profile) = profile.execute(Workspace("plant", plant)).panel!!.rows.single { it.screen == "repot" }.id
        save("repot", route(source), "caption" to "Repot", "pot" to pot)
        save("repot", route(source), "caption" to "Repot", "pot" to pot, "previous" to "return")
        save("repot", route(source), "caption" to "Add mix")
        val exported = source.backup(false)
        assertNull(exported.error)
        assertEquals(3L, exported.data.single().repots)
        // A pot issue cannot double as a substrate withdrawal, even for the same entry.
        val original = file.readBytes()
        val path = Path(file.path)
        val pages = readJsonPages(path)
        val change = pages[pages.lastIndex - 1].jsonArray.first().jsonObject
        val uses = pages.last().jsonArray
        val altered = uses.map { use ->
            if (use.jsonObject.getValue("entry") == change.getValue("entry")) {
                JsonObject(use.jsonObject + ("movement" to change.getValue("issue")))
            } else use
        }
        SystemFileSystem.sink(path).buffered().use { output ->
            val writer = BackupWriter(output, "")
            pages.dropLast(1).forEach { writer.page(it) }
            writer.page(JsonArray(altered))
        }
        assertEquals("backupInvalid", target.backup(true).error)
        target.verifyEmpty()
        file.writeBytes(original)
        assertEquals(exported, target.backup(true))
        val restored = target.execute(Workspace("repot", route(target))).panel!!
        assertEquals("Pot · 3.5 L", restored.rows.single { it.label == "currentPot" }.name)
        assertEquals("1.5", restored.fields.single { it.key == "soil:$soil" }.value)
        assertEquals(5L, (target.run(GetItem(soil)).single() as StockItem).balance)
        assertEquals(1L, (target.run(GetItem(pot)).single() as StockItem).balance)

        val removal = target.execute(Workspace("plant", plant)).panel!!.rows.single { it.screen == "removeLocalPlant" }
        target.execute(Workspace(removal.screen, removal.id, save = true, values = mapOf("confirm" to "true")))
        assertTrue(file.delete())
        val result = target.backup(false)
        assertNull(result.error)
        val remaining = result.data.single()
        assertEquals(0L, remaining.repots)
        assertEquals(0L, remaining.substrateUses)
        assertEquals(exported.data.single().movements, remaining.movements)
        assertEquals(5L, (target.run(GetItem(soil)).single() as StockItem).balance)
        assertEquals(1L, (target.run(GetItem(pot)).single() as StockItem).balance)
    }

    @Test fun customStageOrderDestinationsAndHistorySurviveRestore() {
        val id = plantWithCustomStages()
        val before = source.execute(Stages(id))
        val export = source.backup(false)
        assertNull(export.error)
        assertEquals(2L, export.data.single().customStages)
        assertEquals(export, target.backup(true))

        val restored = target.execute(Stages(id))
        assertEquals(before.stageOptions, restored.stageOptions)
        val ordered = restored.stageOptions.dropWhile { it.value != "growth" }.drop(1)
        assertEquals(listOf("Review", "Recovery"), ordered.take(2).map { it.name })
        val entry = restored.data.first() as Stage
        assertEquals(ordered.first().value, entry.stage)
        assertEquals("Review", entry.stageName)
        assertEquals(stageSymbols.getValue("bell"), entry.stageIcon)
        assertEquals(listOf("maintenance"), target.execute(Entries(id)).careActions)
        assertEquals("Begin review", entry.actionName)
        val paths = assertNotNull(target.execute(Workspace("stagePaths", "growth")).panel)
        assertEquals(entry.stage, paths.rows.single { it.screen == "stagePath" }.badge)
        val rule = assertNotNull(target.execute(Workspace("rule", entry.stage)).panel)
        assertEquals(ordered[1].value, rule.fields.single { it.key == "next" }.value)
    }

    @Test fun restoredCustomStageKeepsItsWaterVolumeProductsAndDoses() {
        val id = plantWithCustomStages()
        val stage = (source.run(GetPlant(id)).single() as Plant).stage
        val stock = source.run(CreateItem("Blend", "ml", 3)).single().id
        source.run(MoveStock(stock, 1000))
        fun save(screen: String, key: String, vararg edits: Pair<String, String>) {
            val request = Workspace(screen, key)
            val fields = source.execute(request).panel!!.fields.associate { it.key to it.value }
            source.run(request.copy(save = true, values = fields + edits))
        }
        save("item", stock, "kind" to "stockFertilizer")
        save("rule", stage, "watering" to "true")
        save("newWateringProduct", stage, "product" to stock, "dose" to "0,25")
        save("rule", stage, "flushDays" to "2")
        val plant = source.run(GetPlant(id)).single() as Plant
        save("strainRule", "${plant.strainId}:$stage", "flushDays" to "0")
        save("newFertilizerPeriod", stage, "unit" to "percent", "end" to "50")
        val settings = source.execute(Workspace("wateringProducts", stage)).panel!!
        val period = settings.rows.single { it.screen == "fertilizerPeriod" }
        save("newWateringProduct", period.id, "product" to stock, "dose" to "0,125")
        save("wateringSettings", "", "mode" to "fertilizer")
        val backup = source.backup(false)
        assertEquals(1L, backup.data.single().fertilizerPeriods)
        assertEquals(2L, backup.data.single().stageFertilizers)
        assertEquals(backup, target.backup(true))
        val journal = target.execute(Entries(id))
        assertEquals("wateringWithFertilizer", journal.wateringPreferred)
        assertTrue(journal.wateringHint.isEmpty())
        assertEquals("1.5", journal.waterLiters)
        assertEquals(listOf(LocalSupply(stock, "0.125", true)), journal.wateringProducts)
    }

    @Test fun restoredSiteKeepsItsOverviewAndRejectsAnInvalidLayoutBeforeReplacingData() {
        val site = source.site().id
        val editor = Workspace("overviewLayout", site)
        val original = source.execute(editor).panel!!.fields.single()
        val layout = original.options.reversed().joinToString(",") { if (it.value == "alerts") "-alerts" else it.value }
        source.execute(editor.copy(save = true, values = mapOf(original.key to layout)))
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val pages = readJsonPages(path)
        val row = pages[1].jsonArray.single().jsonObject
        assertEquals(layout, row.getValue("overviewLayout").jsonPrimitive.content)
        SystemFileSystem.sink(path).buffered().use { output ->
            val writer = BackupWriter(output, "")
            writer.page(pages.first())
            writer.page(JsonArray(listOf(JsonObject(row + ("overviewLayout" to JsonPrimitive("invalid"))))))
            pages.drop(2).forEach { writer.page(it) }
        }
        assertEquals("backupInvalid", target.backup(true).error)
        target.verifyEmpty()
        SystemFileSystem.sink(path).buffered().use { output ->
            val writer = BackupWriter(output, "")
            pages.forEach { writer.page(it) }
        }
        assertNull(target.backup(true).error)
        assertEquals(layout, target.execute(editor).panel!!.fields.single().value)
    }

    @Test fun restoreChecksTheChannelTargetBeforeApplyingItsLayout() {
        val site = source.site().id
        val asset = idForRecord()
        val key = idForRecord()
        source.open().use { driver ->
            val db = ProfileDatabase(driver)
            db.workspaceQueries.insertAsset(asset, site, null, "Meter", "sensor", 1)
            db.workspaceQueries.insertChannel(key, asset, "Battery", "battery", "%", 20.0, null, 1, null)
            db.placeChannelsQueries.setPosition("site:$site", key, 0)
        }
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val pages = readJsonPages(path)
        val channelIndex = pages.indexOfFirst { it is JsonArray && "tileScope" in it.first().jsonObject }
        val channel = pages[channelIndex].jsonArray.single().jsonObject
        fun restore(row: JsonObject): String? {
            SystemFileSystem.sink(path).buffered().use { output ->
                val writer = BackupWriter(output, "")
                pages.forEachIndexed { index, original ->
                    writer.page(if (index == channelIndex) JsonArray(listOf(row)) else original)
                }
            }
            return target.backup(true).error
        }
        assertEquals("backupInvalid", restore(JsonObject(channel + ("tileScope" to JsonPrimitive("room:$site")))))
        target.verifyEmpty()
        assertNull(restore(JsonObject(channel - "tileScope" - "tilePosition")))
        assertTrue(target.execute(Workspace("siteChannels", site)).panel!!.rows.any { it.id == key })
    }

    @Test fun invalidOrInterruptedSettingsRestoreDoesNotOverwriteTheDestinationPreference() {
        val settings = Workspace("wateringSettings")
        fun Profile.mode() = execute(settings).panel!!.fields.single().value
        source.site()
        source.run(settings.copy(save = true, values = mapOf("mode" to "fertilizer")))
        target.run(settings.copy(save = true, values = mapOf("mode" to "water")))
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val pages = readJsonPages(path)
        val header = pages.first().jsonObject
        fun rewrite(mode: String?, truncated: Boolean = false) {
            SystemFileSystem.sink(path).buffered().use { output ->
                val writer = BackupWriter(output, "")
                writer.page(JsonObject(if (mode == null) header - "wateringMode" else
                    header + ("wateringMode" to JsonPrimitive(mode))))
                if (!truncated) pages.drop(1).forEach { writer.page(it) }
            }
        }
        rewrite("invalid")
        assertEquals("backupInvalid", target.backup(true).error)
        assertEquals("water", target.mode())
        rewrite("fertilizer", truncated = true)
        assertNotNull(target.backup(true).error)
        assertEquals("water", target.mode())
        target.verifyEmpty()
        rewrite(null)
        assertNull(target.backup(true).error)
        assertEquals("alternate", target.mode())
    }

    @Test fun invalidCustomStagePositionOrMissingDestinationRollsBackRestore() {
        plantWithCustomStages()
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val pages = readJsonPages(path)
        fun reject(page: Int, key: String, value: JsonPrimitive) {
            val rows = pages[page].jsonArray
            val row = rows.last().jsonObject
            assertTrue(key in row)
            val invalid = JsonObject(row + (key to value))
            SystemFileSystem.sink(path).buffered().use { output ->
                val writer = BackupWriter(output, "")
                pages.forEachIndexed { index, original ->
                    writer.page(if (index == page) JsonArray(rows.dropLast(1) + invalid) else original)
                }
            }
            assertEquals("backupInvalid", target.backup(true).error)
            target.verifyEmpty()
        }
        val rules = pages.indexOfFirst { it is JsonArray && "icon" in it.last().jsonObject }
        reject(rules, "icon", JsonPrimitive("unknown"))
        reject(rules, "watering", JsonPrimitive(2))
        reject(rules, "waterMl", JsonPrimitive(-1))
        reject(1, "position", JsonPrimitive(MAX_STAGES))
        reject(pages.lastIndex, "target", JsonPrimitive(LOCAL_STAGE_PREFIX + idForRecord()))
    }

    @Test fun stagePathsAndHistoricalActionNamesRoundTripIndependently() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        source.run(RecordStage(plant.id, "growth"))
        val entry = source.run(RecordStage(plant.id, "flowering")).single()
        source.open().use { ProfileDatabase(it).stagePathsQueries.labelEntry("First blooms", entry.id) }
        source.run(Workspace("newStagePath", "growth", save = true, values = mapOf(
            "requiresHarvestWeight" to "true",
            "name" to "Éclosion", "target" to "flowering", "order" to "7",
        )))
        fun paths(profile: Profile) = profile.open().use {
            ProfileDatabase(it).stagePathsQueries.paths("growth", "éclosion", 20, 0).executeAsOne()
        }
        val export = source.backup(false)
        assertNull(export.error)
        assertEquals(1L, export.data.single().stagePaths)
        assertEquals(export, target.backup(true))
        assertEquals(paths(source), paths(target))
        val history = target.run(Stages(plant.id))
        assertEquals(source.run(Stages(plant.id)), history)
        assertEquals("First blooms", (history.first() as Stage).actionName)
    }

    @Test fun harvestWeightBackupKeepsPrecisionAndRejectsTamperedWeights() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        source.run(RecordStage(plant.id, "curing"))
        source.run(RecordStage(plant.id, "maturation", harvestWeightGrams = "10,05"))
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val original = Files.readAllBytes(file.toPath())
        val pages = readJsonPages(path)
        SystemFileSystem.sink(path).buffered().use { output ->
            val writer = BackupWriter(output, "")
            for (page in pages) {
                val text = page.toString()
                writer.page(Json.parseToJsonElement(text.replace("10.05", "10.055")))
            }
        }
        assertEquals("backupInvalid", target.backup(true).error)
        target.verifyEmpty()
        Files.write(file.toPath(), original)
        assertNull(target.backup(true).error)
        assertEquals("10.05", (target.run(Stages(plant.id)).first() as Stage).harvestWeightGrams)
    }

    @Test fun restoreRejectsStagePathsPointingToTheirOwnStage() {
        source.site()
        source.run(Workspace("newStagePath", "growth", save = true, values = mapOf(
            "requiresHarvestWeight" to "false",
            "name" to "Start flowering", "target" to "flowering", "order" to "1",
        )))
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val pages = readJsonPages(path)
        val rule = pages.last().jsonArray.single().jsonObject
        SystemFileSystem.sink(path).buffered().use { output ->
            val writer = BackupWriter(output, "")
            pages.dropLast(1).forEach { writer.page(it) }
            writer.page(listOf(JsonObject(rule + ("target" to rule.getValue("source")))))
        }
        assertEquals("backupInvalid", target.backup(true).error)
        target.verifyEmpty()
    }

    @Test fun stockBackupPreservesLocalSplitsHistoryAndUnassignedUnits() {
        val item = source.run(CreateItem("Wire", "m", 2)).single().id
        val shelf = idForRecord()
        source.open().use { ProfileDatabase(it).workspaceQueries.insertPreset(shelf, "places", "Shelf", "shelf", "") }
        source.run(MoveStock(item, 850))
        source.run(Workspace("stockMove", item, save = true, values = mapOf(
            "source" to UNASSIGNED_STOCK, "target" to shelf, "quantity" to "3.25",
        )))
        assertEquals(1L, source.backup(false).data.single().relocations)
        assertEquals(1L, target.backup(true).data.single().allocations)
        target.open().use {
            val db = ProfileDatabase(it)
            assertEquals(325L, db.stockPlacesQueries.held(item, shelf).executeAsOne())
            assertEquals(525L, StockPlaces(db, item, 850).available(null))
            assertEquals("Shelf", db.stockPlacesQueries.history(item, 20, 0).executeAsOne().target)
        }
        assertEquals(1, target.run(Movements(item)).size)
    }

    @Test fun onlyLegacyBackupsTreatTheDefaultLocationAsTheFullBalance() {
        val item = source.run(CreateItem("Wire", "m", 2)).single().id
        source.run(MoveStock(item, 850))
        val shelf = idForRecord()
        source.open().use {
            val settings = ProfileDatabase(it).workspaceQueries
            settings.insertPreset(shelf, "places", "Shelf", "shelf", "")
            settings.saveItem(item, "stockGeneral", shelf, 0)
        }
        assertNull(source.backup(false).error)
        assertNull(target.backup(true).error)
        target.open().use { assertEquals(0L, ProfileDatabase(it).stockPlacesQueries.allocated(item).executeAsOne()) }

        val path = Path(file.path)
        val pages = readJsonPages(path)
        SystemFileSystem.sink(path).buffered().use { output ->
            val writer = BackupWriter(output, "")
            writer.page(JsonObject(pages.first().jsonObject - "splitStock"))
            pages.drop(1).forEach { writer.page(it) }
        }
        val legacy = Profile("Legacy")
        assertNull(legacy.backup(true).error)
        legacy.open().use { assertEquals(850L, ProfileDatabase(it).stockPlacesQueries.held(item, shelf).executeAsOne()) }
    }

    @Test fun backupRejectsOverallocatedStock() {
        val item = source.run(CreateItem("Wire", "m", 2)).single().id
        val shelf = idForRecord()
        source.open().use {
            val db = ProfileDatabase(it)
            db.workspaceQueries.insertPreset(shelf, "places", "Shelf", "shelf", "")
            db.stockPlacesQueries.put(item, shelf, 1)
        }
        assertEquals("backupInvalid", source.backup(false).error)
        assertFalse(file.exists())
    }

    private fun readJsonPages(path: Path) = SystemFileSystem.source(path).buffered().use { input ->
        val reader = BackupReader(input, "")
        buildList { while (!input.exhausted()) add(reader.page<JsonElement>()) }
    }

    @Test
    fun automaticBackupsRequireEncryptionRotateAndRemainExportableWhenStopped() {
        val site = source.site()
        val password = "local test password"
        val day = 86_400_000L
        fun call(op: String, at: Int, key: String = "") = BackupRequest("schedule$op", key)
            .schedule(source.root, Path(file.path), source::open, { false }, at * day)
        assertEquals(0, call("Status", 1).data.single().days)
        assertEquals("transferPasswordLength", call("Daily", 1).error)
        assertEquals("transferPasswordLength", call("Weekly", 1, "short").error)
        assertEquals(7, call("Weekly", 1, password).data.single().days)
        assertEquals("deviceConflict", call("Daily", 2, password).error)
        assertFalse(call("Tick", 7).data.single().due)
        assertTrue(call("Status", 8).data.single().due)
        assertEquals("transferPasswordLength", call("Tick", 8).error)
        assertEquals(listOf(day * 8, day), call("Tick", 8, password).data.single().archives)
        assertEquals(2, call("Tick", 8, password).data.single().archives.size)
        assertEquals(0, call("Off", 9).data.single().days)
        assertEquals(2, call("Tick", 23, password).data.single().archives.size)
        call("Daily", 23, password)
        val dates = call("Tick", 24, password).data.single().archives
        assertEquals(listOf(day * 24, day * 23, day * 8), dates)
        assertEquals(dates, call("Off", 24).data.single().archives)
        val folder = source.folder.resolve("automatic-backups")
        assertFalse(Files.readString(folder.resolve("index.json")).contains(password))
        assertEquals(3, folder.toFile().listFiles()!!.count { it.extension == "cana" })
        assertEquals("notFound", call("Copy:$day", 24).error)
        assertNotNull(call("Copy:../file", 24).error)
        assertNull(call("Copy:" + dates.last(), 24).error)
        assertEquals("backupFileExists", call("Copy:" + dates.last(), 24).error)
        assertEquals("backupNeedsPassword", target.backup(true).error)
        assertNull(target.backup(true, password).error)
        assertEquals(site, localSites(SiteRequest.ListPage(), { false }, { target.root }, target::open).data.single())
        assertFalse(Files.exists(target.folder.resolve("automatic-backups")))
    }

    @Test
    fun cancelledScheduledExportKeepsPreviousArchiveAndMalformedIndexFailsClosed() {
        source.site()
        val key = "temporary test password"
        val output = Path(file.path)
        val enabled = BackupRequest("scheduleDaily", key).schedule(source.root, output, source::open, { false }, 1)
        assertNull(enabled.error)
        var calls = 0
        val attempt = BackupRequest("scheduleTick", key).schedule(source.root, output, source::open, { ++calls > 4 }, 86_400_001)
        assertEquals("cancelled", attempt.error)
        val folder = source.folder.resolve("automatic-backups")
        assertEquals(listOf("1.cana"), folder.toFile().listFiles()!!.filter { it.extension == "cana" }.map { it.name })
        val index = folder.resolve("index.json")
        Files.writeString(index, """{"days":1,"archives":[1],"pending":500}""")
        Files.writeString(folder.resolve("500.cana"), "incomplete")
        val recovered = BackupRequest("scheduleStatus").schedule(source.root, output, source::open, { false })
        assertEquals(listOf(1L), recovered.data.single().archives)
        assertFalse(Files.exists(folder.resolve("500.cana")))
        val stopped = BackupRequest("scheduleOff").schedule(source.root, output, source::open, { true })
        assertEquals(0, stopped.data.single().days)
        assertFalse(BackupRequest("scheduleStatus").schedule(source.root, output, source::open, { false }).data.single().due)
        Files.writeString(index, """{"days":1,"archives":[-2]}""")
        assertEquals("storageUnavailable", BackupRequest("scheduleTick", key).schedule(
            source.root, output, { error("must not access data") }, { false }, 86_400_001,
        ).error)
    }

    private val work = createTempDirectory()
    private val file = work.resolve("sauvegarde.cana").toFile()
    private val source = Profile("Source")
    private val target = Profile("Destination")
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )

    @AfterTest fun cleanup() { work.toFile().deleteRecursively() }

    private inner class Profile(name: String) {
        val folder = Files.createDirectory(work.resolve(name))
        val root = Path(folder.toString())

        fun open() = JdbcSqliteDriver("jdbc:sqlite:$root/profile.sqlite",
            Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)

        fun site() = localSites(SiteRequest.Create("Jardin été"), { false }, { root }, ::open).data.single()
        fun execute(request: RecordRequest, attachment: ByteArray? = null) =
            localCall({ false }, ::open) { db, check -> RecordStore(db, root, check).execute(request, attachment) }
                .also { assertNull(it.error) }

        fun run(request: RecordRequest, attachment: ByteArray? = null) = execute(request, attachment).data

        fun backup(restore: Boolean, password: String = "", cancel: () -> Boolean = { false }) =
            BackupRequest(if (restore) "restore" else "export", password)
                .execute(root, Path(file.path), ::open, cancel)

        fun verifyEmpty() {
            open().use { driver ->
                val db = ProfileDatabase(driver)
                assertEquals(0L, db.backupQueries.totals(::BackupTotals).executeAsOne().count())
                assertTrue(db.recordsQueries.pending().executeAsList().isEmpty())
            }
            assertTrue(folder.resolve("media").toFile().list().isNullOrEmpty())
        }
    }

    @Test
    fun careTypeBackupRestoresAliasesAndRejectsBrokenReferences() {
        for (name in listOf("Check", "Review")) {
            source.run(Workspace("newCareType", save = true, values = mapOf("name" to name)))
        }
        val (a, b) = source.execute(Workspace("careTypes")).panel!!.rows.filter { it.screen == "careType" }.map { it.id }
        source.run(Workspace("retireCareType", "$a:$b", save = true))
        val export = source.backup(false)
        assertNull(export.error)
        assertEquals(export, target.backup(true))
        val panel = target.execute(Workspace("careType", b)).panel!!
        assertEquals("Check", panel.rows.single { it.label == "careTypeAliases" }.detail)
        Files.delete(file.toPath())
        target.open().use { ProfileDatabase(it).careTypesQueries.redirectAliases(a, b) }
        assertEquals("backupInvalid", target.backup(false).error)
        assertFalse(file.exists())
    }

    @Test
    fun workspaceRoundTripKeepsStockLineageAndHistoricalMeasurements() {
        val site = source.site()
        val mother = source.run(CreatePlant(site.id, "Rose", "Florence")).single() as Plant
        source.run(RecordStage(mother.id, "growth"))
        val child = source.run(CreatePlant(site.id, "Rose", "Cutting")).single() as Plant
        source.run(RecordStage(child.id, "cutting"))
        val item = source.run(CreateItem("Seeds", "unit", 0)).single()
        source.run(MoveStock(item.id, 4))
        val debit = source.run(MoveStock(item.id, -1)).single()
        val asset = idForRecord()
        val channel = idForRecord()
        val location = idForRecord()
        source.open().use { driver ->
            val q = ProfileDatabase(driver).workspaceQueries
            q.transaction {
                q.insertPreset(location, "places", "Étage", "étage", "")
                q.insertPreset(idForRecord(), "templates", "Inspect", "inspect", "Check {plant}")
                q.saveItem(item.id, "stockSeed", location, 2)
                q.linkStock(mother.strainId, item.id)
                q.originSave(mother.id, null, debit.id, 1)
                q.originSave(child.id, mother.id, null, 0)
                q.ruleSave("cutting", 14, "growth", "Inspect", null, null, null, null, null)
                val db = ProfileDatabase(driver)
                val room = idForRecord()
                val zone = idForRecord()
                db.dashboardQueries.insertRoom(room, site.id, "Room", "room")
                db.dashboardQueries.insertZone(zone, room, "Zone", "zone")
                db.stagePlanQueries.insertDestination(site.id, "growth", room, zone)
                db.stagePlanQueries.insertOverride(mother.strainId, "growth", 15, "Visit", null)
                q.insertAsset(asset, site.id, child.id, "Light", "light", 1)
                q.setWindow(asset, 1230, 360)
                val probe = idForRecord()
                q.insertAsset(probe, site.id, null, "Room sensor", "sensor", 1)
                q.assignPlace(probe, room, zone)
                q.insertChannel(channel, asset, "Probe", "temperature", "°C", -2.0, null, 1, 2)
                db.placeChannelsQueries.setPosition("plant:" + child.id, channel, 0)
                val roomChannel = idForRecord()
                q.insertChannel(roomChannel, probe, "Room", "temperature", "°C", null, null, 1, null)
                db.placeChannelsQueries.setPosition("zone:$zone", roomChannel, 1)
                for (n in 1L..66L) {
                    // The probe belonged to another plant when the earlier samples were recorded.
                    val plant = if (n < 65) mother.id else child.id
                    val reading = idForRecord()
                    q.recordReading(reading, channel, plant, n, n, n * 0.25, "manual", "good")
                    if (n == 66L) q.acknowledge(reading, 70)
                }
            }
        }
        fun snapshot(profile: Profile) = profile.open().use { driver ->
            with(ProfileDatabase(driver).backupQueries) {
                listOf(presets("", 100).executeAsList(), itemSettings("", 100).executeAsList(),
                    seedStocks("", 100).executeAsList(), origins("", 100).executeAsList(),
                    rules("", 100).executeAsList(), assets("", 100).executeAsList(),
                    destinations(0, 100).executeAsList(), strainRules(0, 100).executeAsList(),
                    assetPlaces("", 100).executeAsList(), acknowledgments("", 100).executeAsList(),
                    channels("", 100).executeAsList(), readings("", 100).executeAsList(), windows("", 100).executeAsList())
            }
        }
        val export = source.backup(false)
        assertNull(export.error)
        assertEquals(66L, export.data.single().readings)
        assertEquals(1L, export.data.single().windows)
        assertEquals(export, target.backup(true))
        assertEquals(snapshot(source), snapshot(target))
        target.open().use { driver ->
            val rows = ProfileDatabase(driver).backupQueries.channels("", 100).executeAsList()
            assertEquals(0L, rows.single { it.scope == "plant:" + child.id }.position)
            assertEquals(1L, rows.single { it.scope?.startsWith("zone:") == true }.position)
        }
        assertEquals(source.run(Movements(item.id)), target.run(Movements(item.id)))
    }

    @Test
    fun restoredSuggestionsRespectTheCurrentTimeAndAcknowledgments() {
        val site = source.site()
        val plant = source.run(CreatePlant(site.id, "Rose")).single()
        val now = System.currentTimeMillis()
        val pending = idForRecord()
        source.open().use { driver ->
            val q = ProfileDatabase(driver).workspaceQueries
            val asset = idForRecord()
            q.insertAsset(asset, site.id, plant.id, "Meter", "sensor", 1)
            for ((index, key) in listOf(pending, idForRecord()).withIndex()) {
                q.insertChannel(key, asset, "Cell $index", "battery", "%", 20.0, null, 1, null)
                val reading = idForRecord()
                val measured = now - 1000 + index
                q.recordReading(reading, key, plant.id, measured, measured, 12.0, "manual", "good")
                if (key != pending) q.acknowledge(reading, now)
            }
        }
        val export = source.backup(false, "temporary local checks")
        assertNull(export.error)
        assertEquals(export, target.backup(true, "temporary local checks"))
        val restored = target.run(GetPlant(plant.id)).single() as Plant
        assertEquals(pending, restored.readingSuggestion?.channelId)
        target.open().use { driver ->
            val browser = PlantBrowser(ProfileDatabase(driver)) {}
            val later = browser.detail(plant.id, now + READING_FRESHNESS_MS).data.single() as Plant
            assertNull(later.readingSuggestion)
        }
    }

    @Test
    fun backupRequiresWholeSeedDebitsAndCompatibleParentsEvenAfterStockIsUnlinked() {
        val site = source.site()
        val plant = source.run(CreatePlant(site.id, "Rose")).single()
        val other = source.run(CreatePlant(site.id, "Iris")).single()
        val item = source.run(CreateItem("Seeds", "unit", 0)).single()
        val receipt = source.run(MoveStock(item.id, 4)).single()
        val debit = source.run(MoveStock(item.id, -1)).single()
        source.open().use { driver ->
            val q = ProfileDatabase(driver).workspaceQueries
            q.originSave(plant.id, other.id, null, 0)
            assertEquals("backupInvalid", source.backup(false).error)
            q.originSave(plant.id, null, receipt.id, 0)
            assertEquals("backupInvalid", source.backup(false).error)
            q.originSave(plant.id, null, debit.id, 1)
            assertEquals("backupInvalid", source.backup(false).error)
            q.originSave(plant.id, null, debit.id, 0)
            q.saveItem(item.id, "stockGeneral", null, 0)
        }
        // Historical seed withdrawals survive a later change in stock classification.
        assertNull(source.backup(false).error)
        assertNull(target.backup(true).error)
    }

    @Test
    fun restoresChannelAlertPoliciesAndRejectsBrokenRulesAtomically() {
        val site = source.site()
        val device = idForRecord()
        val first = idForRecord()
        val second = idForRecord()
        source.open().use { driver ->
            val db = ProfileDatabase(driver)
            val q = db.workspaceQueries
            q.insertAsset(device, site.id, null, "Meter", "sensor", 1)
            q.insertChannel(first, device, "Battery", "battery", "%", 20.0, null, 1, null)
            q.insertChannel(second, device, "Power", "power", "W", null, 60.0, 1, null)
            db.channelAlertsQueries.setPolicy(first, 1, "critical", 525_600, 1000)
            db.channelAlertsQueries.setPolicy(second, 0, "info", null, 2000)
        }
        fun Profile.policies() = open().use { ProfileDatabase(it).backupQueries.alertPolicies("", 10).executeAsList() }
        val rules = source.policies()
        val exported = source.backup(false)
        assertNull(exported.error)
        assertEquals(2L, exported.data.single().alertPolicies)
        val path = Path(file.path)
        val pages = readJsonPages(path)
        val policies = pages.last().jsonArray
        fun restore(last: JsonElement): String? {
            SystemFileSystem.sink(path).buffered().use { output ->
                val writer = BackupWriter(output, "")
                pages.dropLast(1).forEach { writer.page(it) }
                writer.page(JsonArray(listOf(policies.first(), last)))
            }
            return target.backup(true).error
        }
        val last = policies.last().jsonObject
        for ((key, value) in listOf(
            "enabled" to JsonPrimitive(2), "severity" to JsonPrimitive("other"),
            "missingMinutes" to JsonPrimitive(525_601), "startedAt" to JsonPrimitive(0),
            "channel" to JsonPrimitive("ffffffff-ffff-ffff-ffff-ffffffffffff"),
        )) {
            assertEquals("backupInvalid", restore(JsonObject(last + (key to value))), key)
            target.verifyEmpty()
        }
        assertEquals("backupInvalid", restore(policies.first()))
        target.verifyEmpty()
        assertNull(restore(last))
        assertEquals(rules, target.policies())
    }

    @Test
    fun restoreRejectsInvalidOrCrossSiteReadingsWithoutLeavingPartialRecords() {
        val site = source.site()
        val second = localSites(SiteRequest.Create("Other"), { false }, { source.root }, source::open).data.single()
        val plant = source.run(CreatePlant(second.id, "Rose")).single()
        val asset = idForRecord()
        val channel = idForRecord()
        source.open().use { driver ->
            val q = ProfileDatabase(driver).workspaceQueries
            q.insertAsset(asset, site.id, null, "Meter", "sensor", 1)
            q.insertChannel(channel, asset, "Battery", "battery", "%", 20.0, null, 1, null)
            q.recordReading(idForRecord(), channel, null, 1, 1, 82.0, "manual", "good")
        }
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val pages = readJsonPages(path)
        val reading = pages.last().jsonArray.single().jsonObject
        for ((key, value) in listOf("quality" to "unknown", "plant" to plant.id)) {
            SystemFileSystem.sink(path).buffered().use { output ->
                val writer = BackupWriter(output, "")
                pages.dropLast(1).forEach { writer.page(it) }
                writer.page(listOf(JsonObject(reading + (key to JsonPrimitive(value)))))
            }
            assertEquals("backupInvalid", target.backup(true).error)
            target.verifyEmpty()
        }
    }

    @Test fun strainChangesAreSharedByLinkedPlantsAndSurviveBackup() {
        val site = source.site()
        val traits = StrainTraits("hybrid", "regular", isTriploid = true, theoreticalYield = "80,5", aroma = "Lemon")
        val item = source.run(SaveStrain("Été", traits)).single() as Strain
        val plant = source.run(CreatePlant(site.id, "été")).single() as Plant
        assertEquals(item.id, plant.strainId)
        assertEquals("80.5", plant.traits.theoreticalYield)
        assertFalse(plant.traits.isF1)
        val edited = source.run(SaveStrain("July", item.traits.copy(isF1 = true), item.id, item.version)).single() as Strain
        assertEquals(2L, edited.version)
        assertEquals(edited, source.run(Strains(search = "JUL")).single())
        val batch = BatchStrains(mapOf(item.id to edited.version), StrainTraitChanges(seedType = "", cbd = "7%"))
        source.run(batch)
        assertNull(source.backup(false).error)
        assertNull(target.backup(true).error)
        val updated = edited.copy(version = 3, traits = edited.traits.copy(seedType = null, cbd = "7%"))
        assertEquals(updated, target.run(GetStrain(item.id)).single())
        val linked = target.run(GetPlant(plant.id)).single() as Plant
        assertEquals("July", linked.strain)
        assertTrue(linked.traits.isTriploid && linked.traits.isF1)
    }

    @Test
    fun encryptedRestoreKeepsLocationGalleriesSeparateAfterRenaming() {
        val site = source.site()
        val plant = source.run(CreatePlant(site.id, "Rose", "June", "North", "Bench")).single() as Plant
        val room = source.open().use { ProfileDatabase(it).dashboardQueries.findRoom(site.id, "north").executeAsOne() }
        val zone = source.open().use { ProfileDatabase(it).dashboardQueries.findZone(room, "bench").executeAsOne() }
        val photo = source.run(AddPhoto("View.png", locationType = "site", locationId = site.id), png).single()
        source.run(AttachPhoto(documentId = photo.id, locationType = "room", locationId = room))
        val detail = source.run(AddPhoto("Detail.png", locationType = "zone", locationId = zone), png).single()
        source.run(Workspace("editZone", zone, save = true, values = mapOf("name" to "Bay")))
        val backup = source.backup(false, "temporary local gallery")
        val totals = backup.data.single()
        assertEquals(3L, totals.locationPhotos)
        assertEquals(2L, totals.documents)
        assertEquals(backup, target.backup(true, "temporary local gallery"))
        fun restored(kind: String, id: String) =
            target.run(Documents(photosOnly = true, locationType = kind, locationId = id)).single().id
        assertEquals(photo.id, restored("site", site.id))
        assertEquals(photo.id, restored("room", room))
        assertEquals(detail.id, restored("zone", zone))
        assertEquals(detail.id, target.run(PhotoLibrary(search = "bay")).single().id)
        assertTrue(target.run(PhotoLibrary(search = "bench")).isEmpty())
        assertTrue(target.run(Documents(plantId = plant.id)).isEmpty())
        assertTrue(target.run(Documents(strainId = plant.strainId)).isEmpty())
    }

    @Test fun locationsAreScopedAndPlacementHistorySurvivesRestore() {
        val site = source.site()
        val plant = source.run(CreatePlant(site.id, "Rose", null, "North", "Tray")).single() as Plant
        val updated = source.run(UpdatePlant(plant.id, "Ada", "South", "Tray")).single() as Plant
        assertEquals("South", updated.room)
        assertEquals("Ada", updated.name)
        assertEquals("Tray", updated.zone)
        source.run(UpdatePlant(plant.id, "Ada", "south", "tray"))
        val totals = source.backup(false).data.single()
        assertEquals(2L, totals.rooms)
        assertEquals(2L, totals.zones)
        assertEquals(2L, totals.placements)
        assertEquals(totals, target.backup(true).data.single())
        assertEquals(updated, target.run(GetPlant(plant.id)).single())
        val cleared = target.run(UpdatePlant(plant.id, "Ada")).single() as Plant
        assertNull(cleared.room)
        assertNull(cleared.zone)
    }

    @Test
    fun restoringCarePreservesTheDebitAndItsRetryIdentity() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        source.run(RecordStage(plant.id, "growth"))
        val item = source.run(CreateItem("Supply", "ml", 1)).single()
        source.run(MoveStock(item.id, 100))
        val care = LocalCare(Uuid.random().toString(), "maintenance", "Maintenance", "Inspection", item.id, "1.5")
        val pdf = "%PDF-1.6".encodeToByteArray()
        val files = listOf(EntryFile("photo.png", png.size), EntryFile("specs.pdf", pdf.size))
        val request = AddEntry(plant.id, "", care = care, files = files)
        val original = source.run(request, png + pdf).single()
        assertEquals(source.backup(false), target.backup(true))
        assertEquals(original, target.run(request, png + pdf).single())
        val linked = target.execute(Workspace("entryReview", original.id)).panel!!.rows.filter { it.screen == "entryFile" }
        assertEquals(setOf("photo.png", "specs.pdf"), linked.map { it.name }.toSet())
        assertEquals(85L, (target.run(GetItem(item.id)).single() as StockItem).balance)
        assertEquals(2, target.run(Movements(item.id)).size)
    }

    @Test
    fun restoredDosesAndManualTotalsKeepSeparateMovements() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        source.run(RecordStage(plant.id, "growth"))
        val a = source.run(CreateItem("First", "g", 3)).single()
        val b = source.run(CreateItem("Second", "ml", 6)).single()
        source.run(MoveStock(a.id, 2000))
        source.run(MoveStock(b.id, 1))
        val care = LocalCare(Uuid.random().toString(), "wateringWithFertilizer", "Water", "0.001",
            supplies = listOf(LocalSupply(a.id, "1.25"), LocalSupply(b.id, "0.001", perLiter = true)))
        val request = AddEntry(plant.id, "", care = care)
        val original = source.run(request).single()
        assertEquals(source.backup(false), target.backup(true))
        assertEquals(original, target.run(request).single())
        assertEquals("wateringNextPlain", target.execute(Entries(plant.id)).wateringHint)
        assertEquals(750L, (target.run(GetItem(a.id)).single() as StockItem).balance)
        assertEquals(0L, (target.run(GetItem(b.id)).single() as StockItem).balance)
        assertEquals(2, target.run(Movements(b.id)).size)
    }

    @Test
    fun restoreRejectsAnUnmatchedSecondDebitWithoutImportingTheFirst() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        source.run(RecordStage(plant.id, "growth"))
        val items = listOf("A", "B").map { name ->
            val item = source.run(CreateItem(name, "ml", 1)).single()
            source.run(MoveStock(item.id, 100))
            LocalSupply(item.id, "1", perLiter = true)
        }
        val care = LocalCare(Uuid.random().toString(), "wateringWithFertilizer", "Water", "2", supplies = items)
        val entry = source.run(AddEntry(plant.id, "", care = care), png).single() as JournalEntry
        val changed = checkNotNull(entry.care).copy(supplies = listOf(items.first(), items.last().copy(quantity = "2")))
        source.open().use {
            it.execute(null, "UPDATE journal_entry SET local_care = ? WHERE id = ?", 2) {
                bindString(0, kotlinx.serialization.json.Json.encodeToString(changed))
                bindString(1, entry.id)
            }
        }
        assertNull(source.backup(false).error)
        assertEquals("backupInvalid", target.backup(true).error)
        target.verifyEmpty()
    }

    @Test
    fun restoredStageKeepsItsPendingDeadlineUntilTheNextChange() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        val due = plant.createdAt + 86_400_000
        val row = source.run(RecordStage(plant.id, "growth", dueAt = due, reminderLabel = "Check")).single()
        assertEquals(source.backup(false), target.backup(true))
        assertEquals(row, target.run(Stages(plant.id)).first())
        val restored = target.run(Agenda()).single() as ScheduledReminder
        assertEquals(row.id, restored.id)
        assertEquals("growth", restored.reminderStage)
        assertEquals("growth", (target.run(GetPlant(plant.id)).single() as Plant).nextReminderStage)
        target.run(RecordStage(plant.id, "archived"))
        assertTrue(target.run(Agenda()).isEmpty())
    }

    @Test
    fun localEntryCorrectionsAndFileLinksSurviveAnEncryptedBackup() {
        val plant = source.run(CreatePlant(source.site().id, "Rose")).single()
        val entry = source.run(AddEntry(plant.id, "First"), png).single()
        val file = source.run(AddDocument("Plan.pdf"), "%PDF-123".toByteArray()).single()
        fun Profile.rows(screen: String) = execute(Workspace(screen, entry.id)).panel!!.rows
        val document = source.rows("entryLibrary").single()
        assertTrue(document.id.endsWith(file.id))
        source.run(Workspace(document.screen, document.id, save = true, values = mapOf("confirm" to "true")))
        assertTrue(source.rows("entryLibrary").isEmpty())
        for (text in listOf("Second", "Third")) {
            val edit = source.rows("entryReview").single { it.screen == "entryCorrect" }
            source.run(Workspace(edit.screen, edit.id, save = true, values = mapOf("note" to text, "reason" to "Fix $text")))
        }
        val result = source.backup(false, "long test password")
        assertEquals(2L, result.data.single().corrections)
        assertEquals(result, target.backup(true, "long test password"))
        val restored = target.run(Entries(plant.id)).single() as JournalEntry
        assertEquals("Third", restored.note)
        assertTrue(restored.corrected)
        assertEquals(2L, restored.attachmentCount)
        assertNotNull(restored.photoPath)
        val edits = target.rows("entryRevisions")
        assertEquals(listOf("First", "Fix Third", "Fix Second"), edits.map { it.detail })
        assertEquals(listOf("Third", "Second"), edits.drop(1).map { it.name })
        val attached = target.rows("entryReview").single { it.name == "Plan.pdf" }
        assertEquals("entryFile", attached.screen)
        assertEquals(file.id, attached.id)
        assertTrue(target.rows("entryLibrary").isEmpty())
    }

    @Test
    fun restoresPortableRecordsWithoutPairingOrCaches() {
        val site = source.site()
        val plant = source.run(CreatePlant(site.id, "Rose", "Florence")).single() as Plant
        source.run(RecordStage(plant.id, "new"))
        val photo = source.run(AddEntry(plant.id, "journal privé"), png).single() as JournalEntry
        val pdf = "%PDF-123".toByteArray()
        source.run(AddDocument("Plan.pdf"), pdf)
        val gallery = source.run(AddPhoto("gallery.png", plant.id), png).single()
        source.run(AttachPhoto(documentId = gallery.id, strainId = plant.strainId))
        val cover = source.run(AddPhoto("cover.png", strainId = plant.strainId), png).single()
        val reminder = source.run(AddReminder(plant.id, "Completed", 1)).single()
        source.run(CompleteReminder(reminder.id))
        val pending = source.run(AddReminder(plant.id, "Draft", 2)).single()
        source.run(UpdateReminder(pending.id, "Next", 3))
        val item = source.run(CreateItem("Eau", "ml", 2)).single()
        source.run(MoveStock(item.id, 350))
        source.run(MoveStock(item.id, -50))
        val secret = "EXCLUDED-" + Uuid.random()
        Files.writeString(source.folder.resolve("desktop.env"), secret)
        Files.writeString(source.folder.resolve("open-server"), secret)
        source.open().use { driver ->
            val db = ProfileDatabase(driver)
            db.sharingQueries.invite("secret-id", site.id, secret, Long.MAX_VALUE, 1L)
            db.sharingQueries.insertNote(Uuid.random().toString(), site.id, secret, Uuid.random().toString(),
                "Shared", "Shared note", 1)
            repeat(66) {
                db.siteQueries.insertSite(Uuid.random().toString(), "Site $it", "site $it", "2026-01-01T10:00:00Z")
            }
        }
        val export = source.backup(false)
        assertNull(export.error)
        assertEquals(67L, export.data.single().sites)
        assertEquals(4L, export.data.single().documents)
        assertEquals(2L, export.data.single().strainPhotos)
        val raw = file.readBytes().decodeToString()
        assertFalse(raw.contains(secret))
        assertFalse(raw.contains(work.toString()))
        assertEquals(export, target.backup(true))
        assertEquals(source.run(Plants(site.id)), target.run(Plants(site.id)))
        assertEquals(source.run(Stages(plant.id)), target.run(Stages(plant.id)))
        assertEquals(source.run(Reminders(plant.id)), target.run(Reminders(plant.id)))
        assertEquals(pending.id, target.run(Agenda(3, 4)).single().id)
        assertEquals(source.run(Movements(item.id)), target.run(Movements(item.id)))
        assertEquals(300L, (target.run(GetItem(item.id)).single() as StockItem).balance)
        val restored = target.run(Entries(plant.id)).single() as JournalEntry
        assertEquals(photo.id, restored.id)
        assertEquals(gallery.id, target.run(PhotoLibrary(search = "gallery")).single().id)
        val strainPhotos = target.run(Documents(strainId = plant.strainId))
        assertEquals(setOf(gallery.id, cover.id), strainPhotos.map { it.id }.toSet())
        assertEquals(3, target.run(Documents(plantId = plant.id)).size)
        assertTrue(target.run(PhotoLibrary(plantId = plant.id)).isEmpty())
        assertContentEquals(png, java.io.File(restored.photoPath!!).readBytes())
        val plan = target.run(Documents()).filterIsInstance<Document>().first { it.name == "Plan.pdf" }
        assertContentEquals(pdf, Files.readAllBytes(target.folder.resolve("media").resolve(plan.id)))
        target.open().use { driver ->
            val db = ProfileDatabase(driver)
            assertEquals("Shared note", db.sharingQueries.recent(site.id).executeAsOne().body)
            assertNull(db.sharingQueries.pending(site.id, secret, 0).executeAsOneOrNull())
        }
        assertFalse(Files.exists(target.folder.resolve("open-server")))
        assertEquals("backupNotEmpty", target.backup(true).error)
        assertEquals("backupFileExists", source.backup(false).error)
        assertEquals(300L, (target.run(GetItem(item.id)).single() as StockItem).balance)
    }

    @Test
    fun keepsInsertionOrderForIdenticalTimestampsAcrossBackupPages() {
        val site = source.site()
        val plant = source.run(CreatePlant(site.id, "Rose", "Florence")).single() as Plant
        val stock = source.run(CreateItem("Soil", "kg", 0)).single() as StockItem
        source.open().use { driver ->
            val rows = ProfileDatabase(driver).recordsQueries
            rows.transaction {
                for (n in 66 downTo 1) {
                    val suffix = n.toString().padStart(12, '0')
                    val id = "00000000-0000-4000-8000-$suffix"
                    rows.insertStage(id, plant.id, "stage $n", plant.createdAt, plant.createdAt)
                    rows.insertMovement(id, stock.id, 1, stock.createdAt)
                    val entry = "00000001-0000-4000-8000-$suffix"
                    rows.insertEntry(entry, plant.id, "Note $n", null, plant.createdAt, plant.createdAt, null)
                }
                rows.setBalance(66, stock.id)
            }
        }
        val export = source.backup(false)
        assertNull(export.error)
        assertEquals(export, target.backup(true))
        assertEquals(source.run(Plants(site.id)), target.run(Plants(site.id)))
        assertEquals(source.run(Stages(plant.id)), target.run(Stages(plant.id)))
        assertEquals(source.run(Movements(stock.id)), target.run(Movements(stock.id)))
        fun uploadOrder(profile: Profile) = profile.open().use { driver ->
            ProfileDatabase(driver).recordsQueries.standaloneNotes(plant.id).executeAsList().map { it.note }
        }
        assertEquals(uploadOrder(source), uploadOrder(target))
    }

    private fun verifyBackup(password: String = "", cancelled: () -> Boolean = { false }) =
        BackupRequest("verify", password).execute(null, Path(file.path), {
            JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY,
                Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
        }, cancelled)

    @Test
    fun verificationUsesAnIsolatedProfileAndCanBeCancelledAfterReadingMedia() {
        val site = source.site()
        source.run(CreatePlant(site.id, "Rose"))
        source.run(AddDocument("photo.png"), png)
        val export = source.backup(false)
        assertNull(export.error)
        val original = file.readBytes()
        assertEquals("invalidRequest", BackupRequest("verify").execute(
            source.root, Path(file.path), { fail("Verification must not open the profile") }, { false },
        ).error)
        assertEquals("invalidRequest", BackupRequest("restore").execute(
            null, Path(file.path), { fail("Restore needs a destination") }, { false },
        ).error)
        var checks = 0
        assertEquals(export, verifyBackup { checks++; false })
        assertTrue(checks > 3)
        assertEquals("cancelled", verifyBackup { --checks == 0 }.error)
        assertEquals(export, verifyBackup())
        assertContentEquals(original, file.readBytes())
        assertTrue(target.folder.toFile().list().isNullOrEmpty())
        assertEquals(export, target.backup(true))
    }

    @Test
    fun passwordProtectsDataAndMediaAndRejectsTampering() {
        val site = source.site()
        source.run(AddDocument("private.png"), png)
        val password = "Café du matin 🔐"
        assertEquals("backupPasswordLength", source.backup(false, "short").error)
        assertFalse(file.exists())
        val export = source.backup(false, password)
        assertNull(export.error)
        val original = file.readBytes()
        assertFalse(original.decodeToString().contains(site.name))
        assertFalse(original.decodeToString().contains("private.png"))
        assertEquals("backupNeedsPassword", verifyBackup().error)
        assertEquals("backupInvalid", verifyBackup("incorrect secret").error)
        assertEquals(export, verifyBackup(password))
        assertEquals("backupNeedsPassword", target.backup(true).error)
        assertEquals("backupInvalid", target.backup(true, "incorrect secret").error)
        file.writeBytes(original.copyOf().apply { this[lastIndex] = (last().toInt() xor 1).toByte() })
        assertEquals("backupInvalid", target.backup(true, password).error)
        target.verifyEmpty()
        file.writeBytes(original)
        assertEquals(export, target.backup(true, password))
    }

    @Test
    fun corruptTruncatedUnsupportedOrCanceledImportsLeaveNoPartialFiles() {
        source.site()
        source.run(AddDocument("photo.png"), png)
        val export = source.backup(false)
        assertNull(export.error)
        val original = file.readBytes()
        file.writeBytes(original.copyOf().apply { this["CANA-BACKUP".length] = 9 })
        assertEquals("backupVersion", target.backup(true).error)
        val damaged = original.copyOf()
        val index = original.toString(Charsets.ISO_8859_1).indexOf("IHDR")
        assertTrue(index > 0)
        damaged[index] = (damaged[index].toInt() xor 1).toByte()
        for (invalid in listOf(original.copyOf(5), original.copyOf(original.size - 1), original + 1.toByte(), damaged)) {
            file.writeBytes(invalid)
            assertEquals("backupInvalid", verifyBackup().error)
            assertEquals("backupInvalid", target.backup(true).error)
            target.verifyEmpty()
        }
        file.writeBytes(original)
        assertEquals("cancelled", target.backup(true) {
            !target.folder.resolve("media").toFile().list().isNullOrEmpty()
        }.error)
        target.verifyEmpty()
        assertEquals(export, target.backup(true))
    }

    @Test
    fun restoreRejectsFolderCyclesAndMissingParentsWithoutLeavingOrphans() {
        val root = source.run(SaveFolder("One")).single() as Folder
        val child = source.run(SaveFolder("Two", root.id)).single() as Folder
        assertNull(source.backup(false).error)
        val path = Path(file.path)
        val manifest = SystemFileSystem.source(path).buffered().use { BackupReader(it, "").page<JsonElement>() }
        for (parent in listOf(child.id, idForRecord(), null)) {
            SystemFileSystem.sink(path).buffered().use { output ->
                val writer = BackupWriter(output, "")
                writer.page(manifest)
                // A valid tree must also restore when a child precedes its parent in the archive.
                writer.page(listOf(child, root.copy(parentId = parent)))
            }
            assertEquals(if (parent == null) null else "backupInvalid", verifyBackup().error)
            if (parent == null) {
                assertNull(target.backup(true).error)
                assertEquals(child, target.run(BrowseFolder(root.id)).single())
            } else {
                assertEquals("backupInvalid", target.backup(true).error)
                target.verifyEmpty()
            }
        }
    }

    @Test
    fun encryptedBackupKeepsNestedFoldersAndFileLocationsWithoutDuplicatingBytes() {
        val root = source.run(SaveFolder("Images")).single() as Folder
        val child = source.run(SaveFolder("Images", root.id)).single() as Folder
        val gallery = source.run(SaveStrain("Rose")).single()
        val photo = source.run(AddDocument("Rose.png", child.id), png).single()
        source.run(AttachPhoto(documentId = photo.id, strainId = gallery.id))
        source.run(SetDocumentsArchived(listOf(photo.id), child.id, true))
        val password = Uuid.random().toString()
        val result = source.backup(false, password)
        assertNull(result.error)
        assertEquals(result, target.backup(true, password))
        assertEquals(root, target.run(BrowseFolder()).single())
        assertEquals(child, target.run(BrowseFolder(root.id)).single())
        assertTrue(target.run(BrowseFolder(child.id)).isEmpty())
        val restored = target.run(BrowseFolder(child.id, archived = true)).single() as Document
        assertEquals(photo.id, restored.id)
        assertEquals(photo.id, target.run(Documents(strainId = gallery.id)).single().id)
        assertContentEquals(png, java.io.File(checkNotNull(restored.path)).readBytes())
        assertEquals(1, target.run(Documents()).size)
    }

    @Test
    fun backupPreservesArchivedFileVersionsAndRejectsGapsInTheirSequence() {
        val folder = source.run(SaveFolder("Reports")).single()
        val before = "%PDF-1.6\nDraft\n%%EOF".encodeToByteArray()
        val after = "%PDF-1.7\nFinal\n%%EOF".encodeToByteArray()
        val draft = source.run(AddDocument("Draft.pdf", folder.id), before).single()
        source.run(UpdateDocumentInfo(draft.id, "Working copy", "Private notes", 0, folder.id))
        val current = source.run(ReplaceDocument(draft.id, "Final.pdf", folder.id), after).single()
        source.run(UpdateDocumentInfo(current.id, "Édition", "Reviewed\nApproved", 1, folder.id))
        source.run(SetDocumentsArchived(listOf(current.id), folder.id, true))
        val password = Uuid.random().toString()
        val export = source.backup(false, password)
        assertNull(export.error)
        assertEquals(export, target.backup(true, password))
        assertEquals(listOf(folder), target.run(BrowseFolder()))
        assertTrue(target.run(BrowseFolder(folder.id)).isEmpty())
        assertEquals(current.id, target.run(BrowseFolder(folder.id, archived = true)).single().id)
        val history = DocumentVersions(current.id)
        val restored = target.run(history).map { it as Document }
        assertEquals(source.run(history), restored)
        assertEquals(listOf("Édition", "Working copy"), restored.map { it.title })
        assertEquals(listOf("Reviewed\nApproved", "Private notes"), restored.map { it.description })
        assertEquals(listOf(2L, 1L), restored.map { it.metadataVersion })
        assertEquals(current.id, target.run(BrowseFolder(folder.id, search = "ÉDITION", archived = true)).single().id)
        for ((id, bytes) in listOf(draft.id to before, current.id to after)) {
            val copy = target.run(ExportDocument(id)).single() as ExportedDocument
            assertContentEquals(bytes, Base64.getDecoder().decode(copy.file.content))
        }

        // A missing revision must not be silently exported as a complete history.
        Files.delete(file.toPath())
        target.open().use { driver ->
            driver.execute(null, "UPDATE document_version SET revision = 3 WHERE revision = 2", 0)
        }
        assertEquals("backupInvalid", target.backup(false, password).error)
        assertFalse(file.exists())
    }

    @Test
    fun missingMediaAndInconsistentBalancesAbortExport() {
        val doc = source.run(AddDocument("photo.png"), png).single()
        Files.delete(source.folder.resolve("media").resolve(doc.id))
        assertEquals("missingFile", source.backup(false).error)
        assertFalse(file.exists())
        val item = source.run(CreateItem("Bin", "unit")).single()
        source.open().use { ProfileDatabase(it).recordsQueries.setBalance(11, item.id) }
        assertEquals("backupInvalid", source.backup(false).error)
        assertFalse(file.exists())
    }
}
