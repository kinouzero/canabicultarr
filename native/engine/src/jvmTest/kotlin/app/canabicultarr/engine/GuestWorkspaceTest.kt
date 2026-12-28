package app.canabicultarr.engine

import app.canabicultarr.engine.RecordRequest.Workspace
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import kotlin.test.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json

class GuestWorkspaceTest {
    @Test fun clientKeepsDesktopPanelsSeparateFromLocalFilesAndServerActions() = runBlocking {
        val session = NativeSession("https://desktop.test", idForRecord(), idForRecord(), idForRecord(),
            "2099-01-01T00:00:00Z", "c".repeat(64), newCacheKey())
        val version = "b".repeat(64)
        var requests = 0
        var panel = Panel("guestHome")
        MockEngine { call ->
            requests++
            assertEquals(session.origin + "/api/v1/native/guest-workspace", call.url.toString())
            assertEquals("Bearer " + session.token, call.headers[HttpHeaders.Authorization])
            val body = Json.decodeFromString<GuestRequest>(call.body.toByteArray().decodeToString())
            assertEquals(version, body.version)
            assertEquals("serverHome", body.request.screen)
            respond("""{"data":{"panel":${Json.encodeToString(panel)}}}""")
        }.use { engine ->
            ServerSites(instanceOrigin(session.origin), engine, session).use { server ->
                val request = Workspace("serverHome")
                for (other in listOf(Workspace("home"), Workspace("serverAccount"),
                        Workspace("guestPlant", id = "../local"), Workspace("guestNewPlant", exportFormat = "csv"))) {
                    assertEquals(422, server.guestWorkspace(other, version, null).status)
                }
                assertEquals(0, requests)
                assertEquals(panel, server.guestWorkspace(request, version, null).panel)
                for (unsafe in listOf(
                    Panel("guestHome", webPath = "/settings"), Panel("serverHome"),
                    Panel("guestHome", rows = listOf(link("serverUsers", "serverUsers"))),
                    Panel("guestHome", rows = listOf(Row(thumbnail = "local-image"))),
                    Panel("guestHome", fields = listOf(Field("file", "name", "photo"))),
                )) {
                    panel = unsafe
                    assertEquals(502, assertFailsWith<SyncFailure> { server.guestWorkspace(request, version, null) }.status)
                }
            }
        }
    }
}
