package app.canabicultarr.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.TestTimeSource
import kotlinx.coroutines.runBlocking

class NativeUpdateTest {
    private val published = """{"tag_name":"v0.10.0","draft":false,"prerelease":false,"url":"https://ignored.invalid"}"""

    @Test
    fun onlySendAnAnonymousRequestAndCompareVersionsLocallyForTwelveHours() = runBlocking {
        val clock = TestTimeSource()
        val updates = StableReleases(clock)
        var requests = 0
        fun transport() = MockEngine { request ->
            requests++
            assertEquals(HttpMethod.Get, request.method)
            assertEquals("https://api.github.com/repos/kinouzero/canabicultarr/releases/latest", request.url.toString())
            assertNull(request.headers[HttpHeaders.Authorization])
            assertNull(request.headers[HttpHeaders.Cookie])
            respond(published)
        }
        for ((installed, status) in listOf(
            "0.9.9" to "Available", "0.10.0-rc.2" to "Available", "v0.10.0+build" to "Current",
            "1.0.0" to "Current", "" to "Unknown", "broken" to "Unknown",
        )) {
            assertEquals(NativeUpdate("serverAbout$status", "0.10.0"), updates.check(installed, ::transport))
        }
        clock += 11.hours
        updates.check("0.1.0", ::transport)
        assertEquals(1, requests)
        clock += 1.hours
        updates.check("0.1.0", ::transport)
        assertEquals(2, requests)
    }

    @Test
    fun rejectRedirectsMalformedTagsAndOversizedResponsesAndAllowRetry() = runBlocking {
        val updates = StableReleases()
        suspend fun check(body: String, status: Int = 200) = updates.check("0.9.0") {
            MockEngine { request ->
                assertEquals("api.github.com", request.url.host)
                respond(body, HttpStatusCode.fromValue(status), headersOf(HttpHeaders.Location, "https://ignored.invalid"))
            }
        }
        val unavailable = NativeUpdate("serverAboutUnavailable")
        assertEquals(unavailable, check(published, 302))
        assertEquals(NativeUpdate("serverAboutLimited"), check("", 429))
        assertEquals(NativeUpdate("serverAboutNoRelease"), check("", 404))
        assertEquals(unavailable, check("not JSON"))
        assertEquals(unavailable, check(published.replace("v0.10.0", "latest")))
        assertEquals(unavailable, check(published.replace("false", "true")))
        assertEquals(unavailable, check(published + " ".repeat(512 * 1024)))
        assertEquals(NativeUpdate("serverAboutAvailable", "0.10.0"), check(published))
    }
}
