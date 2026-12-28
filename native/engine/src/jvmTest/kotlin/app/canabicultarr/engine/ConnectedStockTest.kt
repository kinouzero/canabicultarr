package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

class ConnectedStockTest {
    private val root = createTempDirectory()
    @AfterTest fun removeProfile() {
        root.toFile().deleteRecursively()
    }

    private fun id() = Uuid.random().toString()
    private val account = id()
    private val installation = id()
    private val item = id()
    private val location = id()
    private val balance = id()
    private var now = 1_767_398_400_000L
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(now)
    }
    private var online = true
    private var canMove = true
    private var loseReply = false
    private var version = 1L
    private var units = 3000L
    private var ledger: List<StockLine>? = null
    private var unit = "m"
    private var revokeDuringBackup = false
    private var allowUploads = true
    private var remaining: Int? = null
    private var wrongOrigin = false
    private var noBalance = false
    private var extraBalances = emptyList<StockBalance>()
    private var destination: String? = null
    private var nameInUse = false
    private var firstLocation = false
    private val create get() = StockAction("copyNewStock", balance, locationId = location)
    private val upload get() = StockAction("copyToServer", balance, version)
    private val preview get() = StockAction("copyToLocal", balance, version)
    private fun confirm(plan: StockTransfer, password: String = "test archive password") =
        StockAction(plan.kind, balance, plan.version, proof = checkNotNull(plan.proof), backupPassword = password,
            locationId = plan.locationId, locationName = plan.locationName)

    private fun driver(key: ProfileKey = ProfileKey.Default): JdbcSqliteDriver {
        val path = key.directory(root.toString())
        return JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
    }

    private fun stock() = driver().use {
        val db = ProfileDatabase(it).recordsQueries
        db.items(10, 0, ::StockItem).executeAsList() to db.movements(balance, 501, 0, ::Movement).executeAsList()
    }

    private val posts = mutableListOf<JsonObject>()
    private val receipts = mutableMapOf<String, String>()
    private val load = StockAction("load")
    private val issue = StockAction("issue", balance, 1, "1,25")

    private inner class Device(var shares: List<StockChoice>? = null) {
        val session = NativeSession(
            "https://server.example.test", installation, account, id(),
            "2026-02-01T00:00:00Z", "a".repeat(64), newCacheKey(),
        )

        suspend fun refresh(action: StockAction? = null): ConnectionState {
            val directory = JournalAccess(
                account, session.deviceId, emptyList(), "2026-01-07T00:00:00Z",
                (if (canMove) "a" else "b").repeat(64), stockEnabled = canMove,
                sites = if (shares == null) emptyList() else listOf(RemoteSite(account, "Private shelf")),
                sharedStock = shares.orEmpty(),
                managedStockIds = shares?.let { if (canMove) listOf(item) else emptyList() },
            )
            val engine = MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/v1/native/offline-sites" -> if (!online) respond("", HttpStatusCode.ServiceUnavailable)
                        else respond("""{"data":${Json.encodeToString(directory)}}""")
                    "/api/v1/native/offline-journal" -> respond("""{"data":{"changes":[],"cursor":"initial","hasMore":false}}""")
                    "/api/v1/native/offline-stock" -> {
                        assertTrue(canMove)
                        assertEquals(directory.version, request.url.parameters["version"])
                        val row = StockBalance(balance, item, if (shares == null) location else account,
                            "Private roll", "Private shelf", version, unit, units)
                        val bins = listOfNotNull(destination?.let { StockChoice(location, it) })
                        val page = StockPage(if (noBalance) emptyList() else listOf(row) + extraBalances, false, ledger != null, allowUploads, bins,
                            canCreateFirstLocation = firstLocation)
                        respond("""{"data":${Json.encodeToString(page)}}""")
                    }
                    "/api/v1/native/offline-stock/items", "/api/v1/native/offline-stock/$balance/ledger" -> {
                        if (request.method == HttpMethod.Post) {
                            val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                            assertTrue(allowUploads && canMove)
                            assertEquals(account, body.getValue("account_id").jsonPrimitive.content)
                            assertEquals(session.deviceId, body.getValue("device_id").jsonPrimitive.content)
                            assertEquals(directory.version, body.getValue("version").jsonPrimitive.content)
                            if (request.url.encodedPath.endsWith("/items")) {
                                assertTrue(noBalance)
                                assertEquals(balance, body.getValue("source_id").jsonPrimitive.content)
                                assertEquals("Private roll", body.getValue("name").jsonPrimitive.content)
                                assertEquals(firstLocation, body.getValue("create_location").jsonPrimitive.boolean)
                                assertEquals(destination?.let { location }, body["location_id"]?.jsonPrimitive?.contentOrNull)
                                assertEquals(destination ?: "New shelf", body.getValue("location_name").jsonPrimitive.content)
                                assertEquals(2, body.getValue("decimal_places").jsonPrimitive.int)
                                if (body.getValue("preview").jsonPrimitive.boolean) {
                                    assertTrue(body.getValue("movements").jsonArray.isEmpty())
                                    return@MockEngine respond("""{"data":{"available":${!nameInUse}}}""")
                                }
                                assertTrue(root.resolve(PREVIOUS_ARCHIVE).toFile().isFile)
                                if (firstLocation) {
                                    destination = "New shelf"
                                    firstLocation = false
                                }
                                noBalance = false
                            } else assertEquals(version, body.getValue("item_version").jsonPrimitive.long)
                            posts += body
                            for (row in body.getValue("movements").jsonArray) {
                                val change = row.jsonObject
                                val delta = change.getValue("delta").jsonPrimitive.long
                                val key = change.getValue("id").jsonPrimitive.content
                                val origin = if (wrongOrigin) digest(id()) else digest("$balance/$key")
                                ledger = checkNotNull(ledger) + StockLine(delta, change.getValue("time").jsonPrimitive.long, origin)
                                units += delta
                                version++
                            }
                            if (loseReply) return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
                            return@MockEngine respond("""{"data":{"balanceId":"$balance","itemId":"$item","locationId":"$location","version":$version,"units":$units}}""", HttpStatusCode.Created)
                        }
                        assertEquals(directory.version, request.url.parameters["version"])
                        assertEquals(version.toString(), request.url.parameters["item_version"])
                        if (revokeDuringBackup && root.toFile().list().orEmpty().any { it.endsWith(".tmp") }) {
                            return@MockEngine respond("", HttpStatusCode.Forbidden)
                        }
                        val rows = StockLedger(balance, version, units, checkNotNull(ledger), remaining ?: (500 - checkNotNull(ledger).size))
                        respond("""{"data":${Json.encodeToString(rows)}}""")
                    }
                    "/api/v1/native/offline-stock/$item" -> {
                        assertTrue(canMove)
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        posts += body
                        assertEquals(account, body.getValue("account_id").jsonPrimitive.content)
                        assertEquals(session.deviceId, body.getValue("device_id").jsonPrimitive.content)
                        val key = body.getValue("request_id").jsonPrimitive.content
                        if (key !in receipts) {
                            if (body.getValue("version").jsonPrimitive.long != version) {
                                return@MockEngine respond("", HttpStatusCode.Conflict)
                            }
                            val out = body.getValue("kind").jsonPrimitive.content == "issue"
                            val side = if (out) "source" else "destination"
                            assertEquals(location, body.getValue(side).jsonObject.getValue("id").jsonPrimitive.content)
                            val delta = body.getValue("quantity").jsonPrimitive.content.toBigDecimal().movePointRight(3).longValueExact()
                            units += if (out) -delta else delta
                            version++
                            receipts[key] = id()
                        }
                        if (loseReply) respond("", HttpStatusCode.ServiceUnavailable)
                        else respond("""{"data":{"id":"${receipts[key]}","requestId":"$key"}}""")
                    }
                    else -> error("Unexpected endpoint")
                }
            }
            engine.use {
                ServerSites(instanceOrigin(session.origin), engine, session, clock).use { server ->
                    NativeProfile(server, root.toString(), ::driver).use { return it.refresh(stock = action) }
                }
            }
        }
    }

    private fun change(delta: Long, time: Long = now) = driver().use {
        val records = ProfileDatabase(it).recordsQueries
        records.insertMovement(id(), balance, delta, time)
        records.setBalance(records.balance(balance).executeAsOne() + delta, balance)
    }

    private fun independent(decimals: Long = 2L) {
        noBalance = true
        ledger = emptyList()
        units = 0
        destination = "Private shelf"
        driver().use { ProfileDatabase(it).recordsQueries.insertItem(balance, "Private roll", "m", decimals, now) }
    }

    @Test fun independentStockCheckBindsLocationPermissionsAndHistoryEvenWithNoBalances() = runBlocking {
        independent()
        val device = Device()
        val state = device.refresh(load).stock!!
        assertTrue(state.balances!!.isEmpty())
        assertEquals(balance, state.localItems.single().id)
        assertEquals(location, state.importLocations.single().id)
        nameInUse = true
        val conflict = device.refresh(create).stock!!.transfer!!
        assertTrue(conflict.conflict)
        assertNull(conflict.proof)
        nameInUse = false
        val empty = device.refresh(create).stock!!.transfer!!
        assertEquals("0 → 0 m", empty.projection)
        destination = "Renamed"
        assertEquals("stockTransferChanged", device.refresh(confirm(empty)).issue)
        destination = null
        assertTrue(device.refresh(load).stock!!.localItems.isEmpty())
        assertEquals("stockTransferChanged", device.refresh(confirm(empty)).issue)
        destination = "Private shelf"
        change(145)
        assertEquals("stockTransferChanged", device.refresh(confirm(empty)).issue)
        assertTrue(posts.isEmpty())
        assertFalse(root.resolve(PREVIOUS_ARCHIVE).toFile().exists())
        val plan = device.refresh(create).stock!!.transfer!!
        assertEquals("0 → 1.45 m", plan.projection)
        val result = device.refresh(confirm(plan))
        assertTrue(result.accepted)
        assertTrue(result.stock!!.transfer!!.completed)
        assertTrue(result.stock.localItems.isEmpty())
        assertEquals(1450, units)
    }

    @Test fun lostCreationReceiptReconcilesAndBothDirectionsPreserveOriginalHundredths() = runBlocking {
        independent()
        change(120)
        change(-25, now - 7)
        val original = stock()
        val primary = Device()
        val plan = primary.refresh(create).stock!!.transfer!!
        assertEquals("stockTransferChanged", Device().refresh(confirm(plan)).issue)
        assertTrue(posts.isEmpty())
        loseReply = true
        assertFalse(primary.refresh(confirm(plan)).accepted)
        assertEquals(1, posts.size)
        loseReply = false
        val device = Device()
        assertTrue(device.refresh(load).stock!!.localItems.isEmpty())
        assertEquals("stockTransferChanged", device.refresh(confirm(plan)).issue)
        val replay = device.refresh(upload).stock!!.transfer!!
        assertEquals(2, replay.duplicates)
        assertNull(replay.proof)
        assertEquals(original, stock())
        assertEquals(1, posts.size)
        assertEquals(listOf(1200L, -250L), ledger!!.map { it.delta })
        change(12)
        assertTrue(device.refresh(confirm(device.refresh(upload).stock!!.transfer!!)).accepted)
        assertEquals(1070, units)
        units += 20
        version++
        ledger = ledger!! + StockLine(20, now)
        assertTrue(device.refresh(confirm(device.refresh(preview).stock!!.transfer!!)).accepted)
        assertEquals(109, stock().first.single().balance)
        units++
        version++
        ledger = ledger!! + StockLine(1, now)
        assertEquals("stockImportPrecision", device.refresh(preview).issue)
        assertEquals(109, stock().first.single().balance)
    }

    @Test fun firstLocationRequiresAnExplicitNameAndRefusesAChangedServer() = runBlocking {
        independent()
        firstLocation = true
        destination = null
        val device = Device()
        val stock = device.refresh(load).stock!!
        assertEquals(1, stock.localItems.size)
        assertTrue(stock.importLocations.isEmpty())
        fun request(name: String) = StockAction("copyNewStock", balance, locationName = name)
        assertEquals("stockImportLocationName", device.refresh(request("  ")).issue)
        assertEquals("stockImportLocationName", device.refresh(request("x".repeat(241))).issue)
        val plan = device.refresh(request(" New shelf ")).stock!!.transfer!!
        assertEquals("New shelf", plan.locationName)
        assertNull(plan.locationId)
        firstLocation = false
        destination = "Existing"
        assertEquals("stockTransferChanged", device.refresh(confirm(plan)).issue)
        assertTrue(posts.isEmpty())
        firstLocation = true
        destination = null
        val result = device.refresh(confirm(plan))
        assertTrue(result.accepted)
        assertEquals("New shelf", result.stock!!.importLocations.single().name)
        assertEquals(location, result.stock.transfer!!.locationId)
        assertTrue(posts.single().getValue("movements").jsonArray.isEmpty())
        assertNull(device.refresh(upload).stock!!.transfer!!.proof)
    }

    @Test fun neverRoundIndependentStockToFitServerPrecision() = runBlocking {
        independent(6)
        change(1)
        assertEquals("stockImportPrecision", Device().refresh(create).issue)
        assertTrue(posts.isEmpty())
    }

    @Test fun uploadingStandaloneChangesIsBoundToThePreviewAndReconcilesAfterALostReply() = runBlocking {
        val device = Device()
        ledger = listOf(StockLine(3000, now))
        assertTrue(device.refresh(upload).stock!!.transfer!!.conflict)
        assertTrue(device.refresh(confirm(device.refresh(preview).stock!!.transfer!!)).accepted)
        change(-375, now + 5)
        val stale = device.refresh(upload).stock!!.transfer!!
        assertEquals("3 → 2.625 m", stale.projection)
        change(125, now - 1)
        assertEquals("stockTransferChanged", device.refresh(confirm(stale)).issue)
        val plan = device.refresh(upload).stock!!.transfer!!
        assertEquals(2, plan.incoming)
        assertEquals(1, plan.duplicates)
        assertEquals("transferPasswordLength", device.refresh(confirm(plan, "short")).issue)
        assertTrue(posts.isEmpty())
        val original = stock()
        loseReply = true
        assertFalse(device.refresh(confirm(plan)).accepted)
        assertEquals(2750L, units)
        assertEquals(listOf(3000L, -375L, 125L), ledger!!.map { it.delta })
        assertEquals(listOf(now, now + 5, now - 1), ledger!!.map { it.time })
        loseReply = false
        assertEquals("stockTransferChanged", device.refresh(confirm(plan)).issue)
        val repeated = device.refresh(upload).stock!!.transfer!!
        assertEquals(3, repeated.duplicates)
        assertNull(repeated.proof)
        assertEquals(1, posts.size)
        assertEquals(original, stock())
        assertNull(device.refresh(preview).stock!!.transfer!!.proof)
        version++
        units += 25
        ledger = ledger!! + StockLine(25, now)
        assertTrue(device.refresh(confirm(device.refresh(preview).stock!!.transfer!!)).accepted)
        assertEquals(2775L, stock().first.single().balance)
    }

    @Test fun standalonePiecesUseWholeUnitsAndRequireServerSupportCapacityAndAccess() = runBlocking {
        val device = Device()
        unit = "piece"
        ledger = listOf(StockLine(3000, now))
        allowUploads = false
        assertFalse(device.refresh(load).stock!!.canUpload)
        assertTrue(device.refresh(confirm(device.refresh(preview).stock!!.transfer!!)).accepted)
        change(-1)
        assertEquals("stockTransferUnavailable", device.refresh(upload).issue)
        allowUploads = true
        remaining = 0
        assertEquals("stockTransferUnavailable", device.refresh(upload).issue)
        remaining = 1
        val plan = device.refresh(upload).stock!!.transfer!!
        revokeDuringBackup = true
        assertEquals("accessDenied", device.refresh(confirm(plan)).error)
        assertTrue(posts.isEmpty())
        revokeDuringBackup = false
        val response = device.refresh(confirm(plan))
        assertTrue(response.accepted)
        val result = response.stock!!.transfer!!
        assertEquals("copyToServer", result.kind)
        assertTrue(result.completed)
        assertEquals(2000L, units)
        assertEquals(2L, stock().first.single().balance)
        assertEquals(2, device.refresh(upload).stock!!.transfer!!.duplicates)
    }

    @Test fun anUnrelatedServerMovementWithTheSameQuantityAndTimeCannotPassVerification() = runBlocking {
        val device = Device()
        ledger = listOf(StockLine(3000, now))
        assertTrue(device.refresh(confirm(device.refresh(preview).stock!!.transfer!!)).accepted)
        change(-1000)
        val plan = device.refresh(upload).stock!!.transfer!!
        wrongOrigin = true
        val result = device.refresh(confirm(plan))
        assertFalse(result.accepted)
        assertEquals("stockTransferChanged", result.issue)
        assertTrue(device.refresh(upload).stock!!.transfer!!.conflict)
        assertEquals(1, posts.size)
    }

    @Test fun standaloneCopyUsesOnlyNewMovementsAndNeverOverwritesLocalChanges() = runBlocking {
        val device = Device()
        val firstLoad = device.refresh(load)
        assertNull(firstLoad.issue)
        assertFalse(firstLoad.stock!!.canCopy)
        ledger = listOf(StockLine(3375, now), StockLine(-375, now))
        assertTrue(device.refresh(load).stock!!.canCopy)
        val plan = device.refresh(preview).stock!!.transfer!!
        val backup = root.resolve(PREVIOUS_ARCHIVE).toFile()
        assertTrue(plan.createItem)
        assertEquals(2, plan.incoming)
        assertEquals("transferPasswordLength", device.refresh(confirm(plan, "short")).issue)
        assertTrue(stock().first.isEmpty())
        assertFalse(backup.exists())
        assertTrue(device.refresh(confirm(plan)).stock!!.transfer!!.completed)
        assertTrue(backup.length() > 0)
        val (items, moves) = stock()
        val local = items.single()
        assertEquals("Private roll · Private shelf", local.name)
        assertEquals(3L, local.decimals)
        assertEquals(3000L, local.balance)
        assertEquals(listOf(-375L, 3375L), moves.map { it.delta })
        assertTrue(moves.all { it.createdAt == now })
        assertEquals("stockTransferChanged", device.refresh(confirm(plan)).issue)
        val duplicate = device.refresh(preview).stock!!.transfer!!
        assertEquals(2, duplicate.duplicates)
        assertNull(duplicate.proof)
        version++
        units = 2740
        ledger = ledger!! + StockLine(-260, now + 5)
        val more = device.refresh(preview).stock!!.transfer!!
        assertEquals(1, more.incoming)
        assertEquals(2, more.duplicates)
        assertTrue(device.refresh(confirm(more)).accepted)
        assertEquals(2740L, stock().first.single().balance)
        assertEquals(3, stock().second.size)
        driver().use {
            val rows = ProfileDatabase(it).recordsQueries
            rows.insertMovement(id(), balance, 1000, now + 6)
            rows.setBalance(3740, balance)
        }
        val conflict = device.refresh(preview).stock!!.transfer!!
        assertTrue(conflict.conflict)
        assertNull(conflict.proof)
        assertEquals(3740L, stock().first.single().balance)
        assertTrue(posts.isEmpty())
    }

    @Test fun fullLedgerPreservesIdenticalMovementsAndRejectsAnOversizedUpdate() = runBlocking {
        val device = Device()
        ledger = List(500) { StockLine(1, now) }
        version = 501
        units = 500
        val plan = device.refresh(preview).stock!!.transfer!!
        assertEquals(500, plan.incoming)
        assertTrue(device.refresh(confirm(plan)).accepted)
        assertEquals(500, device.refresh(preview).stock!!.transfer!!.duplicates)
        version++
        units++
        ledger = ledger!! + StockLine(1, now)
        assertEquals("stockTransferUnavailable", device.refresh(preview).issue)
        assertEquals(500L, stock().first.single().balance)
        assertEquals(500, stock().second.distinctBy { it.id }.size)
    }

    @Test fun invalidOrChangedHistoryAndRevocationDoNotPublishOrWrite() = runBlocking {
        val device = Device()
        unit = "piece"
        for (invalid in listOf(
            listOf(StockLine(2700, now), StockLine(300, now)),
            listOf(StockLine(-1000, now), StockLine(4000, now)),
            listOf(StockLine(2000, now)),
            listOf(StockLine(3000, 0)),
        )) {
            ledger = invalid
            assertEquals("stockTransferUnavailable", device.refresh(preview).issue)
        }
        ledger = listOf(StockLine(3000, now))
        val stale = device.refresh(preview).stock!!.transfer!!
        ledger = listOf(StockLine(4000, now), StockLine(-1000, now))
        assertEquals("stockTransferChanged", device.refresh(confirm(stale)).issue)
        val plan = device.refresh(preview).stock!!.transfer!!
        revokeDuringBackup = true
        assertEquals("accessDenied", device.refresh(confirm(plan)).error)
        assertTrue(stock().first.isEmpty())
        assertFalse(root.resolve(PREVIOUS_ARCHIVE).toFile().exists())
        revokeDuringBackup = false
        assertTrue(device.refresh(confirm(plan)).accepted)
        val (items, moves) = stock()
        assertEquals(0L, items.single().decimals)
        assertEquals(3L, items.single().balance)
        assertEquals(listOf(-1L, 4L), moves.map { it.delta })
    }

    @Test fun ambiguousLocalNameAndFailedInsertCannotLeavePartialStock() = runBlocking {
        val device = Device()
        ledger = listOf(StockLine(2000, now), StockLine(1000, now))
        val plan = device.refresh(preview).stock!!.transfer!!
        driver().use {
            it.execute(null, "CREATE TRIGGER reject_second BEFORE INSERT ON stock_movement WHEN NEW.delta = 1000 BEGIN SELECT RAISE(ABORT, 'test'); END", 0)
        }
        assertEquals("storageUnavailable", device.refresh(confirm(plan)).issue)
        assertTrue(stock().first.isEmpty())
        assertTrue(stock().second.isEmpty())
        driver().use {
            ProfileDatabase(it).recordsQueries.insertItem(id(), "Private roll · Private shelf", "m", 3, now)
        }
        assertTrue(device.refresh(preview).stock!!.transfer!!.conflict)
        assertEquals("stockTransferChanged", device.refresh(confirm(plan)).issue)
        assertEquals(0L, stock().first.single().balance)
    }

    @Test fun desktopGuestReportCombinesCurrentSharesWithoutGrantingMovements() = runBlocking {
        val empty = StockChoice(id(), "Private roll · 0 m", depleted = true)
        val precise = StockChoice(id(), "Private roll · 0.000001 m", depleted = false)
        val legacy = StockChoice(id(), "Legacy · 0 m")
        val device = Device(listOf(precise, empty, legacy))
        canMove = false
        val guest = assertNotNull(device.refresh().stock)
        assertFalse(guest.enabled || guest.canCopy || guest.canUpload)
        assertNull(guest.balances)
        assertTrue(legacy in guest.sharedStock)
        val report = assertNotNull(guest.availability)
        assertEquals(listOf(empty.id, precise.id), report.items.map { it.id })
        assertEquals(1, report.depletedCount)
        assertEquals(1, report.locationCount)
        assertEquals("Private shelf", report.items.last().breakdown)
        assertEquals(precise.name, report.items.last().title)
        assertEquals("stockUnavailable", device.refresh(issue).issue)

        canMove = true
        val mixed = assertNotNull(device.refresh(load).stock)
        assertEquals(balance, mixed.balances!!.single().id)
        val combined = assertNotNull(mixed.availability)
        assertEquals(3, combined.items.size)
        assertEquals(1, combined.locationCount)
        assertEquals("stockChanged", device.refresh(StockAction("issue", empty.id, 1, "1")).issue)

        online = false
        val pending = assertNotNull(device.refresh(issue).stock)
        assertEquals(listOf(empty.id, precise.id), pending.availability!!.items.map { it.id })
        canMove = false
        device.shares = listOf(precise, StockChoice(item, "Private roll · 3 m", depleted = false))
        online = true
        val downgraded = assertNotNull(device.refresh().stock)
        assertNull(downgraded.balances)
        assertNull(downgraded.drafts.single().label)
        assertEquals(precise.id, downgraded.availability!!.items.single().id)
        assertEquals(precise.id, downgraded.sharedStock.single().id)
        online = false
        assertEquals(precise.id, device.refresh().stock!!.availability!!.items.single().id)
        assertTrue(posts.isEmpty())
    }

    @Test fun availabilityIncludesOnlySelectableServerBalancesAndKeepsSameNamedItemsSeparate() = runBlocking {
        val device = Device()
        val second = StockBalance(id(), item, id(), "Private roll", "Shelf B", version, unit, 125)
        val empty = StockBalance(id(), id(), location, "Private roll", "Private shelf", 1, "piece", 0)
        extraBalances = listOf(second, empty)
        val report = assertNotNull(device.refresh(load).stock!!.availability)
        assertEquals(2, report.locationCount)
        assertEquals(1, report.depletedCount)
        assertEquals(listOf(empty.itemId, item), report.items.map { it.id })
        assertTrue(report.items.first().depleted)
        assertEquals("Private roll · 3.125 m", report.items.last().title)
        assertEquals("Private shelf · 3 m\nShelf B · 0.125 m", report.items.last().breakdown)

        online = false
        assertEquals(2, device.refresh().stock!!.availability!!.items.size)
        val pending = device.refresh(issue).stock!!
        assertEquals(empty.itemId, pending.availability!!.items.single().id)
        assertEquals(1, pending.availability.locationCount)
        assertTrue(posts.isEmpty())
    }

    @Test fun inconsistentUnitsOrRevisionsDoNotCreateMisleadingStockTotals() = runBlocking {
        val device = Device()
        val row = StockBalance(id(), item, id(), "Private roll", "Shelf B", version, unit, 1000)
        for (inconsistent in listOf(row.copy(unit = "ml"), row.copy(version = version + 1))) {
            extraBalances = listOf(inconsistent)
            val state = device.refresh(load)
            assertEquals("stockUnavailable", state.issue)
            assertNull(state.stock!!.availability)
        }
    }

    @Test fun offlineConflictNeedsTheExactRevisionAndASecondConfirmationAfterAnotherChange() = runBlocking {
        val first = Device()
        val second = Device()
        assertNull(first.refresh().stock!!.balances)
        first.refresh(load)
        second.refresh(load)
        online = false
        assertTrue(second.refresh(issue).accepted)
        assertEquals("stockPending", second.refresh(issue).issue)
        assertEquals(0, first.refresh().pending)
        assertTrue(posts.isEmpty())
        val raw = root.toFile().walk().single { it.name == "profile.sqlite" }.readBytes().decodeToString()
        assertFalse(raw.contains("Private shelf") || raw.contains("Private roll"))
        online = true
        assertEquals(0, first.refresh(issue).pending)
        val conflict = second.refresh().stock!!.drafts.single()
        assertEquals("stockChanged", conflict.error)
        assertTrue(conflict.paused)
        assertEquals("3", conflict.previous)
        assertContains(conflict.label!!, "1.75 m")
        val retry = StockAction("retry", conflict.id, conflict.version, attempts = conflict.attempts)
        assertEquals(1, second.refresh().pending)
        assertEquals(2, posts.size)
        assertTrue(first.refresh(StockAction("receipt", balance, 2, "0.001")).accepted)
        val newer = second.refresh(retry).stock!!.drafts.single()
        assertEquals(3L, newer.version)
        assertEquals("draftChanged", second.refresh(retry).issue)
        assertEquals(1751L, units)
        val result = second.refresh(StockAction("retry", newer.id, newer.version, attempts = newer.attempts))
        assertEquals(0, result.pending)
        assertEquals(501L, units)
        assertEquals(3, receipts.size)
        assertEquals(posts[1]["request_id"], posts.last()["request_id"])
    }

    @Test fun lostReceiptIsRetriedVerbatimAcrossRestartsEvenIfBalanceNowTooLow() = runBlocking {
        val device = Device()
        device.refresh(load)
        loseReply = true
        val pending = device.refresh(StockAction("issue", balance, 1, "3"))
        assertEquals(1, pending.pending)
        assertFalse(pending.stock!!.drafts.single().paused)
        assertEquals(0L, units)
        loseReply = false
        assertEquals(1, device.refresh().pending)
        now += 15_000
        val sent = device.refresh()
        assertEquals(0, sent.pending)
        assertEquals(now, sent.journal!!.lastUpload)
        assertEquals(2, posts.size)
        assertEquals(posts.first(), posts.last())
        assertEquals(1, receipts.size)
    }

    @Test fun insufficientBalanceNeverSilentlyReducesTheQuantityOrOverdraws() = runBlocking {
        val device = Device()
        device.refresh(load)
        online = false
        device.refresh(issue)
        units = 500
        version++
        online = true
        val draft = device.refresh().stock!!.drafts.single()
        val retry = StockAction("retry", draft.id, draft.version, attempts = draft.attempts)
        val blocked = device.refresh(retry)
        assertFalse(blocked.accepted)
        assertEquals("insufficientStock", blocked.issue)
        assertEquals("1.25", blocked.stock!!.drafts.single().quantity)
        assertEquals(1, posts.size)
        assertEquals(500L, units)
        val discard = StockAction("discard", draft.id, attempts = draft.attempts)
        assertEquals(0, device.refresh(discard).pending)
        assertEquals("draftChanged", device.refresh(discard).issue)
        assertEquals(0, receipts.size)
    }

    @Test fun changedPermissionHidesPendingDetailsAndRequiresExplicitRemoval() = runBlocking {
        val device = Device()
        device.refresh(load)
        for (invalid in listOf("0", "-1", "3,0001", "1e2")) {
            assertEquals("invalidQuantity", device.refresh(StockAction("issue", balance, 1, invalid)).issue)
        }
        assertEquals("insufficientStock", device.refresh(StockAction("issue", balance, 1, "3.01")).issue)
        online = false
        device.refresh(issue)
        online = true
        canMove = false
        val denied = device.refresh().stock!!
        assertNull(denied.balances)
        assertNull(denied.availability)
        val draft = denied.drafts.single()
        assertTrue(draft.paused)
        assertNull(draft.label)
        assertNull(draft.quantity)
        assertNull(draft.version)
        assertEquals("accessDenied", draft.error)
        assertNull(device.refresh(StockAction("discard", draft.id, attempts = draft.attempts)).stock)
        assertTrue(posts.isEmpty())
    }
}
