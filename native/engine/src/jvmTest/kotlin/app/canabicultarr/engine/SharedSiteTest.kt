package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import java.util.Properties
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

class SharedSiteTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema)
    private val database = ProfileDatabase(driver)
    private val site = Uuid.random().toString()
    private val other = Uuid.random().toString()
    private var now = 1_798_500_000_000L
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(now)
    }
    private val host = SharedSite(database, site, clock)

    init {
        database.siteQueries.insertSite(site, "Étage", "étage", clock.now().toString())
        database.siteQueries.insertSite(other, "Private", "private", clock.now().toString())
    }

    @AfterTest fun close() = driver.close()

    private fun local(operation: String, body: String = "{}") =
        host.execute("""{"operation":"$operation","body":$body}""", true).data!!.jsonObject

    private fun invite() = local("invite").getValue("code").jsonPrimitive.content
    private fun pair(code: String) = host.execute(
        """{"operation":"redeem","body":{"code":"$code","label":"Tablet"}}""", false
    )

    @Test fun onlyLocalControlsCanGrantAccessAndCodesAreShortLivedAndSingleUse() {
        assertFalse(host.execute("""{"operation":"invite"}""", false).status in 200..299)
        val old = invite()
        val expired = invite()
        assertEquals(422, pair(old).status)
        now += 300_000
        assertEquals(422, pair(expired).status)
        val code = invite()
        val data = pair(code).data!!.jsonObject
        assertEquals(422, pair(code).status)
        val token = data.getValue("token").jsonPrimitive.content
        val request = """{"operation":"sites","token":"$token"}"""
        assertEquals(401, SharedSite(database, other, clock).execute(request, false).status)
        assertEquals(404, host.execute("""{"operation":"invite","token":"$token"}""", false).status)
        assertEquals(200, host.execute(request, false).status)
        now += 30L * 24 * 60 * 60 * 1000
        assertEquals(401, host.execute(request, false).status)
        assertTrue(local("view").getValue("devices").jsonArray.isEmpty())
    }

    @Test fun cancelingAndRevokingFreeAccessWithoutExposingOtherDevices() {
        val cancelled = invite()
        local("cancel")
        assertEquals(422, pair(cancelled).status)
        val devices = List(25) { pair(invite()).data!!.jsonObject.getValue("deviceId").jsonPrimitive.content }
        assertEquals("sharingFull", host.execute("""{"operation":"invite"}""", true).error)
        local("revoke", """{"id":"${devices.first()}"}""")
        assertEquals(201, pair(invite()).status)
        val active = local("view").getValue("devices").jsonArray.map { it.jsonObject }
        assertEquals(25, active.size)
        assertTrue(active.all { it.keys == setOf("id", "label", "expiresAt") })
        assertFalse(active.any { it.getValue("id").jsonPrimitive.content == devices.first() })
    }

    private fun engine(send: (String) -> SharingReply = { host.execute(it, false) }) = MockEngine { call ->
        val operation = when (call.url.encodedPath.substringAfterLast('/')) {
            "redeem" -> "redeem"
            "offline-sites" -> "sites"
            "guest-workspace" -> "workspace"
            "offline-journal" -> "journal"
            "offline-plants" -> "plants"
            "history" -> "history"
            "offline-files" -> "files"
            "offline-stock" -> "stock"
            "ledger" -> if (call.method.value == "GET") "ledger" else "appendLedger"
            "journal-notes" -> if (call.method.value == "GET") "transfer" else "note"
            "batch" -> "batch"
            "session" -> "disconnect"
            else -> if ("/offline-stock/" in call.url.encodedPath) "movement" else error("Unexpected route")
        }
        val message = buildJsonObject {
            put("operation", operation)
            if ("/offline-stock/" in call.url.encodedPath) {
                put("item", call.url.encodedPath.substringAfter("/offline-stock/").substringBefore('/'))
                call.url.parameters["item_version"]?.let { put("revision", it.toLong()) }
            }
            if (operation == "history") {
                put("item", call.url.encodedPath.substringAfter("/offline-plants/").substringBefore('/'))
                put("revision", call.url.parameters["plant_version"]!!.toLong())
            }
            call.headers[HttpHeaders.Authorization]?.let { put("token", it.removePrefix("Bearer ")) }
            for (key in listOf("version", "cursor")) call.url.parameters[key]?.let { put(key, it) }
            call.url.parameters["page"]?.let { put("page", it.toInt()) }
            call.url.parameters["site_id"]?.let { put("site_id", it) }
            call.url.parameters["after"]?.let { put("cursor", it) }
            val body = call.body.toByteArray()
            if (body.isNotEmpty()) put("body", Json.parseToJsonElement(body.decodeToString()))
        }
        val reply = send(message.toString())
        respond(Json.encodeToString(reply), HttpStatusCode.fromValue(reply.status))
    }

    @Test fun guestEditorChecksCurrentValuesAndReplaysACreationOnlyOnce() = runBlocking {
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Phone") }
        val device = """{"id":"${session.deviceId}"}"""
        local("sharePlants", device)
        local("shareWorkspace", device)
        var lost = true
        val transport = engine { text ->
            val reply = host.execute(text, false)
            if (lost && "\"operationId\"" in text && reply.status == 200) {
                lost = false
                SharingReply(503)
            } else reply
        }
        ServerSites(link.origin, transport, session, clock).use { phone ->
            NativeProfile(phone) { JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema) }.use { client ->
                assertTrue(client.refresh().workspaceEnabled)
                val create = RecordRequest.Workspace("guestNewPlant")
                assertNotNull(client.workspace(create).panel)
                val added = client.workspace(create.copy(save = true, values = mapOf(
                    "strain" to "Lemon", "name" to "Flora", "room" to "Room", "zone" to "A", "quantity" to "1")))
                assertEquals(200, added.status)
                assertFalse(lost)
                assertEquals(1, client.workspace(RecordRequest.Workspace("guestOfflineQueue")).panel!!.rows.size)
                assertEquals(0, client.refresh().pending)
                val rows = client.workspace(RecordRequest.Workspace("guestPlants")).panel!!.rows
                val id = rows.single { it.screen == "guestPlant" }.id
                val edit = RecordRequest.Workspace("guestEditPlant", id)
                val fields = client.workspace(edit).panel!!.fields
                val values = fields.associate { it.key to it.value }
                val other = edit.copy(save = true, values = values + ("name" to "Moss"))
                assertEquals(200, phone.guestWorkspace(other, phone.journalAccess().version, null).status)
                assertEquals(409, client.workspace(other.copy(values = values + ("name" to "Rose"))).status)
                assertEquals("Moss", PlantBrowser(database) {}.get(id).name)
                val pending = client.workspace(RecordRequest.Workspace("guestOfflineQueue")).panel!!.rows.single()
                assertEquals("serverChanged", pending.badge)
                val merge = RecordRequest.Workspace("guestOfflineMerge", pending.id)
                val choices = client.workspace(merge).panel!!.fields
                assertEquals("offlineRemote", choices.first().value)
                assertEquals(200, client.workspace(merge.copy(save = true,
                    values = mapOf("name" to "offlineLocal", choices.last().key to "true"))).status)
                assertEquals("Rose", PlantBrowser(database) {}.get(id).name)
                assertEquals(0, client.refresh().pending)
            }
        }
    }

    @Test fun siteManagementIsExplicitVersionedAndRevokedAlongsidePlantAccess() = runBlocking {
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Phone") }
        val device = """{"id":"${session.deviceId}"}"""
        val share = """{"operation":"shareWorkspace","body":$device}"""
        assertEquals(403, host.execute(share, true).status)
        local("sharePlants", device)
        assertEquals(401, host.execute(share, false).status)
        val phone = ServerSites(link.origin, engine(), session, clock)
        NativeProfile(phone) { JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema) }.use { client ->
            val home = RecordRequest.Workspace("serverHome")
            assertFalse(client.refresh().workspaceEnabled)
            assertEquals(403, client.workspace(home).status)
            val grant = local("shareWorkspace", device)
            assertTrue(grant.getValue("devices").jsonArray.single().jsonObject.getValue("workspace").jsonPrimitive.boolean)
            assertTrue(client.refresh().workspaceEnabled)
            assertEquals("guestHome", client.workspace(home).panel?.title)
            assertEquals(422, client.workspace(home.copy(screen = "serverAccount")).status)
            assertEquals(422, client.workspace(home.copy(screen = "guestInvalid")).status)
            val create = RecordRequest.Workspace("guestNewPlant", save = true, values = mapOf(
                "strain" to "Lemon", "name" to "Flora", "room" to "Room", "zone" to "A", "quantity" to "2"))
            assertEquals(200, client.workspace(create).status)
            val plants = client.workspace(home.copy(screen = "guestPlants")).panel!!.rows.filter { it.screen == "guestPlant" }
            assertEquals(2, plants.size)
            val plant = plants.first().id
            val point = RecordRequest.Workspace("guestSavePoint", plant, save = true, values = mapOf("confirm" to "true"))
            assertEquals(200, client.workspace(point).status)
            val edit = RecordRequest.Workspace("guestEditPlant", plant, save = true,
                values = mapOf("name" to "Changed", "room" to "", "zone" to ""))
            assertEquals(200, client.workspace(edit).status)
            assertEquals("Changed", PlantBrowser(database) {}.get(plant).name)
            assertEquals(422, client.workspace(point.copy(screen = "guestRestore", values = mapOf("confirm" to "false"))).status)
            assertEquals(200, client.workspace(point.copy(screen = "guestRestore")).status)
            assertEquals("A", PlantBrowser(database) {}.get(plant).zone)
            local("hideWorkspace", device)
            local("shareWorkspace", device)
            assertEquals(409, client.workspace(edit).status)
            assertTrue(client.refresh().workspaceEnabled)
            assertEquals(404, client.workspace(point.copy(screen = "guestRestore")).status)
            local("hidePlants", device)
            assertEquals(403, client.workspace(edit).status)
            assertFalse(client.refresh().workspaceEnabled)
            assertEquals("A", PlantBrowser(database) {}.get(plant).zone)
            local("sharePlants", device)
            assertFalse(client.refresh().workspaceEnabled)
        }
        phone.close()
    }

    @Test fun guestBatchAndReminderSettingsAreScopedToTheAuthorizedSiteAndDevice() {
        val browser = PlantBrowser(database) {}
        fun add(location: String) = browser.create(RecordRequest.CreatePlant(location, "Rose"), now).data.single().id
        val foreign = add(other)
        val ids = listOf(add(site), add(site))
        val clients = List(2) {
            val paired = pair(invite()).data!!.jsonObject
            val device = """{"id":${paired["deviceId"]}}"""
            local("sharePlants", device)
            local("shareWorkspace", device)
            paired.getValue("token").jsonPrimitive.content
        }
        fun call(screen: String, id: String = "", values: Map<String, String> = emptyMap(), client: Int = 0): SharingReply {
            val token = clients[client]
            val access = host.execute("""{"operation":"sites","token":"$token"}""", false).data!!.jsonObject
            val request = RecordRequest.Workspace(screen, id, save = values.isNotEmpty(), values = values)
            val body = GuestRequest(access.getValue("version").jsonPrimitive.content, request)
            return host.execute("""{"operation":"workspace","token":"$token","body":${Json.encodeToString(body)}}""", false)
        }
        fun panel(screen: String, client: Int = 0) = Json.decodeFromJsonElement<Panel>(
            call(screen, client = client).data!!.jsonObject.getValue("panel"))
        assertEquals(404, call("guestPlant", foreign).status)
        val fields = ids.associate { "plant_$it" to "true" }
        val move = fields + mapOf("room" to "Local", "zone" to "Desk")
        assertEquals(422, call("guestMove", values = move + ("plant_$foreign" to "true")).status)
        assertTrue(ids.all { browser.get(it).zone == null })
        assertEquals(200, call("guestMove", values = move).status)
        assertTrue(ids.all { browser.get(it).zone == "Desk" })
        assertEquals(200, call("guestTransition", values = fields + ("stage" to "growth")).status)
        val form = panel("guestWater")
        val watering = form.fields.associate { it.key to it.value } + fields + mapOf("caption" to "Water", "detail" to "1")
        assertEquals(200, call("guestWater", values = watering).status)
        assertEquals(422, call("guestWater", values = watering + ("plant_$foreign" to "true")).status)
        for (plant in ids + foreign) {
            val entries = database.recordsQueries.entries(plant, 20, 0).executeAsList().map { it.note }
            assertEquals(if (plant == foreign) 0 else 1, entries.size)
            database.recordsQueries.insertReminder(idForRecord(), plant, "Reminder", now + 60_000, now)
        }
        assertEquals(2, panel("guestReminders").rows.count { it.detail == "Reminder" })
        assertEquals(200, call("guestReminderSettings", values = mapOf("window" to "-1")).status)
        assertTrue(panel("guestReminders").rows.none { it.detail == "Reminder" })
        assertEquals(2, panel("guestReminders", 1).rows.count { it.detail == "Reminder" })
        assertEquals(200, call("guestSavePoint", ids.first(), mapOf("confirm" to "true")).status)
        assertEquals(404, call("guestRestore", ids.first(), client = 1).status)
    }

    @Test fun plantAttachmentsAndOversizedDocumentsCannotBeGranted() {
        val records = database.recordsQueries
        val plant = Uuid.random().toString()
        val strain = Uuid.random().toString()
        records.insertStrain(strain, "Rose", "rose", now)
        records.insertPlant(plant, other, strain, "Flora", now)
        fun document(bytes: Long = 64) = Uuid.random().toString().also {
            records.insertDocument(it, "Report.pdf", "application/pdf", bytes, now)
        }
        val journal = document()
        val gallery = document()
        val oversized = document(TRANSFER_LIMIT + 1L)
        val ordinary = document()
        records.insertEntry(Uuid.random().toString(), plant, "Private", journal, now, now, null)
        records.linkPlantFile(plant, gallery, null)
        val device = pair(invite()).data!!.jsonObject.getValue("deviceId").jsonPrimitive.content
        val rows = local("resources", """{"id":"$device","kind":"files"}""")
            .getValue("resources").jsonObject.getValue("entries").jsonArray
        assertEquals(ordinary, rows.single().jsonObject.getValue("id").jsonPrimitive.content)
        for (doc in listOf(journal, gallery, oversized)) {
            val body = """{"id":"$device","kind":"files","grant":"$doc"}"""
            assertEquals(422, host.execute("""{"operation":"resources","body":$body}""", true).status)
        }
    }

    @Test fun onlyRemovingAFileInTheLatestSelectionInvalidatesTheReceipt() {
        val session = pair(invite()).data!!.jsonObject
        val device = session.getValue("deviceId").jsonPrimitive.content
        val token = session.getValue("token").jsonPrimitive.content
        fun grant(): String {
            val id = Uuid.random().toString()
            database.recordsQueries.insertDocument(id, "Report.pdf", "application/pdf", 64, now)
            database.sharingQueries.grantFile(device, id, "a".repeat(64))
            return id
        }
        fun remote(operation: String, body: String = "{}") =
            host.execute("""{"operation":"$operation","body":$body,"token":"$token"}""", false).data!!.jsonObject
        fun select(vararg ids: String) = remote("selection", """{"ids":${Json.encodeToString(ids.toList())}}""").getValue("ticket")
        fun valid(ticket: JsonElement) = remote("selection", """{"ticket":$ticket}""").getValue("valid").jsonPrimitive.boolean
        fun remove(id: String) = local("resources", """{"kind":"files","id":"$device","remove":"$id"}""")
        val first = grant()
        val second = grant()
        val third = grant()
        val previous = select(first)
        val current = select(second, third)
        assertFalse(valid(previous))
        val version = remote("sites")["fileVersion"]
        remove(first)
        assertTrue(valid(current))
        assertEquals(version, remote("sites")["fileVersion"])
        remove(third)
        assertFalse(valid(current))
        assertNotEquals(version, remote("sites")["fileVersion"])
    }

    private fun shareStock(device: String, item: String, change: String) =
        local("resources", """{"id":"$device","kind":"stock","$change":"$item"}""")

    private fun stockItem(): String {
        val id = Uuid.random().toString()
        val records = database.recordsQueries
        records.insertItem(id, "Clay", "kg", 2, now)
        records.insertMovement(Uuid.random().toString(), id, 375, now)
        records.setBalance(375, id)
        return id
    }

    private suspend fun withStockPhone(
        item: String, network: MockEngine = engine(), run: suspend (NativeProfile, String, String) -> Unit,
    ) {
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Phone") }
        val root = kotlin.io.path.createTempDirectory()
        try {
            shareStock(session.deviceId, item, "grant")
            shareStock(session.deviceId, item, "enable")
            ServerSites(link.origin, network, session, clock).use { server ->
                NativeProfile(server, root.toString(), { key ->
                    JdbcSqliteDriver("jdbc:sqlite:" + key.directory(root.toString()) + "/profile.sqlite",
                        Properties(), ProfileDatabase.Schema)
                }).use { client ->
                    run(client, session.deviceId, root.toString())
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun desktopStockConflictsAreExplicitAndLostReceiptsSurviveRevocationOfWriteAccess() = runBlocking {
        val item = stockItem()
        val shelf = idForRecord()
        database.workspaceQueries.insertPreset(shelf, "places", "Shelf", "shelf", "")
        database.stockPlacesQueries.put(item, shelf, 375)
        var loseFirst = true
        val network = engine { input ->
            val response = host.execute(input, false)
            if (loseFirst && response.status == 201) {
                loseFirst = false
                throw java.io.IOException("Lost receipt")
            }
            response
        }
        val load = StockAction("load")
        withStockPhone(item, network) { first, device, _ ->
            withStockPhone(item) { second, _, _ ->
                val before = assertNotNull(first.refresh(stock = load).stock).balances!!.single()
                assertEquals(before.version, second.refresh(stock = load).stock!!.balances!!.single().version)
                val bad = first.refresh(stock = StockAction("issue", item, before.version, "0.001"))
                assertEquals("invalidQuantity", bad.issue)
                val move = StockAction("issue", item, before.version, "1.25")
                assertEquals(1, first.refresh(stock = move).pending)
                assertEquals(250L, database.recordsQueries.balance(item).executeAsOne())
                val conflict = second.refresh(stock = move).stock!!.drafts.single()
                assertEquals("stockChanged", conflict.error)
                assertTrue(conflict.paused)
                val retry = StockAction("retry", conflict.id, conflict.version, attempts = conflict.attempts)
                assertEquals(0, second.refresh(stock = retry).pending)
                assertEquals(125L, database.recordsQueries.balance(item).executeAsOne())
                shareStock(device, item, "disable")
                val denied = first.refresh().stock!!
                assertFalse(denied.enabled)
                val paused = denied.drafts.single()
                assertTrue(paused.paused)
                assertNull(paused.version)
                shareStock(device, item, "enable")
                val restored = first.refresh(stock = load).stock!!.drafts.single()
                assertEquals(0, first.refresh(stock = StockAction("retry", restored.id, restored.version,
                    attempts = restored.attempts)).pending)
                assertEquals(125L, database.recordsQueries.balance(item).executeAsOne())
                assertEquals(3, database.recordsQueries.movementHistory(item).executeAsList().size)
                assertEquals(125L, database.stockPlacesQueries.held(item, shelf).executeAsOne())
            }
        }
    }

    @Test fun desktopStockTransferPreviewsBacksUpAndVerifiesBothDirections() = runBlocking {
        val item = stockItem()
        var loseAppend = true
        val network = engine { input ->
            val response = host.execute(input, false)
            if (loseAppend && response.status == 201) {
                loseAppend = false
                throw java.io.IOException("Lost batch receipt")
            }
            response
        }
        withStockPhone(item, network) { client, device, root ->
            fun localStock() = JdbcSqliteDriver("jdbc:sqlite:" + ProfileKey.Default.directory(root) + "/profile.sqlite",
                Properties(), ProfileDatabase.Schema)
            val read = StockAction("copyToLocal", item, 2)
            suspend fun confirm(plan: StockTransfer) = client.refresh(stock = StockAction(plan.kind, plan.id, plan.version,
                proof = assertNotNull(plan.proof), backupPassword = "test archive password"))
            val preview = client.refresh(stock = read).stock!!.transfer!!
            assertTrue(preview.createItem)
            assertEquals(1, preview.incoming)
            shareStock(device, item, "disable")
            assertFalse(confirm(preview).accepted)
            shareStock(device, item, "enable")
            assertEquals("stockTransferChanged", confirm(preview).issue)
            val fresh = client.refresh(stock = read).stock!!.transfer!!
            assertTrue(confirm(fresh).accepted)
            assertTrue(java.io.File(root, PREVIOUS_ARCHIVE).length() > 0)
            localStock().use { driver ->
                val records = ProfileDatabase(driver).recordsQueries
                val downloaded = records.item(item, ::StockItem).executeAsOne()
                assertEquals(2L, downloaded.decimals)
                assertEquals(375L, downloaded.balance)
                records.insertMovement(Uuid.random().toString(), item, -75, now)
                records.setBalance(300, item)
            }
            val upload = client.refresh(stock = StockAction("copyToServer", item, 2)).stock!!.transfer!!
            assertEquals(1, upload.incoming)
            assertEquals("serverUnavailable", confirm(upload).issue)
            val replay = client.refresh(stock = StockAction("copyToServer", item, 3)).stock!!.transfer!!
            assertEquals(2, replay.duplicates)
            assertFalse(replay.conflict)
            assertNull(replay.proof)
            assertEquals(300L, database.recordsQueries.balance(item).executeAsOne())
            localStock().use { driver ->
                val records = ProfileDatabase(driver).recordsQueries
                records.insertMovement(Uuid.random().toString(), item, 20, now)
                records.setBalance(320, item)
            }
            val extra = client.refresh(stock = StockAction("copyToServer", item, 3)).stock!!.transfer!!
            assertTrue(confirm(extra).accepted)
            assertEquals(320L, database.recordsQueries.balance(item).executeAsOne())
            assertEquals(3, database.recordsQueries.movementHistory(item).executeAsList().size)
        }
    }

    @Test fun onlyAnExplicitHistoryGrantCanCopyAPagedPlantAndRevocationCancelsThePreview() = runBlocking {
        val records = database.recordsQueries
        val plant = Uuid.random().toString()
        val strain = Uuid.random().toString()
        records.insertStrain(strain, "Rose", "rose", now)
        records.insertPlant(plant, site, strain, "Flora", now)
        records.insertStage(Uuid.random().toString(), plant, "planned", now, now)
        repeat(55) { index ->
            records.insertEntry(Uuid.random().toString(), plant, "Note $index", null, now + index, now + index, null)
        }
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Phone") }
        val root = kotlin.io.path.createTempDirectory()
        fun open(key: ProfileKey) = JdbcSqliteDriver("jdbc:sqlite:" + key.directory(root.toString()) + "/profile.sqlite",
            Properties(), ProfileDatabase.Schema)
        try {
            val grant = """{"id":"${session.deviceId}","kind":"plants","grant":"$plant"}"""
            assertEquals(422, host.execute("""{"operation":"resources","body":$grant}""", true).status)
            val phone = """{"id":"${session.deviceId}"}"""
            local("sharePlants", phone)
            ServerSites(link.origin, engine(), session, clock).use { server ->
                NativeProfile(server, root.toString(), ::open).use { client ->
                    suspend fun target() = client.refresh(media = MediaAction("gallery")).media!!.plants!!.single()
                    suspend fun preview() = client.refresh(media = MediaAction("copyPlant", plant, 56)).media!!.transfer!!
                    suspend fun confirm(proof: String?) = client.refresh(media = MediaAction("copyPlant", plant, 56,
                        proof = assertNotNull(proof), backupPassword = "test archive password"))
                    assertFalse(target().canCopy)
                    local("resources", grant)
                    assertTrue(target().canCopy)
                    val plan = preview()
                    assertEquals(56, plan.incoming)
                    local("hidePlants", phone)
                    assertFalse(confirm(plan.proof).accepted)
                    assertFalse(java.io.File(root.toFile(), PREVIOUS_ARCHIVE).exists())
                    local("sharePlants", phone)
                    assertFalse(target().canCopy)
                    local("resources", grant)
                    assertTrue(target().canCopy)
                    assertTrue(confirm(preview().proof).accepted)
                    assertEquals(56, preview().duplicates)
                    val localId = LOCAL_STAGE_PREFIX + Uuid.random()
                    database.customStagesQueries.add(localId, "Rest", "rest", 5)
                    val stageId = Uuid.random().toString()
                    records.insertStage(stageId, plant, localId, now + 60, now + 60)
                    records.setHarvestWeight("23.50", stageId)
                    assertEquals("Rest", target().facts.single { it.label == "currentStage" }.value)
                    records.insertEntry(Uuid.random().toString(), plant, "New", null, now + 61, now + 61, null)
                    assertEquals(58L, target().version)
                    val update = client.refresh(media = MediaAction("copyPlant", plant, 58)).media!!.transfer!!
                    assertEquals(2, update.incoming)
                    assertTrue(client.refresh(media = MediaAction("copyPlant", plant, 58,
                        proof = assertNotNull(update.proof), backupPassword = "test archive password")).accepted)
                    records.insertEntry(Uuid.random().toString(), plant, "Late", null, now + 62, now + 62, null)
                    assertEquals(59L, target().version)
                    val latest = client.refresh(media = MediaAction("copyPlant", plant, 59)).media!!.transfer!!
                    records.insertStage(Uuid.random().toString(), plant, "archived", now + 65, now + 65)
                    val stale = client.refresh(media = MediaAction("copyPlant", plant, 59,
                        proof = assertNotNull(latest.proof), backupPassword = "test archive password"))
                    assertFalse(stale.accepted)
                    assertTrue(stale.media!!.plants!!.isEmpty())
                    open(ProfileKey.Default).use {
                        val copied = ProfileDatabase(it).recordsQueries
                        assertEquals(58, copied.importedEntries(plant).executeAsList().size)
                        assertEquals("23.50", copied.latestHarvestWeight(plant).executeAsOne())
                        assertEquals("Rest", copied.stages(plant, 1, 0, ::Stage).executeAsOne().stage)
                    }
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun stockIsOptInReadOnlyAndScopedToOneDevice() = runBlocking {
        val records = database.recordsQueries
        val id = Uuid.random().toString()
        records.insertItem(id, "Clay", "kg", 2, now)
        records.setBalance(375, id)
        repeat(12) { records.insertItem(Uuid.random().toString(), "Private $it", "kg", 2, now) }
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Reader") }
        val viewer = pair(invite()).data!!.jsonObject.getValue("token").jsonPrimitive.content
        val request = """{"id":"${session.deviceId}","kind":"stock","grant":"$id"}"""
        val message = """{"operation":"resources","body":$request,"token":"$viewer"}"""
        assertFalse(host.execute(message, false).status in 200..299)
        assertFalse(SharedSite(database, other, clock).execute(message, true).status in 200..299)
        var offline = false
        val network = engine {
            if (offline) throw java.io.IOException("No connection")
            host.execute(it, false)
        }
        ServerSites(link.origin, network, session, clock).use { server ->
            NativeProfile(server) {
                JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema)
            }.use { client ->
                assertNull(client.refresh().stock)
                val page = local("resources", request).getValue("resources").jsonObject
                assertTrue(page.getValue("more").jsonPrimitive.boolean)
                assertEquals(12, page.getValue("entries").jsonArray.size)
                val stock = assertNotNull(client.refresh().stock)
                assertFalse(stock.enabled || stock.canCopy || stock.canUpload)
                assertEquals("Clay · 3.75 kg · #" + id.take(8), stock.sharedStock.single().name)
                val otherView = host.execute("""{"operation":"sites","token":"$viewer"}""", false)
                assertTrue(otherView.data!!.jsonObject["sharedStock"]?.jsonArray.isNullOrEmpty())
                records.setBalance(250, id)
                assertTrue(client.refresh().stock!!.sharedStock.single().name.contains("2.50 kg"))
                offline = true
                assertEquals(id, client.refresh().stock!!.sharedStock.single().id)
                local("resources", request.replace("grant", "remove"))
                offline = false
                assertNull(client.refresh().stock)
                offline = true
                assertNull(client.refresh().stock)
            }
        }
    }

    @Test fun renamingOneOfTwoMatchingPhonesPreservesItsSessionAndGrants() {
        val first = pair(invite()).data!!.jsonObject
        val second = pair(local("invitePlants").getValue("code").jsonPrimitive.content).data!!.jsonObject
        val id = second.getValue("deviceId").jsonPrimitive.content
        val token = second.getValue("token").jsonPrimitive.content
        val access = """{"operation":"sites","token":"$token"}"""
        val before = host.execute(access, false)
        fun rename(name: String) =
            """{"operation":"renameDevice","body":{"id":"$id","label":"$name"},"token":"$token"}"""
        val change = rename("  Téléphone 2  ")
        assertEquals(404, host.execute(change, false).status)
        assertEquals(404, SharedSite(database, other, clock).execute(change, true).status)
        assertEquals(422, host.execute(rename("  "), true).status)
        assertEquals(422, host.execute(rename("x".repeat(81)), true).status)
        assertEquals(200, host.execute(change, true).status)
        val devices = local("view").getValue("devices").jsonArray.map { it.jsonObject }.associateBy { it["id"] }
        assertEquals("Tablet", devices.getValue(first["deviceId"])["label"]!!.jsonPrimitive.content)
        val renamed = devices.getValue(second["deviceId"])
        assertEquals("Téléphone 2", renamed["label"]!!.jsonPrimitive.content)
        assertTrue(renamed["plants"]!!.jsonPrimitive.boolean)
        assertEquals(before.data, host.execute(access, false).data)
        now += 30L * 24 * 60 * 60 * 1000
        assertEquals(404, host.execute(change, true).status)
    }

    @Test fun onlyTheSiteOwnerCanChangePlantAccessForAnActivePhone() {
        val session = pair(invite()).data!!.jsonObject
        val id = session.getValue("deviceId").jsonPrimitive.content
        val token = session.getValue("token").jsonPrimitive.content
        val grant = """{"operation":"sharePlants","token":"$token","body":{"id":"$id"}}"""
        val hide = grant.replace("sharePlants", "hidePlants")
        fun access() = host.execute("""{"operation":"sites","token":"$token"}""", false).data!!.jsonObject
        val before = access()
        assertEquals(404, host.execute(grant, false).status)
        assertEquals(404, SharedSite(database, other, clock).execute(grant, true).status)
        assertEquals(before, access())
        assertEquals(200, host.execute(grant, true).status)
        val enabled = access()
        assertNotEquals(before["version"], enabled["version"])
        assertEquals(before["fileVersion"], enabled["fileVersion"])
        assertEquals(200, host.execute(grant, true).status)
        assertEquals(enabled, access())
        assertEquals(200, host.execute(hide, true).status)
        val after = access()
        assertNotEquals(enabled["version"], after["version"])
        assertEquals(before["fileVersion"], after["fileVersion"])
        val old = """{"operation":"plants","token":"$token","version":${enabled["version"]}}"""
        assertEquals(409, host.execute(old, false).status)
        now += 30L * 24 * 60 * 60 * 1000
        assertEquals(404, host.execute(grant, true).status)
    }

    @Test fun readOnlyPlantsAreLimitedToTheInvitedDeviceAndSite() = runBlocking {
        val records = database.recordsQueries
        fun seed(location: String, name: String, count: Int) {
            val strain = Uuid.random().toString()
            records.insertStrain(strain, name, name.lowercase(), now)
            repeat(count) { i ->
                val id = Uuid.random().toString()
                records.insertPlant(id, location, strain, if (i == 0) null else "$name $i", now + i)
                records.insertStage(Uuid.random().toString(), id, "growth", now, now)
            }
        }
        seed(site, "Visible", 101)
        seed(other, "Private", 1)
        seed(site, "Archived", 1)
        val archived = records.plants(site, 102, 0, ::Plant).executeAsList().single { it.strain == "Archived" }
        records.insertStage(Uuid.random().toString(), archived.id, "archived", now, now)
        assertFalse(host.execute("""{"operation":"invitePlants"}""", false).status in 200..299)
        val ordinary = pair(invite()).data!!.jsonObject.getValue("token").jsonPrimitive.content
        val code = local("invitePlants").getValue("code").jsonPrimitive.content
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + code)
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Reader") }
        val allowed = local("view").getValue("devices").jsonArray.filter {
            it.jsonObject["plants"]?.jsonPrimitive?.boolean == true
        }
        assertEquals(session.deviceId, allowed.single().jsonObject["id"]!!.jsonPrimitive.content)
        val revision = digest(site + "/Étage")
        val response = host.execute("""{"operation":"plants","token":"$ordinary","version":"$revision"}""", false)
        assertTrue(response.data!!.jsonObject.getValue("plants").jsonArray.isEmpty())
        var offline = false
        val network = engine {
            if (offline) throw java.io.IOException("No connection")
            host.execute(it, false)
        }
        ServerSites(link.origin, network, session, clock).use { server ->
            NativeProfile(server) {
                JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema)
            }.use { client ->
                suspend fun load() = client.refresh(media = MediaAction("gallery"))
                val gallery = load().media!!
                val plants = gallery.plants!!
                assertEquals(101, plants.distinctBy { it.id }.size)
                assertTrue(plants.all { plant ->
                    !plant.canCopy && !plant.canAttach && !plant.canMaintain && !plant.canWater &&
                        plant.facts.any { it.label == "strain" && it.value == "Visible" } &&
                        plant.facts.any { it.label == "currentStage" && it.terms == listOf("growth") }
                })
                val item = Uuid.random().toString()
                records.insertItem(item, "Clay", "kg", 2, now)
                local("resources", """{"id":"${session.deviceId}","kind":"stock","grant":"$item"}""")
                assertEquals(item, client.refresh().stock!!.sharedStock.single().id)
                offline = true
                assertEquals(101, load().media!!.plants!!.size)
                assertEquals(1, client.refresh(JournalAction("add", site, "First", "Waiting")).pending)
                local("hidePlants", """{"id":"${session.deviceId}"}""")
                offline = false
                val hidden = client.refresh()
                assertEquals(0, hidden.pending)
                assertEquals("Waiting", hidden.journal!!.entries.single().body)
                assertEquals(item, hidden.stock!!.sharedStock.single().id)
                offline = true
                assertTrue(load().media?.plants.isNullOrEmpty())
                offline = false
                local("sharePlants", """{"id":"${session.deviceId}"}""")
                assertEquals(101, load().media!!.plants!!.size)
                local("revoke", """{"id":"${session.deviceId}"}""")
                assertNotNull(load().error)
                offline = true
                assertTrue(load().media?.plants.isNullOrEmpty())
            }
        }
    }

    @Test fun guestPlanningOnlyUsesTheUnfinishedCurrentStageReminder() = runBlocking {
        val records = database.recordsQueries
        val strain = Uuid.random().toString()
        records.insertStrain(strain, "Rose", "rose", now)
        val due = now + 3_600_000L
        fun plant(name: String, phase: String, location: String = site): String {
            val id = Uuid.random().toString()
            records.insertPlant(id, location, strain, name, now)
            val stage = Uuid.random().toString()
            records.insertStage(stage, id, phase, now, now)
            records.insertReminder(stage, id, "Private $name", due, now)
            return id
        }
        val visible = plant("Flora", "germination")
        val current = Uuid.random().toString()
        val action = "Check " + "A".repeat(114)
        records.insertStage(current, visible, "growth", now, now)
        records.insertReminder(current, visible, action, due, now)
        records.insertReminder(Uuid.random().toString(), visible, "Personal", now + 1, now)
        records.insertEntry(Uuid.random().toString(), visible, "Private note", null, now, now, null)
        plant("Elsewhere", "growth", other)
        plant("Archive", "archived")
        plant("Future", "planned")
        database.workspaceQueries.originSave(plant("Mother", "growth"), null, null, 1)
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" +
            local("invitePlants").getValue("code").jsonPrimitive.content)
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Reader") }
        var offline = false
        val network = engine {
            if (offline) throw java.io.IOException("No connection")
            host.execute(it, false)
        }
        ServerSites(link.origin, network, session, clock).use { server ->
            NativeProfile(server) {
                JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema)
            }.use { client ->
                suspend fun load() = client.refresh(media = MediaAction("gallery")).media!!
                val gallery = load()
                val plants = gallery.plants!!
                assertEquals(3, plants.size)
                val page = connectedPlantPage(plants, "", "week", "due", 1, listOf(due - STAGE_DAY_MS, due, due + STAGE_DAY_MS))
                assertEquals(listOf(0L, 1L), page.dayCounts)
                val target = page.items.single()
                assertEquals(visible, target.id)
                assertEquals(due, target.stageDueAt)
                assertEquals(1L, target.version)
                assertEquals(listOf("plantReadOnly"), target.accessLabels)
                assertEquals(action, target.facts.single { it.label == "nextStageAction" }.value)
                assertEquals(action, gallery.overview!!.priorities.single().reason.value)
                assertTrue(plants.all { plant ->
                    !plant.wateringDue && plant.facts.none { it.value?.startsWith("Private") == true || it.value == "Personal" }
                })
                offline = true
                now = due
                assertEquals(visible, load().plants!!.single { it.isStageDue }.id)
                offline = false
                records.completeReminder(now, current)
                val refreshed = load().plants!!
                assertFalse(connectedPlantPage(refreshed, "", "all", "due", 1).hasCalendar)
                assertTrue(refreshed.all { plant ->
                    plant.stageDueAt == null && plant.facts.none { it.label == "nextStageAction" }
                })
            }
        }
    }

    @Test fun sleepingHostRecoversLostReceiptAndOfflineNoteWithoutPairingAgain() = runBlocking {
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Mobile") }
        var asleep = false
        var loseFirstReceipt = true
        val network = engine { request ->
            if (asleep) throw java.io.IOException("Host asleep")
            val reply = host.execute(request, false)
            if (reply.status == 201 && loseFirstReceipt) {
                loseFirstReceipt = false
                asleep = true
                throw java.io.IOException("Connection lost after commit")
            }
            reply
        }
        ServerSites(link.origin, network, session, clock).use { server ->
            NativeProfile(server) {
                JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema)
            }.use { client ->
                client.refresh()
                val first = client.refresh(JournalAction("add", site, "First", "Sent"))
                assertTrue(first.journal!!.offline)
                assertEquals(1, first.pending)
                val committed = local("view").getValue("notes").jsonArray.single().jsonObject
                now += 60_000
                val queued = client.refresh(JournalAction("add", site, "Second", "Offline"))
                assertTrue(queued.accepted)
                assertEquals(2, queued.pending)
                asleep = false
                val synced = client.refresh()
                assertFalse(synced.journal!!.offline)
                assertEquals(0, synced.pending)
                assertEquals(listOf("Offline", "Sent"), synced.journal.entries.map { it.body })
                assertEquals(committed.getValue("id").jsonPrimitive.content, synced.journal.entries.last().id)
                assertEquals(2, local("view").getValue("notes").jsonArray.size)
            }
        }
    }

    @Test fun nativeClientReadsAndWritesOneSiteAndRevocationClearsItsCache() = runBlocking {
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Mobile") }
        val note = JournalAction("add", site, "Arrival", "From phone")
        fun desktop(index: Int) = local("write",
            """{"title":"Local $index","body":"From PC","operationId":"${Uuid.random()}"}""")
        desktop(1)
        ServerSites(link.origin, engine(), session, clock).use { server ->
            NativeProfile(server) {
                JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY, Properties(), ProfileDatabase.Schema)
            }.use { client ->
                val initial = client.refresh()
                assertEquals(listOf("Étage"), initial.sites)
                assertEquals("From PC", initial.journal!!.entries.single().body)
                assertTrue(client.refresh(media = MediaAction("gallery")).media!!.plants!!.isEmpty())
                assertTrue(client.refresh(media = MediaAction("findFiles")).media!!.results!!.isEmpty())
                now += 1000
                val uploaded = client.refresh(note)
                assertEquals(0, uploaded.pending)
                assertEquals("From phone", uploaded.journal!!.entries.first().body)
                assertEquals(2, local("view").getValue("notes").jsonArray.size)
                repeat(54) { now += 1000; desktop(it + 2) }
                val caughtUp = client.refresh().journal!!.entries
                assertEquals(50, caughtUp.size)
                assertEquals("Local 55", caughtUp.first().title)
                local("revoke", """{"id":"${session.deviceId}"}""")
                val denied = client.refresh()
                assertNotNull(denied.error)
                assertNull(denied.journal)
                assertEquals(50, local("view").getValue("notes").jsonArray.size)
            }
        }
    }

    @Test fun desktopTransferResumesAfterACommittedBatchAndBoundsMultibyteNotes() = runBlocking {
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Mobile") }
        val root = kotlin.io.path.createTempDirectory()
        val batches = mutableListOf<Int>()
        val network = engine { request ->
            val message = Json.parseToJsonElement(request).jsonObject
            val reply = host.execute(request, false)
            if (message["operation"]?.jsonPrimitive?.content in setOf("batch", "note")) {
                val body = message.getValue("body").jsonObject
                assertTrue(body.toString().encodeToByteArray().size <= 32 * 1024)
                batches += body["notes"]?.jsonArray?.size ?: 1
                if (batches.size == 1) throw java.io.IOException("Lost receipt")
            }
            reply
        }
        try {
            fun open(key: ProfileKey) = JdbcSqliteDriver("jdbc:sqlite:" + key.directory(root.toString()) + "/profile.sqlite",
                Properties(), ProfileDatabase.Schema)
            val source = Uuid.random().toString()
            fun add(start: Int, count: Int, body: String) = open(ProfileKey.Default).use { driver ->
                val db = ProfileDatabase(driver)
                if (start == 0) db.siteQueries.insertSite(source, "Étage", "étage", clock.now().toString())
                repeat(count) {
                    db.sharingQueries.insertNote(Uuid.random().toString(), source, "local",
                        Uuid.random().toString(), "Note " + (start + it), body, now)
                }
            }
            add(0, 54, "Short")
            ServerSites(link.origin, network, session, clock).use { server ->
                NativeProfile(server, root.toString(), ::open).use { client ->
                    suspend fun transfer(duplicates: Int) = with(client) {
                        val preview = assertNotNull(refresh(JournalAction("copyToServer", site)).journal?.transfer)
                        assertEquals(duplicates, preview.duplicates)
                        refresh(JournalAction("copyToServer", site, proof = assertNotNull(preview.proof),
                            backupPassword = "test archive password"))
                    }
                    assertEquals("serverUnavailable", transfer(0).issue)
                    assertEquals(listOf(50), batches)
                    assertTrue(transfer(50).accepted)
                    assertEquals(listOf(50, 4), batches)
                    add(54, 12, "界".repeat(2000))
                    assertTrue(transfer(54).accepted)
                    assertEquals(66, batches.sum())
                    assertEquals(66, database.sharingQueries.transferNotes(site, "", 100).executeAsList().size)
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Test fun desktopBatchIsAtomicScopedAndIdempotent() {
        val session = pair(invite()).data!!.jsonObject
        val token = session.getValue("token").jsonPrimitive.content
        val device = session.getValue("deviceId").jsonPrimitive.content
        val version = digest(site + "/Étage")
        fun note(title: String) = NoteBatch.Entry(Uuid.random().toString(), title, "Text", clock.now().toString())
        fun send(vararg items: NoteBatch.Entry, target: String = site, client: String = device,
                 account: String = site, revision: String = version): SharingReply {
            val payload = NoteBatch(account, client, target, revision, items.toList())
            return host.execute(buildJsonObject {
                put("operation", "batch")
                put("token", token)
                put("body", Json.encodeToJsonElement(payload))
            }.toString(), false)
        }
        val a = note("A")
        val b = note("B")
        assertEquals(403, send(a, target = other).status)
        assertEquals(403, send(a, client = other).status)
        assertEquals(403, send(a, account = other).status)
        assertEquals(409, send(a, revision = "f".repeat(64)).status)
        assertEquals(422, send().status)
        assertEquals(422, send(*Array(51) { note("Note $it") }).status)
        assertEquals(422, send(a, a).status)
        assertEquals(422, send(a, note("")).status)
        val invalidTime = NoteBatch.Entry(b.id, b.title, b.body, "1970-01-01T00:00:00Z")
        assertEquals(422, send(a, invalidTime).status)
        assertTrue(local("view").getValue("notes").jsonArray.isEmpty())
        val original = send(a, b)
        assertEquals(201, original.status)
        val retry = send(a, b)
        assertEquals(200, retry.status)
        assertEquals(original.data, retry.data)
        val changed = NoteBatch.Entry(b.id, b.title, "Edited", b.time)
        assertEquals(409, send(note("C"), changed).status)
        assertEquals(2, local("view").getValue("notes").jsonArray.size)
        assertEquals(201, send(a, note("C")).status)
        assertEquals(3, local("view").getValue("notes").jsonArray.size)
        local("revoke", Json.encodeToString(mapOf("id" to device)))
        assertEquals(401, send(a, b).status)
    }

    @Test fun desktopCopyIncludesOlderNotesAndExcludesOtherSites() = runBlocking {
        val link = NativeLink.parse("https://desktop.test:8420/#native-pairing=" + invite())
        val session = ServerSites(link.origin, engine(), null, clock).use { it.redeem(link, "Mobile") }
        repeat(54) {
            local("write", """{"title":"Local $it","body":"From PC","operationId":"${Uuid.random()}"}""")
        }
        database.sharingQueries.insertNote(Uuid.random().toString(), other, "local",
            Uuid.random().toString(), "Private", "Other site", now)
        val root = kotlin.io.path.createTempDirectory()
        try {
            ServerSites(link.origin, engine(), session, clock).use { server ->
                NativeProfile(server, root.toString()) { key ->
                    val path = key.directory(root.toString())
                    JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
                }.use { client ->
                    val action = JournalAction("copyToLocal", site)
                    val plan = assertNotNull(client.refresh(action).journal?.transfer)
                    assertEquals(54, plan.incoming)
                    val copy = JournalAction("copyToLocal", site, proof = plan.proof, backupPassword = "test archive password")
                    assertTrue(client.refresh(copy).accepted)
                    assertEquals(54, client.refresh(action).journal?.transfer?.duplicates)
                    assertEquals("siteUnavailable", client.refresh(JournalAction("copyToLocal", other)).issue)
                }
            }
        } finally {
            root.toFile().deleteRecursively()
        }
    }

    @Serializable private data class TextCase(
        val field: String, val text: String, val status: Int, val repeat: Int = 1, val normalized: String? = null,
    )

    private fun sendNote(token: String, payload: NoteUpload) = host.execute(
        """{"operation":"note","token":"$token","body":${Json.encodeToString(payload)}}""", false
    )

    @Test fun journalTextMatchesTheLaravelContract() {
        val session = pair(invite()).data!!.jsonObject
        val token = session.getValue("token").jsonPrimitive.content
        val device = session.getValue("deviceId").jsonPrimitive.content
        val fixture = checkNotNull(javaClass.getResource("/journal-text.json"))
        for (case in Json.decodeFromString<List<TextCase>>(fixture.readText())) {
            val value = case.text.repeat(case.repeat)
            val note = NoteUpload(
                Uuid.random().toString(), site, device, site,
                if (case.field == "title") value else "Title", if (case.field == "body") value else "Body",
                clock.now().toString(),
            )
            assertEquals(case.status, sendNote(token, note).status, case.field)
            val saved = database.sharingQueries.receipt(device, note.operationId).executeAsOneOrNull()
            if (case.status == 201) {
                assertNotNull(saved)
                assertEquals(case.normalized ?: value, if (case.field == "title") saved.title else saved.body)
            } else assertNull(saved)
        }
    }

    @Test fun retryCannotOverwriteAnExistingNoteOrChangeItsDestination() {
        val data = pair(invite()).data!!.jsonObject
        val token = data.getValue("token").jsonPrimitive.content
        val device = data.getValue("deviceId").jsonPrimitive.content
        val note = NoteUpload(Uuid.random().toString(), site, device, site, "Title", "Body", clock.now().toString())
        fun send(payload: NoteUpload) = sendNote(token, payload)
        assertEquals(403, send(note.copy(siteId = other)).status)
        assertEquals(403, send(note.copy(deviceId = other)).status)
        val original = send(note)
        assertEquals(201, original.status)
        val replay = send(note)
        assertEquals(200, replay.status)
        assertEquals(original.data, replay.data)
        assertEquals(409, send(note.copy(body = "Different")).status)
        assertEquals(1, local("view").getValue("notes").jsonArray.size)
        assertEquals(204, host.execute("""{"operation":"disconnect","token":"$token"}""", false).status)
        assertEquals(401, send(note).status)
    }
}
