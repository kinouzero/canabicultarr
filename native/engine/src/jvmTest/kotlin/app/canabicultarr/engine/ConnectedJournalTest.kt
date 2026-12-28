package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.util.sha256
import kotlin.io.encoding.Base64
import java.sql.DriverManager
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class ConnectedJournalTest {
    private val root = createTempDirectory()
    private val site = Uuid.random().toString()
    private val event = Uuid.random().toString()
    private val session = NativeSession(
        "https://server.example.test", Uuid.random().toString(), Uuid.random().toString(), Uuid.random().toString(),
        "2026-02-01T00:00:00Z", "a".repeat(64), newCacheKey(),
    )
    private var time = Instant.parse("2026-01-03T00:00:00Z").toEpochMilliseconds()
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(time)
    }
    private var directory = JournalAccess(
        session.accountId, session.deviceId, listOf(site), "2026-01-07T00:00:00Z", "d".repeat(64),
        listOf(RemoteSite(site, "Private greenhouse")), stockEnabled = true,
    )
    private var status = HttpStatusCode.OK
    private var uploadStatus = HttpStatusCode.Created
    private var firstAttachmentStatus: HttpStatusCode? = null
    private var retryAfter: String? = null
    private var repeatedReceipt: String? = null
    private var stockAccepted = false
    private var changes = """{"type":"upsert","id":"$event","site_id":"$site","title":"Server note","body":"Private details","occurred_at":"2026-01-02T18:00:00Z"}"""
    private val uploads = mutableListOf<NoteUpload>()
    private val add = JournalAction("add", site, "Local draft", "Sensitive text")

    private val plant = Uuid.random().toString()
    private var allowed = true
    private var revision = 3L
    private val photo = byteArrayOf(-1, -40, -1, 0, -1, -39)
    private val product = Uuid.random().toString()
    private val balance = Uuid.random().toString()
    private var careRights = true
    private var recipe = """{"validUntil":"2026-01-03T02:00:00Z","products":[{"id":"$product","name":"Secret feed","unit":"ml","dose":"2.50","balances":[{"id":"$balance","name":"Reserve"}]}]}"""
    private val interventions = mutableListOf<JsonObject>()
    private var interventionStatus = HttpStatusCode.OK
    private val sent = mutableListOf<String>()
    private val fileContent = "sensitive file data".repeat(18_000).encodeToByteArray()
    private val file = RemoteFile(
        Uuid.random().toString(), "../document.exe", "Protected report", fileContent.size,
        7, "text/plain", sha256(fileContent).toHexString(),
    )
    private var selectedFiles = listOf(file)
    private var fileRequests = 0
    private var interrupted = false
    private var ticketStatus = HttpStatusCode.OK
    private var nextDirectory: JournalAccess? = null
    private var searches = 0
    private var stockWrites = 0
    private val pages = mutableMapOf<Pair<String, Int>, String>()
    private var continuationStatus = HttpStatusCode.OK
    private val catalogFailures = mutableMapOf<String, HttpStatusCode>()

    // Each action opens a new connection and SQLite handle, just like reopening a native app.
    private suspend fun refresh(
        action: JournalAction? = null, media: MediaAction? = null, bytes: ByteArray? = null,
        stock: StockAction? = null,
    ): ConnectionState {
        val engine = MockEngine { request ->
            catalogFailures[request.url.encodedPath.substringAfterLast('/')]?.let { return@MockEngine respond("", it) }
            val number = request.url.parameters["page"]?.toInt() ?: 1
            pages[request.url.encodedPath.substringAfterLast('/') to number]?.let { data ->
                if (number > 1) assertEquals(directory.version, request.url.parameters["version"])
                return@MockEngine respond("""{"data":$data}""", if (number == 1) status else continuationStatus)
            }
            val download = selectedFiles.find { request.url.encodedPath == "/api/v1/native/offline-files/${it.id}" }
            if (download != null) fileRequests++
            when (request.url.encodedPath) {
                "/api/v1/native/offline-sites" -> respond("""{"data":${Json.encodeToString(directory)}}""", status)
                "/api/v1/native/offline-journal" -> {
                    nextDirectory?.let {
                        directory = it
                        nextDirectory = null
                        return@MockEngine respond("", HttpStatusCode.Conflict)
                    }
                    assertEquals(directory.version, request.url.parameters["version"])
                    respond("""{"data":{"changes":[$changes],"cursor":"next","hasMore":false}}""")
                }
                "/api/v1/native/journal-notes" -> {
                    uploads.add(Json.decodeFromString(request.body.toByteArray().decodeToString()))
                    val headers = retryAfter?.let { headersOf(HttpHeaders.RetryAfter, it) } ?: headersOf()
                    val receipt = repeatedReceipt ?: uploads.last().operationId
                    respond("""{"data":{"id":"$receipt"}}""", uploadStatus, headers)
                }
                "/api/v1/native/offline-stock" -> {
                    val row = StockBalance(balance, product, site, "Feed", "Reserve", revision, "ml", 100_000)
                    respond("""{"data":${Json.encodeToString(StockPage(listOf(row), false))}}""")
                }
                "/api/v1/native/offline-stock/$product" -> {
                    stockWrites++
                    if (stockAccepted) {
                        val input = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        val id = input.getValue("request_id").jsonPrimitive.content
                        val receipt = repeatedReceipt ?: id
                        respond("""{"data":{"id":"$receipt","requestId":"$id"}}""")
                    } else respond("", HttpStatusCode.Conflict)
                }
                "/api/v1/native/offline-plants" -> {
                    assertEquals(directory.version, request.url.parameters["version"])
                    respond("""{"data":{"plants":[{"id":"$plant","name":"Secret plant","location":["West"],"canPhotograph":$allowed,"canWater":$careRights,"canMaintain":$careRights,"waterLiters":"1.5","wateringRecipe":$recipe,"version":$revision}]}}""")
                }
                "/api/v1/native/offline-attachments/$plant" -> {
                    sent += request.body.toByteArray().decodeToString()
                    val gallery = "attachment-" !in sent.last()
                    val result = firstAttachmentStatus?.takeIf { sent.size == 1 } ?: uploadStatus
                    val receipt = repeatedReceipt ?: Uuid.random().toString()
                    respond("""{"data":{"gallery":$gallery,"id":"$receipt"}}""", result)
                }
                "/api/v1/native/offline-watering/$plant", "/api/v1/native/offline-maintenance/$plant" -> {
                    val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                    assertEquals(session.accountId, body.getValue("account_id").jsonPrimitive.content)
                    assertEquals(session.deviceId, body.getValue("device_id").jsonPrimitive.content)
                    assertEquals("type" in body, "offline-maintenance" in request.url.encodedPath)
                    interventions += body
                    respond("""{"data":{"id":"$plant"}}""", interventionStatus)
                }
                "/api/v1/native/offline-files" -> {
                    searches++
                    assertEquals("protected", request.url.parameters["search"])
                    respond("""{"data":[${Json.encodeToString(file)}]}""")
                }
                "/api/v1/native/offline-files/selection" -> {
                    val body = request.body.toByteArray().decodeToString()
                    if ("ticket" in body) {
                        assertEquals("""{"ticket":"private-receipt"}""", body)
                        respond("""{"data":{"valid":true}}""", ticketStatus)
                    } else {
                        assertEquals(Json.encodeToString(mapOf("ids" to selectedFiles.map { it.id })), body)
                        respond("""{"data":{"files":${Json.encodeToString(selectedFiles)},"ticket":"private-receipt","expiresAt":"2026-01-04T00:00:00Z"}}""")
                    }
                }
                "/api/v1/native/offline-files/${file.id}" -> when {
                    interrupted -> respond(fileContent.copyOf(TRANSFER_BLOCK + 5))
                    request.headers[HttpHeaders.Range] != null -> {
                        assertEquals("bytes=$TRANSFER_BLOCK-", request.headers[HttpHeaders.Range])
                        val range = "bytes $TRANSFER_BLOCK-${file.size - 1}/${file.size}"
                        respond(fileContent.copyOfRange(TRANSFER_BLOCK, file.size), HttpStatusCode.PartialContent, headersOf(
                            HttpHeaders.ContentRange to listOf(range),
                            HttpHeaders.ETag to listOf("\"${file.sha256}\""),
                        ))
                    }
                    else -> respond(fileContent)
                }
                else -> if (download != null) respond(fileContent) else error("Unexpected endpoint")
            }
        }
        engine.use {
            ServerSites(instanceOrigin(session.origin), engine, session, clock).use { server ->
                NativeProfile(server) { key ->
                    val path = key.directory(root.toString())
                    JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
                }.use { return it.refresh(action, media, bytes, stock) }
            }
        }
    }

    @Test fun livePanelsRequireAFreshGrantAndCannotSurviveRevocation() = runBlocking {
        var received = 0
        suspend fun panel(code: HttpStatusCode, query: RecordRequest.Workspace = RecordRequest.Workspace("serverHome")): RecordResult {
            MockEngine { request ->
                received++
                assertEquals("/api/v1/native/workspace", request.url.encodedPath)
                respond("""{"data":{"rows":[{"screen":"serverAccount","name":"Server only"}]}}""", code)
            }.use { engine ->
                ServerSites(instanceOrigin(session.origin), engine, session, clock).use { server ->
                    NativeProfile(server) { key ->
                        val path = key.directory(root.toString())
                        JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
                    }.use { return it.workspace(query) }
                }
            }
        }
        assertFalse(refresh().workspaceEnabled)
        assertEquals(403, panel(HttpStatusCode.OK).status)
        assertEquals(0, received)
        directory = directory.copy(workspaceEnabled = true)
        assertTrue(refresh().workspaceEnabled)
        assertEquals("Server only", panel(HttpStatusCode.OK).panel!!.rows.single().name)
        val conflict = panel(HttpStatusCode.Conflict)
        assertEquals("serverChanged", conflict.error)
        val chart = RecordRequest.Workspace("serverTrendWeek", id = "3b54ff0c-3381-4ad3-8485-97e9380ef2bb")
        assertEquals("serverReadingUnits", panel(HttpStatusCode.Conflict, chart).error)
        assertEquals("serverReportTooLarge", panel(HttpStatusCode(413, "Content Too Large"), chart).error)
        assertEquals(401, panel(HttpStatusCode.Unauthorized).status)
        assertEquals(403, panel(HttpStatusCode.OK).status)
        assertEquals(5, received)
        assertTrue(refresh().workspaceEnabled)
        time = Instant.parse(directory.expiresAt).toEpochMilliseconds()
        assertEquals(403, panel(HttpStatusCode.OK).status)
        assertEquals(5, received)
    }

    @Test fun readOnlyPlantFactsSurviveRestartWithoutGrantingCareOrCopyAccess() = runBlocking {
        val summary = """{"classification":"hybrid","triploid":true,"f1":false,"seedType":"regular","startedAt":1767398400000,"recent":[{"kind":"created","at":1767398400000}]}"""
        val row = """{"id":"$plant","name":"Window","strain":"Example","phase":"growth","phaseName":"Early growth","location":["West","Studio","Shelf"],"canPhotograph":false,"summary":$summary,"version":3}"""
        pages["offline-plants" to 1] = """{"plants":[$row]}"""
        val entry = refresh(media = MediaAction("gallery")).media!!.plants!!.single()
        assertFalse(entry.canCopy || entry.canAttach || entry.canWater || entry.canMaintain)
        assertEquals(listOf("plantReadOnly"), entry.accessLabels)
        val facts = entry.facts.associateBy { it.label }
        assertEquals("West › Studio › Shelf", facts.getValue("plantLocation").value)
        assertEquals("Example", facts.getValue("strain").value)
        assertEquals(listOf("trait_hybrid", "trait_triploid", "trait_regular"), facts.getValue("plantTraits").terms)
        assertEquals("Early growth", facts.getValue("currentStage").value)
        assertEquals(1767398400000L, facts.getValue("plantEvent_created").time)
        assertFalse("stageDue" in facts)
        status = HttpStatusCode.ServiceUnavailable
        assertEquals(entry.facts.map { it.label }, refresh().media!!.plants!!.single().facts.map { it.label })
        assertFalse(refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo).accepted)
        assertTrue(sent.isEmpty())
        status = HttpStatusCode.OK
        directory = directory.copy(version = "b".repeat(64))
        pages["offline-plants" to 1] = """{"plants":[]}"""
        assertTrue(refresh(media = MediaAction("gallery")).media!!.plants!!.isEmpty())
    }

    @Test fun connectedStagesAndDeadlinesAreScopedToTheAuthorizedSnapshot() = runBlocking {
        val deadline = time + 1000
        fun row(id: String, phase: String) = """{"id":"$id","name":"$phase","strain":"Example","phase":"$phase","phaseName":"Custom","canPhotograph":false,"summary":{"dueAt":$deadline},"version":3}"""
        val entries = listOf(row(plant, "growth"), row(product, "planned"), row(balance, "maturation"))
        pages["offline-plants" to 1] = """{"plants":[${entries.joinToString()}]}"""
        val visible = refresh(media = MediaAction("gallery")).media!!.plants!!
        assertEquals(listOf("active", "planned", "maturation"), visible.map { it.category })
        assertTrue(visible.all { !it.isStageDue && it.stageDueAt == deadline })
        assertEquals(listOf("connectedWeek", null, "connectedWeek"), visible.map { it.scheduleGroup })
        status = HttpStatusCode.ServiceUnavailable
        time = deadline
        val cached = refresh().media!!.plants!!
        assertEquals(setOf(plant, balance), cached.filter { it.isStageDue }.map { it.id }.toSet())
        assertTrue(cached.none { it.canAttach || it.canWater || it.canMaintain || it.canCopy })
        val wireRows = wire.decodeFromString<List<PhotoTarget>>(wire.encodeToString(cached))
        assertEquals(cached.map { it.isStageDue }, wireRows.map { it.isStageDue })
        assertEquals(listOf("filterStageDue", null, "filterStageDue"), wireRows.map { it.scheduleGroup })
        fun calendar(plants: List<PhotoTarget>) = connectedPlantPage(plants, "", "all", "name", 1, listOf(time, time + 1))
        assertEquals(listOf(2L), calendar(wireRows).dayCounts)
        status = HttpStatusCode.OK
        directory = directory.copy(version = "b".repeat(64))
        pages["offline-plants" to 1] = """{"plants":[]}"""
        val cleared = refresh(media = MediaAction("gallery")).media!!.plants!!
        assertTrue(cleared.isEmpty())
        assertFalse(calendar(cleared).hasCalendar)
    }

    @Test fun calendarUsesLocalDayBoundariesAndCountsBeforeDaySelectionAndPaging() {
        val hour = 3_600_000L
        val starts = listOf(time, time + 23 * hour, time + 47 * hour)
        fun row(label: String, due: Long?) = PhotoTarget(
            label, 1, label, category = "active", wateringDue = due == null,
            facts = if (due == null) emptyList() else listOf(PlantFact("stageDue", time = due)),
        ).visible(time)
        val rows = (1..21).map { row("Row $it", starts[1]) } + listOf(
            row("Before", time - 1), row("Start", time), row("Evening", starts[1] - 1),
            row("After", starts.last()), row("Water", null),
        )
        fun calendar(day: Int? = null, page: Int = 1, search: String = "", filter: String = "all") =
            connectedPlantPage(rows, search, filter, "name", page, starts, day)
        assertEquals(23, calendar().total)
        val selected = calendar(1, 2)
        assertEquals(listOf(2L, 21L), selected.dayCounts)
        assertEquals(21, selected.total)
        assertEquals(1, selected.items.size)
        assertEquals(listOf(0L, 21L), calendar(0, search = "row").dayCounts)
        assertEquals(listOf(1L, 0L), calendar(filter = "due").dayCounts)
        assertEquals("Water", calendar(0, filter = "watering").items.single().label)
        assertTrue(calendar(0, filter = "watering").dayCounts.isEmpty())
        assertEquals(rows.size, connectedPlantPage(rows, "", "all", "name", 1).total)
    }

    @Test fun schedulePartitionsRollingDeadlinesAndCountsWateringSeparatelyBeforePaging() {
        val week = 7L * 86_400_000
        fun plantAt(name: String, delta: Long?, water: Boolean = false) = PhotoTarget(
            name, 1, name, category = "active", canWater = water, wateringDue = water,
            facts = if (delta == null) emptyList() else listOf(PlantFact("stageDue", time = time + delta)),
        ).visible(time)
        val rows = (1..22).map { plantAt("Row $it", it.toLong()) } + listOf(
            plantAt("Edge due", 0), plantAt("Edge week", week, true), plantAt("Edge later", week + 1),
            plantAt("Edge water", null, true), plantAt("No deadline", null),
        )
        fun page(search: String, filter: String, page: Int = 1) = connectedPlantPage(rows, search, filter, "due", page)
        assertEquals(mapOf("filterStageDue" to 1, "connectedWeek" to 1, "connectedLater" to 1,
            "connectedWatering" to 2), page("Edge", "due").scheduleCounts)
        assertEquals(listOf("Edge due"), page("", "due").items.map { it.label })
        assertEquals(listOf("Row 21", "Row 22", "Edge week"), page("", "week", 2).items.map { it.label })
        assertEquals("Edge later", page("", "later").items.single().label)
        assertEquals(listOf("Edge week", "Edge water"), page("", "watering").items.map { it.label })
        assertEquals("connectedWeek", page("", "later").items.single().visible(time + 1).scheduleGroup)
        assertEquals(listOf(0, 0, 0, 0), page("unknown", "all").scheduleCounts.values.toList())
        assertTrue(connectedPlantPage(listOf(rows.last()), "", "all", "name", 1).scheduleCounts.isEmpty())
    }

    @Test fun connectedStageActionKeepsCustomTextAndTranslatesOnlyKnownTransitionsOffline() = runBlocking {
        val standard = """{"id":"start_maturation","target":"maturation","requiresHarvestWeight":true}"""
        val custom = """{"id":"route_b","name":"Choose path B","target":"holding","targetName":"Holding area"}"""
        fun row(id: String, action: String) = """{"id":"$id","name":"$id","strain":"A","phase":"curing","version":1,"canPhotograph":false,"summary":{"dueAt":$time,"nextAction":$action}}"""
        pages["offline-plants" to 1] = """{"plants":[${row(plant, standard)},${row(product, custom)}]}"""
        val loaded = refresh(media = MediaAction("gallery")).media!!.plants!!
        assertEquals(listOf("plantReadOnly"), loaded.first().accessLabels)
        status = HttpStatusCode.ServiceUnavailable
        val offline = refresh().media!!.plants!!.associate { it.id to it.facts.associateBy { fact -> fact.label } }
        val normal = offline.getValue(plant)
        assertEquals(listOf("plantEvent_start_maturation"), normal.getValue("nextStageAction").terms)
        assertEquals(listOf("maturation", "stageWeightRequired"), normal.getValue("nextStageTarget").terms)
        val alternate = offline.getValue(product)
        assertEquals("Choose path B", alternate.getValue("nextStageAction").value)
        assertEquals("Holding area", alternate.getValue("nextStageTarget").value)
        assertTrue(alternate.getValue("nextStageTarget").terms.isEmpty())
    }

    @Test fun transitionsRequireAnEligibleDeadlineAndNeverTreatServerTextAsATranslationKey() {
        val action = ScheduledTransition("custom", target = "flowering")
        fun facts(phase: String, transition: ScheduledTransition = action, mother: Boolean = false, due: Long? = time) =
            PlantSummary(mother = mother, dueAt = due, nextAction = transition)
                .facts(plant, "Rose", "A", emptyList(), phase, null).associateBy { it.label }
        assertEquals(listOf("stageTransition"), facts("growth").getValue("nextStageAction").terms)
        assertTrue("nextStageAction" !in facts("growth", mother = true))
        assertTrue("nextStageAction" !in facts("growth", due = null))
        assertTrue("nextStageAction" !in facts("planned"))
        assertFailsWith<SyncFailure> { facts("flowering") }
        assertFailsWith<SyncFailure> { facts("growth", ScheduledTransition("../title", target = "flowering")) }
        assertFailsWith<SyncFailure> { facts("growth", ScheduledTransition("move", "x".repeat(81), "flowering")) }
    }

    @Test fun queuedWateringMasksTheLastServerAlertWithoutHidingOtherPlantsOrChangingRights() = runBlocking {
        fun row(id: String, water: Boolean) = """{"id":"$id","name":"Twin","strain":"A","phase":"growth","version":$revision,"canPhotograph":false,"canMaintain":true,"canWater":$water,"wateringDue":true,"nextWithProducts":false,"summary":{}}"""
        pages["offline-plants" to 1] = """{"plants":[${row(plant, true)},${row(product, true)},${row(balance, false)}]}"""
        fun alerts(state: ConnectionState) = state.media!!.plants!!.filter { it.wateringDue }.map { it.id }
        val fresh = refresh(media = MediaAction("gallery"))
        fun hints(state: ConnectionState) = state.media!!.plants!!.mapNotNull { item ->
            item.facts.singleOrNull { it.label == "plannedWatering" }?.let { item.id to it.terms.single() }
        }
        assertEquals(listOf(plant, product), alerts(fresh))
        assertEquals(listOf(plant to "plantWithoutFertilizer", product to "plantWithoutFertilizer"), hints(fresh))
        status = HttpStatusCode.ServiceUnavailable
        val maintenance = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        assertEquals(listOf(plant, product), alerts(refresh(media = maintenance)))
        assertTrue(refresh(media = MediaAction("watering", plant, revision, liters = "1")).accepted)
        val offline = wire.decodeFromString<ConnectionState>(wire.encodeToString(refresh()))
        assertEquals(listOf(product), alerts(offline))
        val overview = offline.media!!.overview!!
        assertEquals(product, overview.priorities.single().id)
        assertEquals("1", overview.summary.single { it.label == "connectedWatering" }.value)
        assertEquals("2", overview.summary.single { it.label == "pending" }.value)
        assertEquals(listOf(product to "plantWithoutFertilizer"), hints(offline))
        assertTrue(offline.media.plants!!.first().canWater)
        assertEquals(2, offline.pending)
        status = HttpStatusCode.OK
        interventionStatus = HttpStatusCode.Conflict
        val conflict = refresh()
        assertEquals(listOf(product), alerts(conflict))
        val draft = conflict.media!!.careDrafts.single { it.kind == "watering" }
        assertTrue(draft.paused)
        val afterDiscard = refresh(media = MediaAction("discardCare", draft.id, attempts = draft.attempts))
        assertEquals(listOf(plant, product), alerts(afterDiscard))
        assertEquals(hints(fresh), hints(afterDiscard))
    }

    @Test fun connectedBrowserSearchesAllPagesAndOrdersOnlyMatchingPlants() {
        val rows = (1..45).map { n ->
            val facts = listOf(PlantFact("strain", if (n == 41) "Zinnia" else "Rose"),
                PlantFact("plantLocation", if (n == 45) "Attic" else "Hall")) +
                if (n % 2 == 0) listOf(PlantFact("stageDue", time = 46L - n)) else emptyList()
            PhotoTarget("key-$n", 1, "Plant ${n.toString().padStart(2, '0')}", facts = facts,
                category = if (n <= 5) "planned" else "active").visible(10)
        }.reversed()
        fun page(search: String = "", filter: String = "all", sort: String = "name", number: Int = 1) =
            connectedPlantPage(rows, search, filter, sort, number)
        assertEquals(PlantCounts(45, 40, 5, 5, 0, 0), page().counts)
        assertEquals(3, page().pages)
        assertEquals("key-21", page(number = 2).items.first().id)
        assertEquals(5, page(number = Int.MAX_VALUE).items.size)
        assertEquals("key-41", page("zINNia", number = 3).items.single().id)
        assertEquals("key-45", page("attic").items.single().id)
        assertEquals("key-7", page(" #KEY-7 ").items.single().id)
        assertEquals(44, page("rose", "planned").counts.total)
        assertEquals(0, page("attic", "planned").total)
        assertEquals("key-44", page(filter = "due", sort = "due").items.first().id)
        assertEquals("key-45", page(sort = "due", number = 3).items.last().id)
        assertTrue(page("not found").items.isEmpty())
    }

    @Test fun directoryBrowseSearchesBeforeFilteringAndKeepsOverlappingTraits() {
        val entries = (1..23).map { n ->
            CatalogStrain(
                "0195e88d-6500-7777-8222-" + n.toString().padStart(12, '0'), "Rose",
                classification = "hybrid", triploid = n == 22, f1 = n > 20,
                seedType = if (n == 22) "auto" else null,
                lineage = if (n > 20) "Alpine × Blue" else null,
            ).entry()
        }.reversed()
        val plants = List(12) { n -> PhotoTarget("$n", 1, "Rose", strainId = entries[if (n < 10) 1 else 2].id) }
        val strains = entries.withTotals(plants) { it.strainId }
        fun page(search: String = "", filter: String = "filterAll", byCount: Boolean = false, number: Int = 1) =
            connectedDirectoryPage(strains, false, search, filter, byCount, number)
        val second = page("rOse", number = Int.MAX_VALUE)
        assertEquals(2, second.pages)
        assertEquals(strains.take(3).reversed(), second.items)
        val auto = page("aLPINE", "trait_auto")
        assertEquals(strains[1], auto.items.single())
        assertEquals(3, auto.counts["trait_f1"])
        assertEquals(1, auto.counts["trait_triploid"])
        assertEquals(3, auto.counts["trait_hybrid"])
        assertEquals(2, auto.counts["catalogWithPlants"])
        assertEquals(1, auto.counts["catalogNoPlants"])
        assertEquals(21, page(filter = "catalogNoPlants").total)
        assertEquals(listOf(10, 2), page(filter = "catalogWithPlants", byCount = true).items.map { it.plantCount })
        assertEquals(strains.first(), page(" #${strains.first().id} ").items.single())
        assertEquals(0, page("Alpine", "trait_regular").total)
        assertTrue(page("missing").counts.values.all { it == 0 })
    }

    @Test fun nativeDirectoryCountsAcrossPagesAndDoesNotGrantImportAccess() = runBlocking {
        val record = """{"id":"$plant","name":"Example","strainId":"$product","locationId":"$site","version":1,"canPhotograph":false,"strain":"Sample","phase":"growth","summary":{}}"""
        val location = """{"id":"$site","type":"zone","code":"ABC","name":"West › Window"}"""
        val strain = """{"id":"$product","name":"Sample","lineage":"A × B","yieldPerM2":"450.50","triploid":true,"f1":true}"""
        val unavailable = """{"id":"${Uuid.random()}","version":1,"canPhotograph":false,"strainId":"$product","locationId":"$site"}"""
        pages["offline-plants" to 1] = """{"plants":[$record,$unavailable],"nextPage":2,"directory":{"locations":[$location],"strains":[]}}"""
        val other = record.replace(plant, Uuid.random().toString()).replace(site, Uuid.random().toString())
        pages["offline-plants" to 2] = """{"plants":[$other],"directory":{"locations":[],"strains":[$strain,{"id":"$balance","name":"Unused"}]}}"""
        val media = refresh(media = MediaAction("gallery")).media!!
        assertEquals(null, media.imports)
        val zones = connectedDirectoryPage(media.locations, true, "#abc", "catalogZone", false, 2)
        assertEquals(1, zones.page)
        assertEquals(2, media.plants!!.size)
        assertEquals(1, zones.items.single().plantCount)
        assertEquals("ABC", zones.items.single().reference)
        assertEquals(0, zones.counts["catalogRoom"])
        assertEquals(1, connectedDirectoryPage(media.locations, true, "window", "catalogWithPlants", false, 1).total)
        assertEquals(listOf(2, 0), media.strains.map { it.plantCount })
        assertEquals("2", media.overview!!.summary.single { it.label == "catalogPlants" }.value)
        assertEquals(listOf("trait_triploid", "trait_f1"), media.strains.first().facts.first { it.label == "plantTraits" }.terms)
        status = HttpStatusCode.ServiceUnavailable
        val cached = refresh().media!!
        assertEquals("A × B", cached.strains.first().facts.first { it.label == "catalogParents" }.value)
        val rows = cached.plants!!
        assertEquals(2, connectedPlantPage(rows, "", "all", "name", 1, strainId = product).total)
        assertEquals(plant, connectedPlantPage(rows, "", "all", "name", 1, locationId = site).items.single().id)
        assertNull(rows.single { it.id != plant }.locationId)
        assertTrue(rows.all { it.accessLabels == listOf("plantReadOnly") })
        status = HttpStatusCode.OK
        directory = directory.copy(version = "b".repeat(64))
        pages["offline-plants" to 1] = """{"plants":[]}"""
        val cleared = refresh(media = MediaAction("gallery")).media!!
        assertTrue(cleared.locations.isEmpty() && cleared.strains.isEmpty())
        assertNull(cleared.overview)
    }

    @Test fun dashboardCombinesReasonsAndLimitsOnlyThePreview() {
        fun target(id: Int, due: Long?, water: Boolean) = PhotoTarget(
            "$id", 1, "Twin", category = "active", wateringDue = water,
            facts = listOf(PlantFact("currentStage", "Custom"), PlantFact("stageDue", time = due)),
        ).visible(time)
        val rows = List(11) { target(it, time + it + 1, false) } +
            listOf(target(20, time, true), target(21, time - 1, false), target(22, null, true),
                target(23, time + 8L * 86_400_000, false))
        val result = rows.overview()!!
        assertEquals(listOf("21", "20", "22", "0"), result.priorities.take(4).map { it.id })
        assertEquals(listOf("connectedWatering"), result.priorities[1].reason.terms)
        assertEquals(10, result.priorities.size)
        assertEquals(4, result.remaining)
        val totals = result.summary.associate { it.label to it.value }
        assertEquals("15", totals["catalogPlants"])
        assertEquals("2", totals["filterStageDue"])
        assertEquals("11", totals["connectedWeek"])
        assertEquals("Custom · 15", totals["currentStage"])
        val oldLocation = DirectoryEntry("zone", "A", listOf(PlantFact("catalogKind"), PlantFact("catalogDirectPlants", "99")))
        val direct = listOf(oldLocation).withTotals(rows) { if (it.id == "21") "zone" else null }.single()
        assertEquals(1, direct.plantCount)
        assertEquals("1", direct.facts.single { it.label == "filterStageDue" }.value)
    }

    @Test fun linkedPlantsUseExactIdsBeforeSearchCalendarAndPagination() {
        val records = (0..22).map { index ->
            PhotoTarget(
                id = "ref-$index", version = 1, label = "Alba", category = "active",
                locationId = if (index < 21) site else balance,
                strainId = if (index == 22) null else product, wateringDue = index == 22,
                facts = listOf(PlantFact("stageDue", time = time)),
            ).visible(time)
        }
        val zone = connectedPlantPage(records, "", "all", "name", 2, listOf(time, time + 1), locationId = site)
        assertEquals(21L, zone.counts.total)
        assertEquals(0, zone.scheduleCounts["connectedWatering"])
        assertEquals(listOf(21L), zone.dayCounts)
        assertEquals(1, zone.items.size)
        assertEquals(22, connectedPlantPage(records, "alba", "due", "name", 1, strainId = product).total)
        assertEquals(0, connectedPlantPage(records, "#ref-22", "all", "name", 1, strainId = product).total)
        val removed = connectedPlantPage(records, "", "all", "name", 2, locationId = plant)
        assertTrue(removed.items.isEmpty() && !removed.hasCalendar && removed.scheduleCounts.isEmpty())
        assertEquals(1, removed.page)
        val skippedDay = connectedPlantPage(records, "", "all", "name", 1, listOf(time, time, time + 1))
        assertEquals(listOf(0L, 23L), skippedDay.dayCounts)
    }

    @Test fun connectedListsIncludeLaterAuthorizedSitesPlantsAndBalances() = runBlocking {
        val sites = directory.sites + List(50) { RemoteSite(Uuid.random().toString(), "Site $it") }
        val plants = List(101) { "0195e88d-6500-7777-8222-" + it.toString().padStart(12, '0') }
        val balances = List(101) { StockBalance(Uuid.random().toString(), product, site, "Feed", "Bin $it", 1, "ml", 1000) }
        for (page in 1..2) {
            val more = page == 1
            val subset = sites.chunked(50)[page - 1]
            val next = if (more) 2 else null
            pages["offline-sites" to page] = Json.encodeToString(directory.copy(
                sites = subset, journalSiteIds = subset.map { it.id }, truncated = more, nextPage = next,
                expiresAt = if (more) directory.expiresAt else "2026-01-03T01:01:00+01:00",
            ))
            val records = plants.chunked(100)[page - 1].joinToString(",") {
                """{"id":"$it","name":"Same name","canPhotograph":true,"version":1}"""
            }
            pages["offline-plants" to page] = """{"plants":[$records],"truncated":$more,"nextPage":$next}"""
            pages["offline-stock" to page] = Json.encodeToString(StockPage(balances.chunked(100)[page - 1], more, nextPage = next))
        }
        refresh(media = MediaAction("gallery"))
        val result = refresh(stock = StockAction("load"))
        assertEquals(sites.map { it.name }, result.sites)
        assertEquals(51, result.journal!!.targets.size)
        val targets = result.media!!.plants!!
        assertEquals(plants, targets.map { it.id })
        assertEquals(101, targets.distinctBy { it.label }.size)
        assertEquals(balances.map { it.id }, result.stock!!.balances!!.map { it.id })
        assertFalse(result.truncated || result.stock.truncated || result.media.truncated)

        status = HttpStatusCode.ServiceUnavailable
        time += 59_999
        assertEquals(51, refresh().journal!!.targets.size)
        time++
        val expired = refresh(add)
        assertNull(expired.journal)
        assertNull(expired.media)
        assertNull(expired.stock)
        assertFalse(expired.accepted)
        assertEquals(0, expired.pending)
    }

    @Test fun interruptedGalleryKeepsTheLastCompleteSnapshotUntilAccessChanges() = runBlocking {
        refresh(media = MediaAction("gallery"))
        val replacement = Uuid.random().toString()
        pages["offline-plants" to 1] = """{"plants":[{"id":"$replacement","name":"New","canPhotograph":true,"version":1}],"nextPage":2}"""
        pages["offline-plants" to 2] = """{"plants":[]}"""
        continuationStatus = HttpStatusCode.ServiceUnavailable
        assertEquals(plant, refresh().media!!.plants!!.single().id)
        continuationStatus = HttpStatusCode.Conflict
        assertEquals("accessDenied", refresh().error)
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().journal)
    }

    @Test fun oversizedPlantCatalogLeavesJournalAndStockUsableAndDropsTheOldGallery() = runBlocking {
        refresh(media = MediaAction("gallery"))
        refresh(stock = StockAction("load"))
        for (page in 1..MAX_CATALOG_PAGES) {
            pages["offline-plants" to page] = """{"plants":[],"nextPage":${page + 1}}"""
        }
        val result = refresh()
        assertNull(result.error)
        assertEquals("catalogTooLarge", result.issue)
        assertFalse(result.journal!!.offline)
        assertEquals(balance, result.stock!!.balances!!.single().id)
        assertNull(result.media!!.plants)
        status = HttpStatusCode.ServiceUnavailable
        assertTrue(refresh(add).accepted)
        assertNull(refresh().media!!.plants)
        status = HttpStatusCode.OK
        pages.clear()
        assertEquals(plant, refresh(media = MediaAction("gallery")).media!!.plants!!.single().id)
        assertEquals(1, uploads.size)
    }

    @Test fun oversizedStockIsOptionalButAnOversizedAccessDirectoryBlocksAllDownloads() = runBlocking {
        refresh(media = MediaAction("gallery"))
        refresh(stock = StockAction("load"))
        catalogFailures["offline-stock"] = HttpStatusCode.PayloadTooLarge
        val partial = refresh()
        assertEquals("catalogTooLarge", partial.issue)
        assertNull(partial.stock!!.balances)
        assertEquals(plant, partial.media!!.plants!!.single().id)

        catalogFailures.clear()
        assertEquals(balance, refresh(stock = StockAction("load")).stock!!.balances!!.single().id)
        catalogFailures["offline-sites"] = HttpStatusCode.PayloadTooLarge
        val blocked = refresh()
        assertEquals("catalogTooLarge", blocked.error)
        assertNull(blocked.journal)
        catalogFailures.clear()
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().media)
    }

    @Test fun unavailableStockDoesNotCancelFileSearchOrExport() = runBlocking {
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        refresh(stock = StockAction("load"))
        catalogFailures["offline-stock"] = HttpStatusCode.NotFound
        val found = refresh(media = MediaAction("findFiles", search = "protected"))
        assertEquals("stockUnavailable", found.issue)
        assertNull(found.stock!!.balances)
        assertEquals(file.id, found.media!!.results?.single()?.id)

        catalogFailures.clear()
        refresh(stock = StockAction("load"))
        catalogFailures["offline-stock"] = HttpStatusCode.Gone
        val result = refresh(media = MediaAction("export", file.id))
        assertEquals("stockUnavailable", result.issue)
        assertContentEquals(fileContent, Base64.decode(assertNotNull(result.media!!.export).content))
    }

    @Test fun unavailableFileChecksDoNotDelayQueuedPhotos() = runBlocking {
        refresh(media = MediaAction("gallery"))
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        status = HttpStatusCode.ServiceUnavailable
        val queued = refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo)
        assertEquals(1, queued.pending)

        status = HttpStatusCode.OK
        ticketStatus = HttpStatusCode.ServiceUnavailable
        val partial = refresh()
        assertTrue(partial.journal!!.offline)
        assertEquals(0, partial.pending)
        assertEquals(1, sent.size)
        ticketStatus = HttpStatusCode.OK
        assertFalse(refresh().journal!!.offline)
        assertEquals(1, sent.size)
    }

    @Test fun stockOutageStillChecksRevocationBeforeExport() = runBlocking {
        refresh(stock = StockAction("load"))
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        catalogFailures["offline-stock"] = HttpStatusCode.ServiceUnavailable
        ticketStatus = HttpStatusCode.Conflict
        val export = MediaAction("export", file.id)
        val revoked = refresh(media = export)
        assertNull(revoked.media!!.export)
        assertTrue(revoked.media.files.isEmpty())
        assertEquals(balance, revoked.stock!!.balances!!.single().id)
        assertEquals("fileUnavailable", revoked.issue)

        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh(media = export).media!!.export)
    }

    @Test fun temporaryGalleryOutageKeepsTheLastCopyAndChecksFileAccess() = runBlocking {
        refresh(media = MediaAction("gallery"))
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        val previous = time
        time += 60_000
        catalogFailures["offline-plants"] = HttpStatusCode.BadGateway
        val found = refresh(media = MediaAction("findFiles", search = "protected"))
        assertEquals(file.id, found.media!!.results?.single()?.id)
        assertEquals(plant, found.media.plants!!.single().id)
        assertTrue(found.journal!!.offline)
        assertEquals("serverUnavailable", found.issue)
        assertEquals(time, found.journal.lastSync)
        assertEquals(previous, found.media.catalogSyncedAt)
        assertEquals(previous + 86_400_000L, found.media.catalogExpiresAt)

        ticketStatus = HttpStatusCode.Forbidden
        val revoked = refresh()
        assertEquals("accessDenied", revoked.error)
        assertNull(revoked.media)
    }

    @Test fun journalOutageCannotHideRevokedFileAccess() = runBlocking {
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        catalogFailures["offline-journal"] = HttpStatusCode.ServiceUnavailable
        ticketStatus = HttpStatusCode.Conflict
        val current = refresh(media = MediaAction("export", file.id))
        assertTrue(current.journal!!.offline)
        assertTrue(current.media!!.files.isEmpty())
        assertNull(current.media.export)
    }

    @Test fun aJournalRetryUsesTheNewAccessGrantForFollowingCatalogs() = runBlocking {
        refresh(media = MediaAction("gallery"))
        nextDirectory = directory.copy(version = "b".repeat(64), stockEnabled = false)
        catalogFailures["offline-stock"] = HttpStatusCode.Forbidden
        val result = refresh(stock = StockAction("load"))
        assertNull(result.error)
        assertNull(result.stock)
        assertEquals(plant, result.media!!.plants!!.single().id)
        assertFalse(result.journal!!.offline)
    }

    @Test fun partialOutageDoesNotExtendOfflineStockLifetimeOrEnableTransfers() = runBlocking {
        pages["offline-stock" to 1] = Json.encodeToString(StockPage(
            listOf(StockBalance(balance, product, site, "Feed", "Reserve", revision, "ml", 100_000)),
            truncated = false, ledger = true,
        ))
        assertTrue(refresh(stock = StockAction("load")).stock!!.canCopy)
        catalogFailures["offline-stock"] = HttpStatusCode.ServiceUnavailable
        time += 86_399_999
        val cached = refresh().stock!!
        assertNotNull(cached.balances)
        assertFalse(cached.canCopy)
        time++
        assertNull(refresh().stock!!.balances)
    }

    @Test fun sessionDenialStopsTheReplacementSearch() = runBlocking {
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        ticketStatus = HttpStatusCode.Forbidden
        val refused = refresh(media = MediaAction("findFiles", search = "protected"))
        assertEquals("accessDenied", refused.error)
        assertNull(refused.media)
        assertEquals(0, searches)
    }

    @Test fun expiredSelectionDoesNotSwallowTheFirstReplacementSearch() = runBlocking {
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        ticketStatus = HttpStatusCode.Gone
        val found = refresh(media = MediaAction("findFiles", search = "protected"))
        assertEquals("fileUnavailable", found.issue)
        assertTrue(found.media!!.files.isEmpty())
        assertEquals(file.id, found.media.results?.single()?.id)
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh(media = MediaAction("export", file.id)).media!!.export)
    }

    @Test fun missingGalleryCannotPreventFileRevocation() = runBlocking {
        refresh(media = MediaAction("gallery"))
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        catalogFailures["offline-plants"] = HttpStatusCode.NotFound
        val export = MediaAction("export", file.id)
        val allowed = refresh(media = export)
        assertEquals("plantsUnavailable", allowed.issue)
        assertNotNull(allowed.media!!.export)
        assertNull(allowed.media.plants)

        catalogFailures.clear()
        refresh(media = MediaAction("gallery"))
        catalogFailures["offline-plants"] = HttpStatusCode.NotFound
        ticketStatus = HttpStatusCode.Conflict
        val revoked = refresh(media = export)
        assertNull(revoked.media!!.export)
        assertTrue(revoked.media.files.isEmpty())
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh(media = export).media!!.export)
    }

    @Test fun deniedStockAccessBlocksPreviouslyDownloadedFiles() = runBlocking {
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        refresh(stock = StockAction("load"))
        catalogFailures["offline-stock"] = HttpStatusCode.Forbidden
        val export = MediaAction("export", file.id)
        val blocked = refresh(media = export)
        assertEquals("accessDenied", blocked.error)
        assertNull(blocked.media)
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh(media = export).media)
    }

    @Test fun shorterGrantInvalidatesEarlierCopiesEvenWhenTheDirectoryVersionIsUnchanged() = runBlocking {
        assertNotNull(refresh(media = MediaAction("gallery")).media)
        directory = directory.copy(
            sites = directory.sites + List(49) { RemoteSite(Uuid.random().toString(), "Site $it") },
            expiresAt = "2026-01-03T00:01:00Z", truncated = true, nextPage = 2,
        )
        pages["offline-sites" to 2] = "{}"
        continuationStatus = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().journal)
        status = HttpStatusCode.ServiceUnavailable
        time += 60_000
        assertNull(refresh().media)
    }

    @Test fun aNewDirectoryInvalidatesOldDownloadsEvenIfItsSecondPageIsUnavailable() = runBlocking {
        refresh(media = MediaAction("gallery"))
        val restricted = directory.copy(
            version = "e".repeat(64), sites = List(50) { RemoteSite(Uuid.random().toString(), "New $it") },
            journalSiteIds = emptyList(), truncated = true, nextPage = 2,
        )
        directory = restricted
        pages["offline-sites" to 2] = "{}"
        continuationStatus = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().journal)
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().media)
    }

    @Test fun invalidCatalogContinuationCannotLoopOrRepeatAPlant() = runBlocking {
        pages["offline-plants" to 1] = """{"plants":[],"nextPage":1}"""
        assertEquals("invalidServerResponse", refresh(media = MediaAction("gallery")).error)
        val row = """{"id":"$plant","name":"One","canPhotograph":true,"version":1}"""
        pages["offline-plants" to 1] = """{"plants":[$row],"nextPage":2}"""
        pages["offline-plants" to 2] = """{"plants":[$row]}"""
        assertEquals("invalidServerResponse", refresh(media = MediaAction("gallery")).error)
    }

    @Test fun duplicateNoteReceiptKeepsTheSecondDraftAndItsIdentifier() = runBlocking {
        refresh()
        repeatedReceipt = event
        assertEquals(0, refresh(add).pending)
        val duplicate = refresh(JournalAction("add", site, "Second", "Keep this note"))
        val draft = duplicate.journal!!.drafts.single()
        assertTrue(draft.paused)
        assertEquals("receiptConflict", draft.error)
        assertEquals("Keep this note", draft.body)
        repeatedReceipt = null
        assertEquals(0, refresh(JournalAction("retry", id = draft.id, attempts = draft.attempts)).pending)
        assertEquals(uploads[1], uploads[2])
    }

    @Test fun conflictingCareAttachmentDoesNotSendTheActionOrLoseItsFile() = runBlocking {
        refresh(media = MediaAction("gallery"))
        val action = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        repeatedReceipt = event
        assertEquals(0, refresh(media = action, bytes = photo).pending)
        val pdf = "%PDF-1.4\nprivate report\n%%EOF".encodeToByteArray()
        val conflict = refresh(media = action, bytes = pdf)
        assertEquals(1, interventions.size)
        val draft = conflict.media!!.careDrafts.single()
        assertTrue(draft.paused)
        assertEquals("receiptConflict", draft.error)
        assertEquals(1, refresh().pending)
        assertEquals(2, sent.size)
        repeatedReceipt = null
        assertEquals(0, refresh(media = MediaAction("retryCare", draft.id, revision, draft.attempts)).pending)
        assertEquals(3, sent.size)
        assertTrue("private report" in sent.last() && draft.id in sent.last())
        assertEquals(2, interventions.size)
        assertEquals(draft.id, interventions.last().getValue("attachment_id").jsonPrimitive.content)
    }

    @Test fun galleryReceiptCannotConfirmAnInterventionAttachment() = runBlocking {
        refresh(media = MediaAction("gallery"))
        repeatedReceipt = event
        assertEquals(0, refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo).pending)
        val action = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        val conflict = refresh(media = action, bytes = photo)
        assertTrue(interventions.isEmpty())
        assertEquals("receiptConflict", conflict.media!!.careDrafts.single().error)
    }

    @Test fun attachedFileCannotConfirmAGalleryPhotoWhileTheActionIsPending() = runBlocking {
        refresh(media = MediaAction("gallery"))
        repeatedReceipt = event
        interventionStatus = HttpStatusCode.Conflict
        val action = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        val original = refresh(media = action, bytes = photo).media!!.careDrafts.single()
        val conflict = refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo)
        assertEquals(2, conflict.pending)
        val media = conflict.media!!
        assertEquals("receiptConflict", media.uploads.single().error)
        assertEquals(original.id, media.careDrafts.single().id)
        interventionStatus = HttpStatusCode.OK
        assertEquals(1, refresh(media = MediaAction("retryCare", original.id, revision, original.attempts)).pending)
        assertEquals(2, sent.size)
    }

    @Test fun duplicatePhotoReceiptPreservesTheBytesUntilConfirmation() = runBlocking {
        refresh(media = MediaAction("gallery"))
        val action = MediaAction("addPhoto", plant, revision)
        repeatedReceipt = event
        assertEquals(0, refresh(media = action, bytes = photo).pending)
        val draft = refresh(media = action, bytes = photo).media!!.uploads.single()
        assertTrue(draft.paused)
        assertEquals("receiptConflict", draft.error)
        repeatedReceipt = null
        assertEquals(0, refresh(media = MediaAction("retryPhoto", draft.id, revision, draft.attempts)).pending)
        assertEquals(3, sent.size)
        assertTrue(draft.id in sent.last())
    }

    @Test fun duplicateStockReceiptPreservesTheUnconfirmedMovement() = runBlocking {
        refresh(stock = StockAction("load"))
        stockAccepted = true
        repeatedReceipt = event
        assertEquals(0, refresh(stock = StockAction("receipt", balance, revision, "5")).pending)
        val draft = refresh(stock = StockAction("issue", balance, revision, "2")).stock!!.drafts.single()
        assertTrue(draft.paused)
        assertEquals("receiptConflict", draft.error)
        assertEquals("2", draft.quantity)
        repeatedReceipt = null
        assertEquals(0, refresh(stock = StockAction("retry", draft.id, revision, attempts = draft.attempts)).pending)
        assertEquals(3, stockWrites)
    }

    @Test fun oversizedPhotoOnlyPausesThatUploadAndKeepsTheNextReceipt() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        val addPhoto = MediaAction("addPhoto", plant, revision)
        val first = refresh(media = addPhoto, bytes = photo).media!!.uploads.single()
        val second = refresh(media = addPhoto, bytes = photo).media!!.uploads.single { it.id != first.id }
        status = HttpStatusCode.OK
        firstAttachmentStatus = HttpStatusCode.PayloadTooLarge
        val result = refresh()
        assertEquals(1, result.pending)
        assertNull(result.issue)
        val blocked = result.media!!.uploads.single()
        assertEquals(first.id, blocked.id)
        assertEquals("uploadTooLarge", blocked.error)
        assertTrue(blocked.paused)
        assertTrue(second.id in sent.last())
        assertEquals(0, refresh(media = MediaAction("retryPhoto", blocked.id, revision, blocked.attempts)).pending)
        assertEquals(3, sent.size)
        assertTrue(first.id in sent.last())
    }

    @Test fun rejectedAttachmentDoesNotBlockTheNextIntervention() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        val action = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        val first = refresh(media = action, bytes = photo).media!!.careDrafts.single()
        val next = refresh(media = action).media!!.careDrafts.single { it.id != first.id }
        firstAttachmentStatus = HttpStatusCode.UnsupportedMediaType
        status = HttpStatusCode.OK
        val result = refresh()
        assertNull(result.error)
        val draft = result.media!!.careDrafts.single()
        assertTrue(draft.paused && draft.attached)
        assertEquals("uploadUnsupported", draft.error)
        assertEquals(first.id, draft.id)
        assertEquals(next.id, interventions.single().getValue("request_id").jsonPrimitive.content)
    }

    @Test fun losingTheSessionDuringAnUploadStopsTheEntireBatch() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        val action = MediaAction("addPhoto", plant, revision)
        repeat(2) { refresh(media = action, bytes = photo) }
        firstAttachmentStatus = HttpStatusCode.Forbidden
        status = HttpStatusCode.OK
        val denied = refresh()
        assertEquals("accessDenied", denied.error)
        assertNull(denied.media)
        assertEquals(2, denied.pending)
        val restored = refresh(media = MediaAction("gallery")).media!!
        assertEquals(2, restored.uploads.size)
        assertTrue(restored.uploads.all { it.paused && it.error == "accessDenied" })
        assertEquals(1, sent.size)
    }

    @Test fun rateLimitRespectsTheServerDelayAcrossReopeningForTheWholeBatch() = runBlocking {
        refresh()
        status = HttpStatusCode.ServiceUnavailable
        refresh(add)
        refresh(JournalAction("add", site, "Next", "Later"))
        status = HttpStatusCode.OK
        uploadStatus = HttpStatusCode.TooManyRequests
        retryAfter = "120"
        val delayed = refresh().journal!!.drafts
        assertEquals(2, delayed.size)
        assertTrue(delayed.all { it.retryAt == time + 120_000 && it.error == "rateLimited" })
        uploadStatus = HttpStatusCode.Created
        time += 119_999
        assertEquals(2, refresh().pending)
        assertEquals(1, uploads.size)
        time++
        assertEquals(0, refresh().pending)
        assertEquals(listOf(delayed[0].id, delayed[0].id, delayed[1].id), uploads.map { it.operationId })
    }

    @Test fun temporaryOutageRespectsAnHttpDateWithoutShorteningLocalBackoff() = runBlocking {
        refresh()
        uploadStatus = HttpStatusCode.ServiceUnavailable
        retryAfter = "Sat, 03 Jan 2026 00:01:30 GMT"
        assertEquals(time + 90_000, refresh(add).journal!!.drafts.single().retryAt)
        time += 90_000
        retryAfter = "1"
        assertEquals(time + 30_000, refresh().journal!!.drafts.single().retryAt)
        time += 30_000
        retryAfter = "not a delay"
        assertEquals(time + 60_000, refresh().journal!!.drafts.single().retryAt)
        time += 60_000
        retryAfter = Long.MAX_VALUE.toString()
        assertEquals(time + 86_400_000, refresh().journal!!.drafts.single().retryAt)
    }

    @Test fun revokedSiteDuringBackoffRequiresConfirmationEvenAfterAccessReturns() = runBlocking {
        refresh()
        uploadStatus = HttpStatusCode.ServiceUnavailable
        val delayed = refresh(add).journal!!.drafts.single()
        assertNotNull(delayed.retryAt)
        val original = directory
        directory = directory.copy(journalSiteIds = emptyList(), version = "b".repeat(64))
        changes = ""
        val hidden = refresh().journal!!.drafts.single()
        assertNull(hidden.site)
        assertEquals("", hidden.body)

        directory = original
        time += 16_000
        uploadStatus = HttpStatusCode.Created
        val restored = refresh()
        assertEquals(1, uploads.size)
        val draft = restored.journal!!.drafts.single()
        assertTrue(draft.paused)
        assertNull(draft.retryAt)
        assertEquals("siteUnavailable", draft.error)
        assertEquals(0, refresh(JournalAction("retry", id = draft.id, attempts = draft.attempts)).pending)
        assertEquals(listOf(delayed.id, delayed.id), uploads.map { it.operationId })
    }

    @Test fun lossOfOneSiteDoesNotPauseOtherNotesOrResetTheirRetryDelay() = runBlocking {
        val other = Uuid.random().toString()
        directory = directory.copy(
            sites = directory.sites + RemoteSite(other, "Another site"),
            journalSiteIds = listOf(site, other),
        )
        refresh()
        status = HttpStatusCode.ServiceUnavailable
        refresh(add)
        refresh(JournalAction("add", other, "Second", "Other note"))
        status = HttpStatusCode.OK
        uploadStatus = HttpStatusCode.ServiceUnavailable
        val delayed = refresh().journal!!.drafts.single { it.site == "Another site" }
        assertNotNull(delayed.retryAt)
        directory = directory.copy(journalSiteIds = listOf(other), version = "b".repeat(64))
        changes = ""
        uploadStatus = HttpStatusCode.Created
        time += 14_999
        val pending = refresh().journal!!.drafts
        assertTrue(pending.single { it.site == null }.paused)
        assertEquals(delayed.retryAt, pending.single { it.id == delayed.id }.retryAt)
        assertEquals(1, uploads.size)
        time++
        assertEquals(1, refresh().pending)
        assertEquals(listOf(site, other), uploads.map { it.siteId })
    }

    @Test fun stockRevocationPausesMovementsEvenWhenJournalRefreshFails() = runBlocking {
        refresh(stock = StockAction("load"))
        status = HttpStatusCode.ServiceUnavailable
        assertTrue(refresh(stock = StockAction("issue", balance, revision, "5")).accepted)
        status = HttpStatusCode.OK
        val original = directory
        directory = directory.copy(stockEnabled = false, version = "b".repeat(64))
        catalogFailures["offline-journal"] = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().journal)
        directory = original
        catalogFailures.clear()
        val movement = refresh().stock!!.drafts.single()
        assertEquals(0, stockWrites)
        assertTrue(movement.paused)
        assertEquals("accessDenied", movement.error)
        assertEquals("5", movement.quantity)
    }

    @Test fun firstDirectoryPageRevokesStockEvenWhenTheRemainingSitesCannotLoad() = runBlocking {
        refresh(stock = StockAction("load"))
        status = HttpStatusCode.ServiceUnavailable
        refresh(stock = StockAction("issue", balance, revision, "5"))
        status = HttpStatusCode.OK
        val original = directory
        directory = directory.copy(
            sites = directory.sites + List(49) { RemoteSite(Uuid.random().toString(), "Site $it") },
            stockEnabled = false, version = "b".repeat(64), truncated = true, nextPage = 2,
        )
        pages["offline-sites" to 2] = "{}"
        continuationStatus = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().stock)
        directory = original
        val restored = refresh().stock!!.drafts.single()
        assertEquals(0, stockWrites)
        assertTrue(restored.paused)
        assertEquals("accessDenied", restored.error)
    }

    @Test fun photoRevocationDuringBackoffSurvivesReopeningAndRestoredAccess() = runBlocking {
        refresh(media = MediaAction("gallery"))
        uploadStatus = HttpStatusCode.ServiceUnavailable
        val delayed = refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo).media!!.uploads.single()
        assertNotNull(delayed.retryAt)
        allowed = false
        assertNull(refresh().media!!.uploads.single().label)
        allowed = true
        time += 16_000
        uploadStatus = HttpStatusCode.Created
        val restored = refresh()
        assertEquals(1, sent.size)
        val draft = restored.media!!.uploads.single()
        assertTrue(draft.paused)
        assertNull(draft.retryAt)
        assertEquals(0, refresh(media = MediaAction("retryPhoto", draft.id, revision, draft.attempts)).pending)
        assertEquals(2, sent.size)
        assertTrue(sent.all { delayed.id in it })
    }

    @Test fun failedPhotoUploadCannotPostponeARevokedCareDecision() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo)
        refresh(media = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection"))
        status = HttpStatusCode.OK
        uploadStatus = HttpStatusCode.ServiceUnavailable
        careRights = false
        val pending = refresh().media!!
        assertNotNull(pending.uploads.single().retryAt)
        assertTrue(pending.careDrafts.single().paused)
        assertNull(pending.careDrafts.single().detail)
        careRights = true
        uploadStatus = HttpStatusCode.Created
        time += 16_000
        assertEquals(1, refresh().pending)
        assertTrue(interventions.isEmpty())
        assertEquals(2, sent.size)
    }

    @Test fun revokedCareDuringBackoffKeepsTheAttachmentForConfirmedRetry() = runBlocking {
        refresh(media = MediaAction("gallery"))
        interventionStatus = HttpStatusCode.ServiceUnavailable
        val action = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        val delayed = refresh(media = action, bytes = photo).media!!.careDrafts.single()
        assertNotNull(delayed.retryAt)
        careRights = false
        assertNull(refresh().media!!.careDrafts.single().detail)
        careRights = true
        interventionStatus = HttpStatusCode.OK
        time += 16_000
        val restored = refresh()
        assertEquals(1, interventions.size)
        val draft = restored.media!!.careDrafts.single()
        assertTrue(draft.paused)
        assertNull(draft.retryAt)
        assertEquals(0, refresh(media = MediaAction("retryCare", draft.id, revision, draft.attempts)).pending)
        assertEquals(1, sent.size)
        assertEquals(2, interventions.size)
        assertEquals(interventions.first(), interventions.last())
    }

    @Test fun onlyAuthorizedDraftsForTheExactPlantContributeToItsStatus() = runBlocking {
        val other = Uuid.random().toString()
        fun row(id: String) = """{"id":"$id","name":"Twin","version":$revision,"canCopy":true,"canPhotograph":true,"canMaintain":true}"""
        pages["offline-plants" to 1] = """{"plants":[${row(plant)},${row(other)}]}"""
        assertNull(refresh().media!!.catalogSyncedAt)
        val online = refresh(media = MediaAction("gallery")).media!!.plants!!
        assertTrue(online.all { "plantAccessCopy" in it.accessLabels })
        status = HttpStatusCode.ServiceUnavailable
        assertTrue(refresh(add).accepted)
        assertTrue(refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo).accepted)
        val action = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        assertTrue(refresh(media = action, bytes = photo).accepted)
        val profile = wire.decodeFromString<ConnectionState>(wire.encodeToString(refresh()))
        assertEquals(3, profile.pending)
        assertEquals(mapOf("pendingNotes" to 1, "pendingPhotos" to 1, "pendingCare" to 1), profile.pendingBreakdown)
        val plants = profile.media!!.plants!!
        assertEquals(listOf(plant, other), plants.map { it.id })
        assertEquals(listOf(2, 0), plants.map { it.pendingCount })
        assertTrue(plants.all { it.pausedCount == 0 && it.accessLabels == listOf("maintenance", "attach") })
        assertEquals(2, refresh().media!!.plants!!.first().pendingCount)
    }

    @Test fun offlineStatusKeepsTheCombinedCountUntilEachConflictIsResolved() = runBlocking {
        refresh(media = MediaAction("gallery"))
        refresh(stock = StockAction("load"))
        status = HttpStatusCode.ServiceUnavailable
        val care = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        assertTrue(refresh(media = care, bytes = photo).accepted)
        assertTrue(refresh(stock = StockAction("issue", balance, revision, "5")).accepted)

        val reopened = refresh()
        assertTrue(reopened.journal!!.offline)
        assertEquals("serverUnavailable", reopened.issue)
        assertEquals(2, reopened.pending)
        assertTrue(reopened.media!!.careDrafts.single().attached)
        assertEquals(mapOf("pendingCare" to 1, "pendingStock" to 1), reopened.pendingBreakdown)
        assertEquals(1, reopened.media.plants!!.single().pendingCount)
        assertEquals("5", reopened.stock!!.drafts.single().quantity)

        revision++
        status = HttpStatusCode.OK
        interventionStatus = HttpStatusCode.Conflict
        val blocked = refresh()
        assertEquals(2, blocked.pending)
        val movement = blocked.stock!!.drafts.single()
        assertEquals("stockChanged", movement.error)
        val remaining = refresh(stock = StockAction("discard", movement.id, attempts = movement.attempts))
        assertEquals(1, remaining.pending)
        val draft = remaining.media!!.careDrafts.single()
        assertEquals("careChanged", draft.error)
        assertEquals(1, remaining.media.plants!!.single().pausedCount)
        interventionStatus = HttpStatusCode.OK
        val resolved = refresh(media = MediaAction("retryCare", draft.id, draft.version, draft.attempts))
        assertEquals(0, resolved.pending)
        assertTrue(resolved.pendingBreakdown.isEmpty())
        assertEquals(0, resolved.media!!.plants!!.single().pendingCount)
        assertEquals(1, sent.size)
    }

    @Test fun wateringWithAttachmentReplaysOnlyTheOriginalActionAfterALostReceipt() = runBlocking {
        val target = refresh(media = MediaAction("gallery")).media!!.plants!!.single()
        assertEquals("1.5", target.waterLiters)
        assertEquals("2.50", target.products.single().dose)
        status = HttpStatusCode.ServiceUnavailable
        val pdf = ("%PDF-1.4\nprivate report" + "x".repeat(TRANSFER_BLOCK)).encodeToByteArray()
        val water = MediaAction(
            "watering", plant, revision, liters = "1,50", comment = "Private comment",
            products = listOf(CareDose(product, balance, "2,75")),
        )
        val queued = refresh(media = water, bytes = pdf)
        assertTrue(queued.accepted)
        assertEquals(1, queued.pending)
        val id = queued.media!!.careDrafts.single().id
        val disk = root.toFile().walkTopDown().filter { it.isFile }.joinToString { it.readText(Charsets.ISO_8859_1) }
        for (text in listOf("private report", "Secret feed", "Private comment")) assertFalse(text in disk)
        status = HttpStatusCode.OK
        time += 60_000
        interventionStatus = HttpStatusCode.ServiceUnavailable
        assertEquals(1, refresh().pending)
        assertTrue("application/pdf" in sent.single() && id in sent.single() && "private report" in sent.single())
        val first = interventions.single()
        assertEquals(id, first.getValue("request_id").jsonPrimitive.content)
        assertEquals(id, first.getValue("attachment_id").jsonPrimitive.content)
        assertEquals("2026-01-03T00:00:00Z", first.getValue("occurred_at").jsonPrimitive.content)
        assertEquals("1.5", first.getValue("water_liters").jsonPrimitive.content)
        assertEquals("true", first.getValue("with_products").jsonPrimitive.content)
        assertEquals(
            Json.parseToJsonElement("""{"inventory_item_id":"$product","balance_id":"$balance","dose_per_liter":"2.75","unit":"ml"}"""),
            first.getValue("fertilizers").jsonArray.single(),
        )
        revision++
        recipe = "null"
        interventionStatus = HttpStatusCode.OK
        assertEquals(1, refresh().pending)
        assertEquals(1, interventions.size)
        time += 16_000
        assertEquals(0, refresh().pending)
        assertEquals(listOf(first, first), interventions)
        assertEquals(1, sent.size)
    }

    @Test fun maintenanceNeedsAnExplicitRetryOnVersionConflictAndDoesNotUploadTheFileTwice() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        val action = MediaAction("maintenance", plant, revision, maintenanceType = "  Inspection  ")
        assertEquals("careFileHint", refresh(media = action, bytes = byteArrayOf(1)).issue)
        assertTrue(refresh(media = action, bytes = photo).accepted)
        revision++
        status = HttpStatusCode.OK
        interventionStatus = HttpStatusCode.Conflict
        val draft = refresh().media!!.careDrafts.single()
        assertTrue(draft.paused)
        assertEquals("careChanged", draft.error)
        assertEquals("Inspection", interventions.single().getValue("type").jsonPrimitive.content)
        assertFalse("with_products" in interventions.single())
        val retry = MediaAction("retryCare", draft.id, draft.version, draft.attempts)
        assertEquals("careUnavailable", refresh(media = MediaAction("retryCare", draft.id, 3, draft.attempts)).issue)
        interventionStatus = HttpStatusCode.OK
        assertEquals(0, refresh(media = retry).pending)
        assertEquals(1, sent.size)
        assertEquals(2, interventions.size)
        assertEquals(interventions.first() - "version", interventions.last() - "version")
        assertEquals("4", interventions.last().getValue("version").jsonPrimitive.content)
        assertEquals("draftChanged", refresh(media = retry).issue)
    }

    @Test fun noImplicitFertilizersAndNoExpiredOrUnknownStockChoices() = runBlocking {
        allowed = false
        refresh(media = MediaAction("gallery"))
        val dose = CareDose(product, balance, "1")
        fun water(vararg choices: CareDose) = MediaAction("watering", plant, revision, liters = "2", products = choices.toList())
        assertEquals("careInvalid", refresh(media = water(dose, dose)).issue)
        assertEquals("careUnavailable", refresh(media = water(CareDose(product, site, "1"))).issue)
        assertEquals("careUnavailable", refresh(media = water(), bytes = photo).issue)
        assertEquals("invalidQuantity", refresh(media = water(CareDose(product, balance, "0"))).issue)
        time += 7_200_000
        val expired = refresh(media = water(dose))
        assertEquals("careUnavailable", expired.issue)
        assertTrue(expired.media!!.plants!!.single().products.isEmpty())
        assertTrue(refresh(media = water()).accepted)
        assertEquals("false", interventions.single().getValue("with_products").jsonPrimitive.content)
        assertFalse("fertilizers" in interventions.single() || "attachment_id" in interventions.single())
    }

    @Test fun lossOfCarePermissionHidesDraftDetailsAndPreventsFileUpload() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        assertTrue(refresh(media = MediaAction("maintenance", plant, revision, maintenanceType = "Private"), bytes = photo).accepted)
        careRights = false
        status = HttpStatusCode.OK
        val restricted = refresh()
        assertEquals(mapOf("pendingCare" to 1), restricted.pendingBreakdown)
        val target = restricted.media!!.plants!!.single()
        assertEquals(listOf("attach"), target.accessLabels)
        assertEquals(0, target.pendingCount)
        assertEquals(0, target.pausedCount)
        val draft = restricted.media.careDrafts.single()
        assertTrue(draft.paused)
        assertNull(draft.detail)
        assertNull(draft.version)
        assertNull(draft.label)
        assertTrue(sent.isEmpty() && interventions.isEmpty())
        assertEquals(0, refresh(media = MediaAction("discardCare", draft.id, attempts = draft.attempts)).pending)
    }

    @Test fun storageScopeChangePausesWateringBeforeUploadingAnyBytes() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        val action = MediaAction("watering", plant, revision, liters = "1", products = listOf(CareDose(product, balance, "1")))
        assertTrue(refresh(media = action, bytes = photo).accepted)
        directory = directory.copy(version = "a".repeat(64))
        recipe = recipe.replace(balance, Uuid.random().toString())
        status = HttpStatusCode.OK
        val paused = refresh().media!!.careDrafts.single()
        assertTrue(paused.paused)
        assertNull(paused.detail)
        assertNull(paused.version)
        assertEquals("careUnavailable", refresh(media = MediaAction("retryCare", paused.id, revision, paused.attempts)).issue)
        assertTrue(sent.isEmpty() && interventions.isEmpty())
    }

    @Test fun careFilesShareTheGalleryQuotaAndCorruptionNeverSendsAPartialAction() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        val image = photo.copyOf(TRANSFER_LIMIT).also {
            it[it.lastIndex - 1] = -1
            it[it.lastIndex] = -39
        }
        val maintenance = MediaAction("maintenance", plant, revision, maintenanceType = "Inspection")
        val gallery = MediaAction("addPhoto", plant, revision)
        assertTrue(refresh(media = gallery, bytes = image).accepted)
        assertTrue(refresh(media = maintenance, bytes = image).accepted)
        assertEquals("queueFull", refresh(media = gallery, bytes = photo).issue)
        assertEquals("queueFull", refresh(media = maintenance, bytes = photo).issue)
        val file = root.toFile().walkTopDown().single { it.name == "profile.sqlite" }
        DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().use { it.executeUpdate("DELETE FROM care_block") }
        }
        status = HttpStatusCode.OK
        val paused = refresh().media!!.careDrafts.single()
        assertTrue(paused.paused)
        assertEquals("careDamaged", paused.error)
        assertNull(paused.version)
        assertTrue(interventions.isEmpty())
        assertEquals(1, sent.size)
        assertEquals(0, refresh(media = MediaAction("discardCare", paused.id, attempts = paused.attempts)).pending)
    }

    @Test fun damagedPhotosPauseWithoutBlockingOtherUploadsOrOfferingAnImpossibleRetry() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        val add = MediaAction("addPhoto", plant, revision)
        val large = photo.copyOf(TRANSFER_BLOCK + 2).also { photo.copyInto(it, TRANSFER_BLOCK, photo.size - 2) }
        val missing = refresh(media = add, bytes = photo).media!!.uploads.single().id
        val truncated = refresh(media = add, bytes = large).media!!.uploads.last().id
        val unreadable = refresh(media = add, bytes = photo).media!!.uploads.last().id
        val intact = refresh(media = add, bytes = photo).media!!.uploads.last().id
        val file = root.toFile().walkTopDown().single { it.name == "profile.sqlite" }
        DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.prepareStatement("DELETE FROM gallery_block WHERE upload_id = ? OR (upload_id = ? AND start_at > 0)").use {
                it.setString(1, missing)
                it.setString(2, truncated)
                assertEquals(2, it.executeUpdate())
            }
            db.prepareStatement("UPDATE gallery_block SET content = X'00' WHERE upload_id = ?").use {
                it.setString(1, unreadable)
                assertEquals(1, it.executeUpdate())
            }
        }

        status = HttpStatusCode.OK
        val drafts = refresh().media!!.uploads
        assertTrue(sent.single().contains(intact))
        assertEquals(listOf(missing, truncated, unreadable), drafts.map { it.id })
        for (draft in drafts) {
            assertTrue(draft.paused)
            assertEquals("photoDamaged", draft.error)
            assertNull(draft.version)
        }
        val retry = MediaAction("retryPhoto", missing, revision, drafts.first().attempts)
        assertEquals("photoDamaged", refresh(media = retry).issue)
        drafts.forEach { draft ->
            assertTrue(refresh(media = MediaAction("discardPhoto", draft.id, attempts = draft.attempts)).accepted)
        }
        assertEquals(0, refresh().pending)
        assertEquals(1, sent.size)
    }

    @Test fun photoResumesWithOriginalRevisionAndRetryRequiresExplicitCurrentTarget() = runBlocking {
        val addPhoto = MediaAction("addPhoto", plant, revision)
        assertEquals("syncFirst", refresh(media = addPhoto, bytes = photo).issue)
        val gallery = refresh(media = MediaAction("gallery")).media!!
        assertEquals("Secret plant · West", gallery.plants!!.single().label)
        assertEquals("photoHint", refresh(media = addPhoto, bytes = byteArrayOf(1)).issue)
        status = HttpStatusCode.ServiceUnavailable
        val queued = refresh(media = addPhoto, bytes = photo)
        assertTrue(queued.accepted)
        val id = queued.media!!.uploads.single().id
        revision++
        status = HttpStatusCode.OK
        uploadStatus = HttpStatusCode.Conflict
        val paused = refresh().media!!.uploads.single()
        assertTrue(paused.paused)
        assertEquals(4L, paused.version)
        assertEquals("operationConflict", paused.error)
        assertTrue(sent.single().contains(id))
        assertTrue(sent.single().contains("\r\n\r\n3\r\n"))
        val retry = MediaAction("retryPhoto", id, 3, paused.attempts)
        assertEquals("photoUnavailable", refresh(media = retry).issue)
        assertEquals(1, sent.size)
        uploadStatus = HttpStatusCode.OK
        assertEquals(0, refresh(media = MediaAction("retryPhoto", id, 4, paused.attempts)).pending)
        assertTrue(sent.last().contains(id))
        assertTrue(sent.last().contains("\r\n\r\n4\r\n"))
        assertEquals("draftChanged", refresh(media = retry).issue)
        assertEquals(2, sent.size)
    }

    @Test fun hiddenPlantCannotReceiveAnOfflinePhoto() = runBlocking {
        refresh(media = MediaAction("gallery"))
        status = HttpStatusCode.ServiceUnavailable
        refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo)
        allowed = false
        status = HttpStatusCode.OK
        val draft = refresh().media!!.uploads.single()
        assertNull(draft.label)
        assertTrue(draft.paused)
        assertTrue(sent.isEmpty())
        val discard = MediaAction("discardPhoto", draft.id, attempts = draft.attempts)
        assertEquals(0, refresh(media = discard).pending)
        assertFalse(refresh(media = discard).accepted)
    }

    @Test fun interruptedSelectionRequiresVerificationBeforeOfflineExportAndClearsOnRevocation() = runBlocking {
        val results = refresh(media = MediaAction("findFiles", search = "protected")).media!!.results!!
        val export = MediaAction("export", file.id)
        val download = MediaAction("download", ids = results.map { it.id })
        interrupted = true
        assertTrue(refresh(media = download).media!!.partial)
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh(media = export).media!!.export)
        status = HttpStatusCode.OK
        interrupted = false
        assertFalse(refresh(media = MediaAction("resume")).media!!.partial)
        status = HttpStatusCode.ServiceUnavailable
        val copy = refresh(media = export).media!!.export!!
        assertEquals("Canabicultarr-${file.id}.txt", copy.name)
        assertContentEquals(fileContent, Base64.decode(copy.content))
        val disk = root.toFile().walkTopDown().filter { it.isFile }.joinToString { it.readText(Charsets.ISO_8859_1) }
        listOf("private-receipt", "sensitive file data", "Protected report").forEach { assertFalse(it in disk) }
        status = HttpStatusCode.OK
        ticketStatus = HttpStatusCode.Conflict
        val removed = refresh(media = export)
        assertEquals("fileUnavailable", removed.issue)
        assertNull(removed.media!!.export)
        assertTrue(removed.media.files.isEmpty())
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh(media = export).media!!.export)
    }

    @Test fun resumeRejectsAChangedSelectionBeforeDownloadingMoreBytes() = runBlocking {
        interrupted = true
        val partial = refresh(media = MediaAction("download", ids = listOf(file.id)))
        assertTrue(partial.media!!.partial)
        interrupted = false
        ticketStatus = HttpStatusCode.Conflict
        val result = refresh(media = MediaAction("resume"))
        assertEquals("fileUnavailable", result.issue)
        assertTrue(result.media!!.files.isEmpty())
        assertNotNull(result.journal)
        assertEquals(1, fileRequests)
    }

    private fun damageSnapshot(resource: String) {
        val database = root.toFile().walkTopDown().single { it.name == "profile.sqlite" }
        DriverManager.getConnection("jdbc:sqlite:$database").use { db ->
            db.prepareStatement("UPDATE sync_snapshot SET payload = X'00' WHERE resource = ?").use {
                it.setString(1, resource)
                assertEquals(1, it.executeUpdate())
            }
        }
    }

    @Test fun damagedPlantCacheLeavesOfflineNotesAndFilesAvailableUntilRefresh() = runBlocking {
        refresh(media = MediaAction("gallery"))
        refresh(media = MediaAction("download", ids = listOf(file.id)))
        status = HttpStatusCode.ServiceUnavailable
        refresh(media = MediaAction("addPhoto", plant, revision), bytes = photo)
        damageSnapshot("gallery")

        val offline = refresh()
        assertTrue(offline.journal?.offline == true)
        assertEquals("offlineCopyDamaged", offline.issue)
        assertNull(offline.media!!.plants)
        assertNull(offline.media.uploads.single().label)
        assertNull(offline.media.catalogSyncedAt)
        assertNull(offline.media.catalogExpiresAt)
        val copy = refresh(media = MediaAction("export", file.id)).media!!.export!!
        assertContentEquals(fileContent, Base64.decode(copy.content))
        assertEquals(1, refresh(add).journal!!.drafts.size)

        status = HttpStatusCode.OK
        val restored = refresh()
        assertNull(restored.issue)
        assertEquals(0, restored.pending)
        assertEquals(plant, restored.media!!.plants!!.single().id)
        assertEquals(1, sent.size)
        assertEquals(1, uploads.size)
        assertEquals(1, fileRequests)
    }

    @Test fun damagedStockCacheHidesOnlyBalancesAndKeepsThePendingMovement() = runBlocking {
        refresh(stock = StockAction("load"))
        status = HttpStatusCode.ServiceUnavailable
        val queued = refresh(stock = StockAction("issue", balance, revision, "2.5"))
        assertEquals(1, queued.pending)
        damageSnapshot("stock")
        val offline = refresh()
        assertTrue(offline.journal?.offline == true)
        assertEquals("offlineCopyDamaged", offline.issue)
        assertNull(offline.stock!!.balances)
        assertEquals(queued.stock!!.drafts.single().id, offline.stock.drafts.single().id)
        assertNull(offline.stock.drafts.single().label)

        status = HttpStatusCode.OK
        val recovered = refresh().stock!!.drafts.single()
        assertEquals("stockChanged", recovered.error)
        assertTrue(recovered.label != null)
    }

    @Test fun oneUnreadableFileDoesNotInvalidateTheOthersAndOnlyItsBytesAreDownloadedAgain() = runBlocking {
        val other = file.copy(id = Uuid.random().toString(), name = "duplicate.txt")
        selectedFiles = listOf(file, other)
        val download = MediaAction("download", ids = selectedFiles.map { it.id })
        assertEquals(2, refresh(media = download).media!!.files.size)
        val database = root.toFile().walkTopDown().single { it.name == "profile.sqlite" }
        DriverManager.getConnection("jdbc:sqlite:$database").use { db ->
            db.prepareStatement("UPDATE file_part SET content = X'00' WHERE file_id = ? AND start_at = 0").use {
                it.setString(1, file.id)
                assertEquals(1, it.executeUpdate())
            }
        }

        status = HttpStatusCode.ServiceUnavailable
        val broken = refresh(media = MediaAction("export", file.id))
        assertEquals("fileUnavailable", broken.issue)
        assertNull(broken.media!!.export)
        val intact = refresh(media = MediaAction("export", other.id)).media!!.export
        assertContentEquals(fileContent, Base64.decode(assertNotNull(intact).content))

        status = HttpStatusCode.OK
        assertNull(refresh(media = download).issue)
        assertEquals(3, fileRequests)
        status = HttpStatusCode.ServiceUnavailable
        val repaired = refresh(media = MediaAction("export", file.id)).media!!.export
        assertContentEquals(fileContent, Base64.decode(assertNotNull(repaired).content))
    }

    @Test fun damagedSelectionCanBeReplacedAfterSearchingAgain() = runBlocking {
        val download = MediaAction("download", ids = listOf(file.id))
        val export = MediaAction("export", file.id)
        assertNull(refresh(media = download).issue)
        damageSnapshot("files")
        status = HttpStatusCode.ServiceUnavailable
        val hidden = refresh(media = export)
        assertNull(hidden.media!!.export)
        assertTrue(hidden.journal!!.offline)

        status = HttpStatusCode.OK
        val found = refresh(media = MediaAction("findFiles", search = "protected"))
        assertEquals("fileUnavailable", found.issue)
        assertEquals(file.id, found.media!!.results?.single()?.id)
        assertTrue(found.media.files.isEmpty())
        assertNull(refresh(media = download).issue)
        status = HttpStatusCode.ServiceUnavailable
        val copy = refresh(media = export).media!!.export
        assertContentEquals(fileContent, Base64.decode(assertNotNull(copy).content))
    }

    @Test fun expiredSelectionAndOfflineRemovalCannotBeExported() = runBlocking {
        val download = MediaAction("download", ids = listOf(file.id))
        val export = MediaAction("export", file.id)
        refresh(media = download)
        status = HttpStatusCode.ServiceUnavailable
        assertTrue(refresh(media = MediaAction("clearFiles")).accepted)
        assertNull(refresh(media = export).media!!.export)
        status = HttpStatusCode.OK
        refresh(media = download)
        time += 86_400_000
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh(media = export).media)
    }

    @Test fun offlineDraftSurvivesRestartAndOneUploadReconcilesTheFeed() = runBlocking {
        val first = refresh()
        assertEquals("Server note", first.journal?.entries?.single()?.title)
        status = HttpStatusCode.ServiceUnavailable
        time += 1_000
        val queued = refresh(add)
        assertTrue(queued.accepted)
        assertTrue(queued.journal!!.offline)
        assertEquals(first.journal?.lastSync, queued.journal.lastSync)
        val onDisk = root.toFile().walkTopDown().filter { it.isFile }.joinToString { it.readText(Charsets.ISO_8859_1) }
        assertTrue(onDisk.isNotEmpty())
        listOf("Server note", "Private details", "Private greenhouse", "Local draft", "Sensitive text", session.journalKey!!).forEach {
            assertFalse(onDisk.contains(it))
        }
        val draft = refresh().journal!!.drafts.single()
        assertEquals("Sensitive text", draft.body)
        assertFalse(draft.paused)
        status = HttpStatusCode.OK
        time += 1_000
        changes = """{"type":"remove","id":"$event"}"""
        val synced = refresh()
        assertEquals(0, synced.pending)
        assertTrue(synced.journal!!.entries.isEmpty())
        assertEquals(time, synced.journal.lastUpload)
        refresh()
        assertEquals(draft.id, uploads.single().operationId)
    }

    @Test fun gatewayFailureAllowsOfflineRetryWithoutMaskingMalformedResponses() = runBlocking {
        refresh()
        uploadStatus = HttpStatusCode.BadGateway
        val queued = refresh(add)
        assertTrue(queued.accepted)
        assertEquals("serverUnavailable", queued.issue)
        assertTrue(queued.journal!!.offline)
        val draft = queued.journal.drafts.single()
        assertEquals(time + 15_000, draft.retryAt)
        status = HttpStatusCode.BadGateway
        assertEquals(draft.id, refresh().journal!!.drafts.single().id)
        assertEquals(1, uploads.size)

        time += 15_000
        status = HttpStatusCode.OK
        uploadStatus = HttpStatusCode.Created
        assertEquals(0, refresh().pending)
        assertEquals(listOf(draft.id, draft.id), uploads.map { it.operationId })

        changes = "not-json"
        val invalid = refresh()
        assertEquals("invalidServerResponse", invalid.error)
        assertNull(invalid.journal)
        time += 86_400_000
        status = HttpStatusCode.BadGateway
        assertNull(refresh().journal)
    }

    @Test fun conflictRequiresExplicitActionOnCurrentDraftOnly() = runBlocking {
        assertEquals("syncFirst", refresh(add).issue)
        assertEquals("invalidName", refresh(JournalAction("add", site, "", "text")).issue)
        uploadStatus = HttpStatusCode.Conflict
        val draft = refresh(add).journal!!.drafts.single()
        assertTrue(draft.paused)
        assertEquals("operationConflict", draft.error)
        val retry = JournalAction("retry", id = draft.id, attempts = draft.attempts)
        val second = refresh(retry).journal!!.drafts.single()
        assertEquals(draft.attempts + 1, second.attempts)
        val stale = refresh(JournalAction("discard", id = draft.id, attempts = draft.attempts))
        assertEquals("draftChanged", stale.issue)
        assertFalse(stale.accepted)
        assertEquals(1, stale.pending)
        val resolved = refresh(JournalAction("discard", id = draft.id, attempts = second.attempts))
        assertTrue(resolved.accepted)
        assertEquals(0, resolved.pending)
        assertEquals(listOf(draft.id, draft.id), uploads.map { it.operationId })
    }

    @Test fun lostSiteAccessRedactsDraftAndSessionRevocationDropsCache() = runBlocking {
        refresh()
        status = HttpStatusCode.ServiceUnavailable
        refresh(add)
        status = HttpStatusCode.OK
        directory = directory.copy(journalSiteIds = emptyList(), version = "b".repeat(64))
        changes = ""
        val noSites = refresh()
        assertTrue(noSites.journal!!.entries.isEmpty())
        assertTrue(noSites.journal.targets.isEmpty())
        val draft = noSites.journal.drafts.single()
        assertNull(draft.site)
        assertEquals("", draft.body)
        assertEquals("siteUnavailable", refresh(JournalAction("retry", id = draft.id, attempts = draft.attempts)).issue)
        assertTrue(uploads.isEmpty())
        status = HttpStatusCode.Forbidden
        assertEquals("accessDenied", refresh().error)
        status = HttpStatusCode.ServiceUnavailable
        assertNull(refresh().journal)
    }

    @Test fun fullPageOfLongWebNotesSurvivesJsonEscapingButRejectsOversizeEntries() = runBlocking {
        val pattern = changes
        // The authorized directory and the notes together exceed one Android cursor window.
        val sites = directory.sites + List(199) { RemoteSite(Uuid.random().toString(), "界".repeat(220) + it) }
        sites.chunked(50).forEachIndexed { index, group ->
            val next = (index + 2).takeIf { it <= 4 }
            pages["offline-sites" to index + 1] = Json.encodeToString(directory.copy(
                sites = group, journalSiteIds = group.map { it.id }, truncated = next != null, nextPage = next,
            ))
        }
        val escaped = "\\ud83c\\udf31".repeat(10_000)
        changes = List(50) {
            pattern.replace(event, Uuid.random().toString()).replace("Private details", escaped)
        }.joinToString(",")
        val online = refresh()
        assertNull(online.error)
        val page = online.journal!!
        assertEquals(200, page.targets.size)
        assertEquals(50, page.entries.size)
        assertEquals("🌱".repeat(10_000), page.entries.last().body)
        changes = pattern.replace("Private details", "x".repeat(10_001))
        assertEquals("invalidServerResponse", refresh().error)
        status = HttpStatusCode.ServiceUnavailable
        val offline = refresh().journal!!
        assertTrue(offline.offline)
        assertEquals(page.targets.last().name, offline.targets.last().name)
        assertEquals(page.entries.map { it.id }, offline.entries.map { it.id })
        assertTrue(offline.entries.all { it.body == page.entries.last().body })
    }

    @Test fun damagedDraftDoesNotBlockOtherNotesOrSendUnreadableContent() = runBlocking {
        refresh()
        status = HttpStatusCode.ServiceUnavailable
        refresh(add)
        val file = root.toFile().walkTopDown().single { it.name == "profile.sqlite" }
        DriverManager.getConnection("jdbc:sqlite:$file").use { db ->
            db.createStatement().use { it.executeUpdate("UPDATE site_note SET body = 'broken%'") }
        }
        status = HttpStatusCode.OK
        val result = refresh(JournalAction("add", site, "Independent", "Another note"))
        assertEquals("Independent", uploads.single().title)
        val damaged = result.journal!!.drafts.single()
        assertTrue(damaged.paused)
        assertEquals("draftDamaged", damaged.error)
        assertEquals("", damaged.title)
        assertEquals("", damaged.body)
        val retry = refresh(JournalAction("retry", id = damaged.id, attempts = damaged.attempts))
        assertEquals("draftDamaged", retry.issue)
        assertFalse(retry.accepted)
        assertEquals(0, refresh(JournalAction("discard", id = damaged.id, attempts = damaged.attempts)).pending)
    }

    @Test fun plantOfflineDeadlineCannotOutlastTheSession() = runBlocking {
        val deadline = Instant.parse(session.expiresAt).toEpochMilliseconds()
        time = deadline - 60_000
        directory = directory.copy(expiresAt = "2026-02-02T00:00:00Z")
        val media = refresh(media = MediaAction("gallery")).media!!
        assertEquals(deadline, media.catalogExpiresAt)
        status = HttpStatusCode.ServiceUnavailable
        time = deadline - 1
        assertEquals(media.catalogSyncedAt, refresh().media!!.catalogSyncedAt)
        time = deadline
        val expired = refresh()
        assertEquals("sessionExpired", expired.error)
        assertNull(expired.media)
        assertTrue(expired.pendingBreakdown.isEmpty())
    }

    @Test fun offlineAccessAndNewDraftsExpireAfterOneDay() = runBlocking {
        refresh()
        status = HttpStatusCode.ServiceUnavailable
        time += 86_400_000
        val expired = refresh(add)
        assertNull(expired.journal)
        assertFalse(expired.accepted)
        assertEquals(0, expired.pending)
    }
}
