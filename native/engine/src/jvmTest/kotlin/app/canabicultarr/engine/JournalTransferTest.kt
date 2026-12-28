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
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class JournalTransferTest {
    private val work = createTempDirectory()
    private val root = work.toString()
    private val local = Path(root)
    private val before = work.resolve(PREVIOUS_ARCHIVE).toFile()
    private val password = "test archive password"
    private val name = "Potager"
    private val first = SiteServer("a")
    private val second = SiteServer("b")
    private val date = "2026-01-03T11:00:00.123Z"

    @AfterTest fun cleanup() { work.toFile().deleteRecursively() }

    private fun open(key: ProfileKey = ProfileKey.Default): JdbcSqliteDriver {
        val path = key.directory(root)
        return JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite",
            Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema)
    }

    private fun notes() = open().use { driver ->
        val db = ProfileDatabase(driver)
        val id = db.siteQueries.siteByKey(name.lowercase()).executeAsOneOrNull()
        if (id == null) emptyList() else db.sharingQueries.transferNotes(id, "", 501).executeAsList()
    }

    private inner class SiteServer(host: String) {
        val id = Uuid.random().toString()
        val remote = mutableListOf<JournalChange.Entry>()
        var failAfterSave = false
        var requests = 0
        val batches = mutableListOf<Int>()
        var creations = 0
        var loseCreationReceipt = false
        var repeatFirstPage = false
        var returnWrongReceipt = false
        var revokeDuringBackup = false
        var queueDuringBackup = false
        private val session = NativeSession(
            "https://$host.example.test", Uuid.random().toString(), Uuid.random().toString(),
            Uuid.random().toString(), "2099-01-01T00:00:00Z", "a".repeat(64), newCacheKey(),
        )
        var directory = JournalAccess(
            session.accountId, session.deviceId, listOf(id), "2099-01-01T00:00:00Z",
            "d".repeat(64), listOf(RemoteSite(id, name)),
        )

        fun emptyServer() {
            directory = directory.copy(sites = emptyList(), journalSiteIds = emptyList(), canCreateFirstSite = true)
        }

        fun note(title: String) {
            remote.add(JournalChange.Entry(Uuid.random().toString(), id, title, "Private body", date))
        }

        suspend fun run(
            upload: Boolean = false, proof: String? = null, secret: String? = if (proof != null) password else null,
            source: String? = null,
        ): ConnectionState {
            lateinit var api: ServerSites
            val engine = MockEngine { request ->
                when (request.url.encodedPath) {
                    "/api/v1/native/offline-sites" -> {
                        if (queueDuringBackup && work.toFile().list().orEmpty().any { it.endsWith(".tmp") }) {
                            queueDuringBackup = false
                            PairedSync(api, Uuid.parse(session.installationId), Uuid.parse(session.accountId),
                                Uuid.parse(session.deviceId), ::open).use {
                                it.enqueue(directory, Uuid.parse(id), "New draft", "Not synchronized")
                            }
                        }
                        if (revokeDuringBackup && work.toFile().list().orEmpty().any { it.endsWith(".tmp") }) {
                            directory = directory.copy(journalSiteIds = emptyList(), version = "e".repeat(64), canCreateFirstSite = false)
                        }
                        respond("""{"data":${Json.encodeToString(directory)}}""")
                    }
                    "/api/v1/native/first-site" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        assertTrue(directory.canCreateFirstSite)
                        assertTrue(before.isFile)
                        assertEquals(mapOf(
                            "version" to directory.version, "name" to name,
                            "account_id" to session.accountId, "device_id" to session.deviceId,
                        ), Json.decodeFromString<Map<String, String>>(request.body.toByteArray().decodeToString()))
                        creations++
                        val created = RemoteSite(id, name)
                        directory = directory.copy(sites = listOf(created), journalSiteIds = listOf(id),
                            canCreateFirstSite = false, version = "c".repeat(64))
                        if (loseCreationReceipt) respond("", HttpStatusCode.ServiceUnavailable)
                        else respond("""{"data":${Json.encodeToString(created)}}""", HttpStatusCode.Created)
                    }
                    "/api/v1/native/offline-journal" -> {
                        val page = JournalPage(remote.filter { it.siteId in directory.journalSiteIds }.take(50), "next", false)
                        respond("""{"data":${Json.encodeToString(page)}}""")
                    }
                    "/api/v1/native/journal-notes/batch" -> {
                        assertEquals(HttpMethod.Post, request.method)
                        val body = Json.parseToJsonElement(request.body.toByteArray().decodeToString()).jsonObject
                        assertEquals(directory.version, body.getValue("version").jsonPrimitive.content)
                        assertEquals(id, body.getValue("site_id").jsonPrimitive.content)
                        assertEquals(session.accountId, body.getValue("account_id").jsonPrimitive.content)
                        assertEquals(session.deviceId, body.getValue("device_id").jsonPrimitive.content)
                        val entries = body.getValue("notes").jsonArray
                        batches.add(entries.size)
                        val ids = entries.map { entry ->
                            val note = Json.decodeFromJsonElement<Map<String, String>>(entry)
                            val event = Uuid.random().toString()
                            remote.add(JournalChange.Entry(event, id, note.getValue("title"), note.getValue("body"),
                                note.getValue("occurred_at")))
                            event
                        }
                        if (failAfterSave) respond("", HttpStatusCode.ServiceUnavailable)
                        else if (returnWrongReceipt) respond("""{"data":[]}""")
                        else respond("""{"data":${Json.encodeToString(ids)}}""", HttpStatusCode.Created)
                    }
                    "/api/v1/native/journal-notes" -> if (request.method == HttpMethod.Get) {
                        assertEquals(directory.version, request.url.parameters["version"])
                        assertEquals(id, request.url.parameters["site_id"])
                        val after = request.url.parameters["after"].orEmpty()
                        val rest = remote.filter { repeatFirstPage || it.id > after }.sortedBy { it.id }
                        val page = TransferPage(rest.take(50), rest.size > 50)
                        respond("""{"data":${Json.encodeToString(page)}}""")
                    } else {
                        requests++
                        val note = Json.decodeFromString<NoteUpload>(request.body.toByteArray().decodeToString())
                        assertEquals(id, note.siteId)
                        assertEquals(session.accountId, note.accountId)
                        assertEquals(session.deviceId, note.deviceId)
                        val event = Uuid.random().toString()
                        remote.add(JournalChange.Entry(event, id, note.title, note.body, note.occurredAt))
                        if (returnWrongReceipt) respond("""{"data":{"id":"${Uuid.random()}"}}""")
                        else if (failAfterSave) respond("", HttpStatusCode.ServiceUnavailable)
                        else respond("""{"data":{"id":"$event"}}""", HttpStatusCode.Created)
                    }
                    else -> error("Unexpected endpoint")
                }
            }
            val kind = when {
                source != null -> "copyToNewSite"
                upload -> "copyToServer"
                else -> "copyToLocal"
            }
            val action = JournalAction(kind, source ?: id,
                proof = proof, backupPassword = secret)
            engine.use {
                ServerSites(instanceOrigin(session.origin), engine, session).use { server ->
                    api = server
                    NativeProfile(server, root, ::open).use { return it.refresh(action) }
                }
            }
        }

        suspend fun plan(upload: Boolean = false): JournalTransfer {
            val state = run(upload)
            assertNull(state.error)
            assertNull(state.issue)
            return assertNotNull(state.journal?.transfer)
        }
    }

    @Test fun firstSiteUsesOnlyTheConfirmedLocalSourceAndChecksAccessAfterBackup() = runBlocking {
        first.note("Original")
        assertTrue(first.run(proof = first.plan().proof).accepted)
        val saved = before.readBytes()
        second.emptyServer()
        val selection = assertNotNull(second.run(upload = true).journal)
        assertTrue(selection.creatingFirstSite)
        val source = selection.targets.single()
        assertEquals(name, source.name)
        assertEquals("siteUnavailable", second.run(source = first.id).issue)
        val plan = assertNotNull(second.run(source = source.id).journal?.transfer)
        assertTrue(plan.createSite)
        assertEquals(1, plan.incoming)
        assertEquals(0, second.creations)
        assertEquals("transferPasswordLength", second.run(source = source.id, proof = plan.proof, secret = "bad").issue)
        second.revokeDuringBackup = true
        val revoked = second.run(source = source.id, proof = plan.proof)
        assertEquals("transferChanged", revoked.issue)
        assertTrue(assertNotNull(revoked.journal).targets.isEmpty())
        assertContentEquals(saved, before.readBytes())
        assertEquals(0, second.creations)
        second.revokeDuringBackup = false
        second.emptyServer()
        val preview = assertNotNull(second.run(source = source.id).journal?.transfer)
        val confirmed = second.run(source = source.id, proof = preview.proof)
        assertTrue(confirmed.accepted)
        val journal = assertNotNull(confirmed.journal)
        assertFalse(journal.creatingFirstSite)
        assertEquals(second.id, journal.transfer?.siteId)
        assertEquals(second.id, journal.targets.single().id)
        assertEquals(1, second.creations)
        assertEquals("Original", second.remote.single().title)
        assertEquals(1, notes().size)
    }

    @Test fun emptySiteCanBeCreatedWithoutNotesAndLostResponseRequiresNewPreview() = runBlocking {
        val site = localSites(SiteRequest.Create(name), { false }) { open() }.data.single()
        first.emptyServer()
        val plan = assertNotNull(first.run(source = site.id).journal?.transfer)
        assertEquals(0, plan.incoming)
        assertNotNull(plan.proof)
        assertTrue(first.run(source = site.id, proof = plan.proof).accepted)
        assertEquals(0, first.requests)
        first.note("New")
        assertTrue(first.run(proof = first.plan().proof).accepted)
        second.emptyServer()
        second.loseCreationReceipt = true
        val preview = assertNotNull(second.run(source = site.id).journal?.transfer)
        val interrupted = second.run(source = site.id, proof = preview.proof)
        assertFalse(interrupted.accepted)
        assertEquals(0, second.requests)
        assertEquals("transferChanged", second.run(source = site.id, proof = preview.proof).issue)
        assertTrue(second.run(true, second.plan(true).proof).accepted)
        assertEquals(1, second.creations)
        assertEquals(1, second.requests)
    }

    @Test fun batchTransferSkipsTheCommittedPageAfterInterruptionAndRequiresEveryReceipt() = runBlocking {
        repeat(54) { first.note("Visit $it") }
        assertTrue(first.run(proof = first.plan().proof).accepted)
        second.directory = second.directory.copy(journalBatchSize = 50)
        second.failAfterSave = true
        assertEquals("serverUnavailable", second.run(true, second.plan(true).proof).issue)
        assertEquals(listOf(50), second.batches)
        second.failAfterSave = false
        val resume = second.plan(true)
        assertEquals(50, resume.duplicates)
        assertEquals(4, resume.incoming)
        second.returnWrongReceipt = true
        assertEquals("transferVerify", second.run(true, resume.proof).issue)
        assertEquals(listOf(50, 4), second.batches)
        assertEquals(54, second.plan(true).duplicates)
        assertEquals(0, second.requests)
    }

    @Test fun copyAcrossTwoServersRecoversFromALostReceiptWithoutDuplicatingOrDeleting() = runBlocking {
        first.note("First")
        first.note("Second")
        val plan = first.plan()
        assertTrue(plan.createSite)
        assertEquals(2, plan.incoming)
        assertTrue(notes().isEmpty())
        assertFalse(before.exists())
        assertEquals("transferChanged", second.run(proof = plan.proof).issue)
        assertEquals("transferPasswordLength", first.run(proof = plan.proof, secret = "short").issue)
        assertFalse(before.exists())
        val done = first.run(proof = plan.proof)
        assertTrue(done.accepted)
        assertTrue(assertNotNull(done.journal?.transfer).completed)
        assertEquals(Instant.parse(date).toEpochMilliseconds(), notes().first().occurred_at)
        assertEquals(2, first.plan().duplicates)
        assertNull(first.plan().proof)
        assertEquals("transferChanged", first.run(proof = plan.proof).issue)
        val out = second.plan(true)
        assertEquals(2, out.incoming)
        second.failAfterSave = true
        assertEquals("serverUnavailable", second.run(true, out.proof).issue)
        assertEquals(1, second.remote.size)
        val resumed = second.plan(true)
        assertEquals(1, resumed.incoming)
        assertEquals(1, resumed.duplicates)
        assertEquals("transferChanged", second.run(true, out.proof).issue)
        second.failAfterSave = false
        assertTrue(second.run(true, resumed.proof).accepted)
        assertEquals(2, second.requests)
        assertEquals(2, second.plan(true).duplicates)
        assertEquals(2, first.remote.size)
        assertEquals(0, first.requests)
        assertEquals(2, notes().size)
        assertFalse(before.readText().contains("Private body"))
        val archive = Path(root, "rollback.cana")
        val empty = ProfileKey.local(Uuid.random())
        assertNull(BackupRequest("previous").execute(local, archive, { open() }, { false }).error)
        val restored = BackupRequest("restore", password).execute(empty.directory(root), archive, { open(empty) }, { false })
        assertNull(restored.error)
        assertEquals(2, restored.data.single().notes)
    }

    @Test fun changedContentOrRevokedRightsNeverUsesTheOldConfirmation() = runBlocking {
        first.note("First")
        val plan = first.plan()
        first.remote[0] = first.remote[0].copy(body = "Edited")
        assertEquals("transferChanged", first.run(proof = plan.proof).issue)
        first.directory = first.directory.copy(journalSiteIds = emptyList(), version = "f".repeat(64))
        assertEquals("siteUnavailable", first.run(proof = plan.proof).issue)
        assertFalse(before.exists())
        assertTrue(notes().isEmpty())
    }

    @Test fun queuedNoteDuringBackupPreventsConfirmationAndKeepsTheRecoveryPoint() = runBlocking {
        first.note("Original")
        assertTrue(first.run(proof = first.plan().proof).accepted)
        val saved = before.readBytes()
        first.note("Remote addition")
        val plan = first.plan()
        first.queueDuringBackup = true
        val result = first.run(proof = plan.proof)
        assertEquals("syncFirst", result.issue)
        assertFalse(result.accepted)
        assertEquals(1, notes().size)
        assertContentEquals(saved, before.readBytes())
        assertFalse(work.toFile().list().orEmpty().any { it.endsWith(".tmp") })
        assertEquals("syncFirst", first.run().issue)
    }

    @Test fun revocationAfterBackupKeepsThePreviousRecoveryPoint() = runBlocking {
        first.note("Original")
        assertTrue(first.run(proof = first.plan().proof).accepted)
        val saved = before.readBytes()
        first.note("New")
        val plan = first.plan()
        first.revokeDuringBackup = true
        assertEquals("accessDenied", first.run(proof = plan.proof).error)
        assertEquals(1, notes().size)
        assertContentEquals(saved, before.readBytes())
        assertFalse(work.toFile().list().orEmpty().any { it.endsWith(".tmp") })
    }

    @Test fun failedBackupAndInconsistentServerReceiptCannotReportSuccess() = runBlocking {
        first.note("Original")
        val plan = first.plan()
        assertTrue(before.mkdir())
        assertEquals("storageUnavailable", first.run(proof = plan.proof).issue)
        assertTrue(notes().isEmpty())
        assertTrue(before.delete())
        assertTrue(first.run(proof = plan.proof).accepted)
        second.returnWrongReceipt = true
        val copy = second.run(true, second.plan(true).proof)
        assertEquals("transferVerify", copy.issue)
        assertFalse(copy.accepted)
        assertEquals(1, second.plan(true).duplicates)
    }

    @Test fun sitePagesMustProgressAndAreIndependentFromTheRecentFeed() = runBlocking {
        repeat(103) { first.note("Note $it") }
        first.repeatFirstPage = true
        val rejected = first.run()
        assertTrue(rejected.issue != null || rejected.error != null)
        assertFalse(before.exists())
        assertTrue(notes().isEmpty())
        first.repeatFirstPage = false
        val plan = first.plan()
        assertEquals(103, plan.incoming)
        assertTrue(first.run(proof = plan.proof).accepted)
        assertEquals(first.remote.map { it.id }.sorted(), notes().map { it.id })
        assertEquals(103, first.plan().duplicates)
    }

    @Test fun ambiguousNotesAndExcessiveTransfersFailClosed() = runBlocking {
        assertEquals("transferNoSite", first.run(true).issue)
        first.note("First")
        assertTrue(first.run(proof = first.plan().proof).accepted)
        second.note("First")
        second.remote[0] = second.remote[0].copy(body = "Different")
        second.note("Another")
        val conflict = second.plan()
        assertEquals(1, conflict.conflicts)
        assertEquals(1, conflict.incoming)
        assertNull(conflict.proof)
        assertEquals(1, notes().size)
        repeat(499) { second.note("Note $it") }
        assertEquals("transferLimit", second.run().issue)
        assertEquals(0, second.requests)
    }
}
