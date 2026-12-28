package app.canabicultarr.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

class ServerSitesTest {
    private val origin = Url("https://server.example.test")

    @Test
    fun sendNormalizedNamesAndReadTheActualLaravelEnvelopes() = runBlocking {
        val record = """{"id":"12","name":"South","kind":"site"}"""
        val engine = MockEngine { request ->
            assertEquals("/api/v1/sites", request.url.encodedPath)
            if (request.method == HttpMethod.Post) {
                assertEquals("""{"name":"South"}""", request.body.toByteArray().decodeToString())
                respond("""{"data":$record}""", HttpStatusCode.Created)
            } else {
                assertEquals("2", request.url.parameters["page"])
                assertEquals("4", request.url.parameters["per_page"])
                respond("""{"data":[$record],"meta":{"total":9},"links":{"next":"https://server.example.test/api/v1/sites?page=3"}}""")
            }
        }
        engine.use {
            ServerSites(origin, engine).use { server ->
                val created = server.execute(SiteRequest.Create(" South "))
                assertEquals(SiteResult(201, listOf(Site("12", "South"))), created)
                assertEquals(SiteResult(200, created.data, hasNext = true), server.execute(SiteRequest.ListPage(2, 4)))
            }
        }
    }

    @Test
    fun rejectRedirectsAndInvalidBodiesPreserveAccessDenialsAndCancellation() = runBlocking {
        val destinations = mutableListOf<String>()
        val engine = MockEngine { request ->
            destinations += request.url.host
            when (request.url.parameters["page"]) {
                "1" -> respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, "https://other.example.test"))
                "2" -> respond("private error", HttpStatusCode.Forbidden)
                "3" -> respond("<html>login</html>")
                "4" -> respond(" ".repeat(1_048_577) + """{"data":[],"links":{}}""")
                else -> throw CancellationException()
            }
        }
        engine.use {
            ServerSites(origin, engine).use { server ->
                assertEquals(502, server.execute(SiteRequest.ListPage(1)).status)
                assertEquals(SiteResult(403, error = "accessDenied"), server.execute(SiteRequest.ListPage(2)))
                assertEquals(502, server.execute(SiteRequest.ListPage(3)).status)
                assertEquals(502, server.execute(SiteRequest.ListPage(4)).status)
                assertFailsWith<CancellationException> { server.execute(SiteRequest.ListPage(5)) }
                assertEquals(List(5) { origin.host }, destinations)
            }
        }
    }
}
