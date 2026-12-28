package app.canabicultarr.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class NativeSessionTest {
    private val address = "https://server.example.test:8443"
    private val origin = instanceOrigin(address)
    private val account = Uuid.random().toString()
    private val device = Uuid.random().toString()
    private val token = "b".repeat(64)
    private val code = "c".repeat(43)
    private val expiry = "2030-01-01T00:00:00Z"
    private val clock = object : Clock {
        var current = Instant.parse("2026-01-01T00:00:00Z")
        override fun now() = current
    }
    private val reply = """{"data":{"accountId":"$account","deviceId":"$device","token":"$token","expiresAt":"$expiry"}}"""

    @Test
    fun credentialsAreOnlySentToLoginAndOnlyTheBoundNativeClientUsesTheToken() = runBlocking {
        var requests = 0
        val engine = MockEngine { request ->
            requests++
            val auth = request.headers[HttpHeaders.Authorization]
            when (request.url.encodedPath) {
                "/api/v1/native/login" -> {
                    assertNull(auth)
                    assertEquals(HttpMethod.Post, request.method)
                    assertEquals(mapOf("email" to "test@example.test", "password" to " pass ", "label" to "Test"),
                        Json.decodeFromString<Map<String, String>>(request.body.toByteArray().decodeToString()))
                    respond(reply, HttpStatusCode.Created)
                }
                "/api/v1/native/offline-sites" -> {
                    assertEquals("Bearer $token", auth)
                    respond("""{"data":{"accountId":"$account","deviceId":"$device","version":"$token","journalSiteIds":[],"sites":[],"expiresAt":"$expiry"}}""")
                }
                "/api/v1/native/session" -> {
                    assertEquals(HttpMethod.Delete, request.method)
                    assertEquals("Bearer $token", auth)
                    respond("", HttpStatusCode.NoContent)
                }
                else -> fail("Unexpected request")
            }
        }
        val session = ServerSites(origin, engine, clock = clock).use { it.login(" test@example.test ", " pass ", " Test ") }
        assertFalse(session.toString().contains(token))
        val restored = Json.decodeFromString<NativeSession>(Json.encodeToString(session))
        assertFailsWith<IllegalArgumentException> { ServerSites(instanceOrigin("https://other.test"), engine, restored) }
        ServerSites(origin, engine, restored, clock).use { server ->
            assertEquals(device, server.journalAccess().deviceId)
            listOf("$address/api/v1/sites", "https://other.test/api/v1/native/offline-sites").forEach { url ->
                assertEquals(403, assertFailsWith<SyncFailure> { server.fetch(server.client.prepareGet(url)) {} }.status)
            }
            server.disconnect()
            clock.current = Instant.parse(expiry)
            assertEquals(401, assertFailsWith<SyncFailure> { server.journalAccess() }.status)
        }
        assertEquals(3, requests)
    }

    @Test
    fun onlyExplicitHttpsAppLinksWorkAndRedirectsNeverReceiveTheCode() = runBlocking {
        for (invalid in listOf(
            "http://host", "https://user@host", "https://host/path", "$address?x=1",
            "$address#fragment", "$address/", "https://host\\@test", "https://host:99999"
        )) assertFailsWith<IllegalArgumentException> { NativeLink.parse("$invalid/#native-pairing=$code") }
        assertFailsWith<IllegalArgumentException> { NativeLink.parse("$address/#mobile-pairing=$code") }
        val link = NativeLink.parse("$address/#native-pairing=$code")
        var requests = 0
        val engine = MockEngine { request ->
            requests++
            assertEquals("$address/api/v1/native/redeem", request.url.toString())
            assertEquals(mapOf("code" to code, "label" to "Phone"),
                Json.decodeFromString<Map<String, String>>(request.body.toByteArray().decodeToString()))
            respond("", HttpStatusCode.TemporaryRedirect, headersOf(HttpHeaders.Location, "https://other.test/"))
        }
        ServerSites(instanceOrigin("https://other.test"), engine).use {
            assertFailsWith<IllegalArgumentException> { it.redeem(link, "Phone") }
        }
        ServerSites(origin, engine).use {
            assertEquals(307, assertFailsWith<SyncFailure> { it.redeem(link, "Phone") }.status)
        }
        assertEquals(1, requests)
    }

    @Test
    fun hostBoundaryChecksTheDestinationAndCanRevokeWhenTheVaultRejectsTheSession() = runBlocking {
        var requests = 0
        suspend fun call(command: ConnectionCommand) = command.execute({
            MockEngine { request ->
                requests++
                when (request.url.toString()) {
                    "$address/api/v1/native/redeem" -> respond(reply.replace(expiry, "2099-01-01T00:00:00Z"), HttpStatusCode.Created)
                    "$address/api/v1/native/session" -> {
                        assertEquals(HttpMethod.Delete, request.method)
                        assertEquals("Bearer $token", request.headers[HttpHeaders.Authorization])
                        respond("", HttpStatusCode.NoContent)
                    }
                    else -> fail("Unexpected destination")
                }
            }
        }) { fail("No local database should be opened") }

        val link = "$address/#native-pairing=$code"
        val preview = call(ConnectionCommand("resolve", link = link))
        assertEquals(address, preview.origin)
        assertFalse(wire.encodeToString(preview).contains(code))
        assertEquals("invalidLink", call(ConnectionCommand("resolve", link = link, address = address)).error)
        assertEquals(0, requests)
        val session = assertNotNull(call(ConnectionCommand("connect", link = link, label = "Mac")).session)
        val rejected = call(ConnectionCommand("refresh", session = session, address = "https://other.test"))
        assertEquals("invalidRequest", rejected.error)
        assertEquals(1, requests)
        val result = call(ConnectionCommand("revokeUnstored", session = session))
        assertNull(result.error)
        assertFalse(wire.encodeToString(result).contains(token))
        assertEquals(2, requests)
    }

    @Test
    fun rejectAnExpiredOrMalformedSessionBeforeSaving() = runBlocking {
        val link = NativeLink.parse("$address/#native-pairing=$code")
        for ((payload, status) in listOf(
            reply.replace(expiry, "2025-01-01T00:00:00Z") to 401,
            reply.replace(token, "bad") to 502,
            reply.replace(device, "bad") to 502,
        )) {
            val engine = MockEngine { respond(payload, HttpStatusCode.Created) }
            ServerSites(origin, engine, clock = clock).use {
                assertEquals(status, assertFailsWith<SyncFailure> { it.redeem(link, "Phone") }.status)
            }
        }
    }
}
