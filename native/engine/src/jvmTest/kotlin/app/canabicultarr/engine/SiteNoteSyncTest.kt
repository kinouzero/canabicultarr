package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import java.util.Properties
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

class SiteNoteSyncTest {
    private val root = createTempDirectory()
    private val serverId = Uuid.random()
    private val account = Uuid.random()
    private val site = Uuid.random()
    private val device = Uuid.random()
    private val event = Uuid.random()
    private var time = 1700000000000L
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(time)
    }
    private val access = JournalAccess(
        account.toString(), device.toString(), listOf(site.toString()), "2028-04-02T10:00:00+01:00", "a".repeat(64)
    )
    private var current = access
    private var response = HttpStatusCode.Created
    private var loseReply = false
    private var invalidReceipt = false
    private var beforeReceipt: suspend () -> Unit = {}
    private val received = mutableListOf<NoteUpload>()
    private val engine = MockEngine { request ->
        val prefix = "/api/v1/account/mobile-devices/"
        if (request.method == HttpMethod.Get) {
            assertEquals(prefix + "offline-sites", request.url.encodedPath)
            respond("""{"data":${Json.encodeToString(current)}}""")
        } else {
            assertEquals(HttpMethod.Post, request.method)
            assertEquals(prefix + "journal-notes", request.url.encodedPath)
            received += Json.decodeFromString<NoteUpload>(request.body.toByteArray().decodeToString())
            if (loseReply) throw CancellationException("Simulated interruption after commit")
            val status = response
            beforeReceipt()
            respond(if (invalidReceipt) """{"data":{}}""" else """{"data":{"id":"$event"}}""", status)
        }
    }
    private val server = ServerSites(Url("https://server.example.test"), engine)

    private fun queue(client: Uuid = device, api: ServerSites = server) =
        PairedSync(api, serverId, account, client, { key ->
            val path = key.directory(root.toString())
            JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
        }, clock)

    @AfterTest fun finish() {
        server.close()
        engine.close()
        root.toFile().deleteRecursively()
    }

    @Test
    fun pairedScreenHidesRevokedSitesAndRequiresConfirmationForQueuedWork() = runBlocking {
        val session = NativeSession("https://server.example.test", serverId.toString(), account.toString(),
            device.toString(), access.expiresAt, "9".repeat(64))
        val directory = access.copy(sites = listOf(RemoteSite(site.toString(), "Allowed site")))
        var response = directory
        var signedOut = false
        val api = MockEngine { request ->
            when (request.url.encodedPath) {
                "/api/v1/native/offline-sites" -> respond(Json.encodeToString(ServerSites.Envelope(response)))
                "/api/v1/native/session" -> {
                    signedOut = true
                    respond("", HttpStatusCode.NoContent)
                }
                else -> fail("Unexpected route")
            }
        }
        try {
            ServerSites(Url(session.origin), api, session, clock).use { client ->
                queue(api = client).use { it.enqueue(directory, site, "Local change", "Unsent") }
                NativeProfile(client) { key ->
                    val path = key.directory(root.toString())
                    JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
                }.use { profile ->
                    val initial = profile.refresh()
                    assertEquals(1, initial.pending)
                    assertEquals(listOf("Allowed site"), initial.sites)
                    response = directory.copy(accountId = Uuid.random().toString())
                    val denied = profile.refresh()
                    assertEquals("accessDenied", denied.error)
                    assertTrue(denied.sites.isEmpty())
                    assertEquals(409, assertFailsWith<SyncFailure> { profile.disconnect(false, false) }.status)
                    assertFalse(signedOut)
                    profile.disconnect(false, true)
                    assertTrue(signedOut)
                }
                queue(api = client).use { assertEquals(1, it.pending().size) }
                queue(Uuid.random()).use { assertTrue(it.pending().isEmpty()) }
            }
        } finally {
            api.close()
        }
    }

    @Test
    fun lostReceiptReplaysTheExactPayloadAfterRestart() = runBlocking {
        val id = queue().use {
            val operation = it.enqueue(access, site, " Note ", " Observation ")
            loseReply = true
            assertFailsWith<CancellationException> { it.flush() }
            assertNull(it.lastSent())
            operation
        }
        assertEquals(NoteUpload(
            id, account.toString(), device.toString(), site.toString(), "Note", "Observation", "2023-11-14T22:13:20Z",
        ), received.single())
        loseReply = false
        time += 20_000
        response = HttpStatusCode.OK
        queue().use { first ->
            queue().use { second ->
                assertEquals(id, second.pending().single().operation_id)
                first.flush()
                second.flush()
                assertEquals(time, second.lastSent())
                assertTrue(second.pending().isEmpty())
            }
        }
        assertEquals(listOf(received.first(), received.first()), received)
    }

    @Test
    fun concurrentWorkersNeverResurrectAnAcknowledgedNoteOnLateFailure() =
        checkLateResponse(HttpStatusCode.ServiceUnavailable)

    @Test
    fun concurrentWorkersCanConfirmTheSameNoteTwice() = checkLateResponse(HttpStatusCode.Created)

    private fun checkLateResponse(lateStatus: HttpStatusCode) = runBlocking {
        val sent = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        response = lateStatus
        beforeReceipt = {
            if (sent.complete(Unit)) release.await()
        }
        queue().use { first ->
            queue().use { second ->
                first.enqueue(access, site, "Note", "Shared")
                withTimeout(5_000) {
                    val delayed = async { first.flush() }
                    sent.await()
                    response = HttpStatusCode.Created
                    second.flush()
                    val confirmedAt = time
                    time += 1_000
                    release.complete(Unit)
                    delayed.await()
                    assertEquals(confirmedAt, first.lastSent())
                }
                assertEquals(2, received.size)
                assertEquals(received.first(), received.last())
                assertTrue(first.pending().isEmpty())
            }
        }
    }

    @Test
    fun isolatedQueuesDoNotTransmitNotesAfterAnAccountChangeOrLossOfAccess() = runBlocking {
        queue().use { it.enqueue(access, site, "Note", "Private") }
        queue(Uuid.random()).use { assertTrue(it.pending().isEmpty()) }
        ServerSites(Url("https://other.example.test"), engine).use { other ->
            queue(api = other).use { assertTrue(it.pending().isEmpty()) }
        }
        queue().use {
            current = access.copy(accountId = Uuid.random().toString())
            it.flush()
            val blocked = it.pending().single()
            assertEquals("accessDenied", blocked.error)
            assertNull(blocked.retry_at)
            current = access.copy(journalSiteIds = emptyList())
            assertTrue(it.resume(blocked.operation_id))
            it.flush()
            assertEquals("siteUnavailable", it.pending().single().error)
            current = access
            it.flush()
            assertTrue(received.isEmpty())
            assertFailsWith<SyncFailure> {
                it.enqueue(access.copy(expiresAt = "2021-01-01T00:00:00Z"), site, "Note", "Expired")
            }
            assertTrue(it.resume(blocked.operation_id))
            response = HttpStatusCode.Forbidden
            it.flush()
            assertEquals("accessDenied", it.pending().single().error)
            assertEquals(1, received.size)
        }
    }

    @Test
    fun retryDelaySurvivesReopeningAndConflictNeverOverwritesTheDraft() = runBlocking {
        response = HttpStatusCode.TooManyRequests
        queue().use {
            it.enqueue(access, site, "Signal", "One")
            it.flush()
            assertEquals(time + 60_000, it.pending().single().retry_at)
        }
        queue().use {
            time += 59_999
            it.flush()
            assertEquals(1, received.size)
            time++
            invalidReceipt = true
            response = HttpStatusCode.OK
            it.flush()
            assertEquals("serverUnavailable", it.pending().single().error)
            assertNull(it.lastSent())
            invalidReceipt = false
            time += 60_000
            response = HttpStatusCode.Conflict
            it.flush()
            time += 600_000
            it.flush()
            assertEquals(3, received.size)
            assertEquals(1, received.distinct().size)
            val note = it.pending().single()
            assertEquals("operationConflict", note.error)
            assertEquals("One", note.body)
            assertNull(note.retry_at)
            assertTrue(it.discardPausedNote(note))
            assertFalse(it.discardPausedNote(note))
            assertTrue(it.pending().isEmpty())
        }
    }

    @Test
    fun queueLimitPreservesExistingNotesAndRejectsInvalidInput() {
        queue().use { drafts ->
            assertFailsWith<LocalFailure> { drafts.enqueue(access, site, " ", "Invalid") }
            repeat(20) { drafts.enqueue(access, site, "Note", "Body $it") }
            val full = assertFailsWith<LocalFailure> { drafts.enqueue(access, site, "Extra", "Full") }
            assertEquals("queueFull", full.code)
            assertEquals(20, drafts.pending().size)
        }
    }
}
