package app.canabicultarr.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpStatusCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking

class ServerWebHandoffTest {
    private val session = NativeSession(
        "https://server.example.test", Uuid.random().toString(), Uuid.random().toString(), Uuid.random().toString(),
        "2099-01-01T00:00:00Z", "c".repeat(64), newCacheKey(),
    )

    @Test fun authorizedHandoffsKeepRecordIdsAndRemotePathsOutOfBrowserLinks() = runBlocking {
        val plant = Uuid.random().toString()
        val event = Uuid.random().toString()
        val action = "$plant:4:2:"
        MockEngine {
            respond("""{"data":{"webPath":"//other.example/path","rows":[{"label":"serverMoreStock","warning":true}]}}""")
        }.use { engine ->
            ServerSites(instanceOrigin(session.origin), engine, session).use { sites ->
                suspend fun check(path: String, screen: String, id: String = "") {
                    val panel = sites.workspace(RecordRequest.Workspace(screen, id)).panel!!
                    assertEquals(path, panel.webPath, screen)
                }
                check("/plants", "serverRecordStage", "${action}repot_growth:$event")
                check("/plants", "serverWeighPlant", "${action}start_maturation:$event")
                check("/plants", "serverFertilizePlant", "${action}watered:$event")
                check("/files", "serverEventFiles", "$plant:$event:2")
                check("/files/document/$event", "serverFile", event)
                assertEquals(422, sites.workspace(RecordRequest.Workspace("serverFile", "bad")).status)
                check("/files", "serverFolders", event)
                check("/hardware/device/$event", "serverDevice", event)
                check("/integrations/http/channel/$event", "serverLinkHttp", event)
                check("/integrations/http/source/$event", "serverSource", "http:$event")
                check("/users/edit/$event", "serverUser", event)
                check("/access-profiles/edit/$event", "serverProfile", event)
                check("/account/security", "serverSecurity")
                check("/account/security", "serverPasskeys")
                check("/access-profiles/edit/$event", "serverProfileUsers", event)
                for (screen in listOf("serverUser", "serverDevice", "serverLinkHttp", "serverProfile")) {
                    assertEquals(422, sites.workspace(RecordRequest.Workspace(screen, "..")).status)
                }
                check("/account/notifications", "serverPreferences", "3")
                check("/settings/notifications", "serverNotifications", "4")
                check("/journal/notifications", "serverDeliveries")
                check("/settings/connections", "serverConnections")
                check("/settings/lifecycle", "serverStage", "growth:3")
                check("", "serverConnection", "unknown")
            }
        }
    }

    @Test fun deniedFilesNeverProvideAWebShortcut() = runBlocking {
        MockEngine {
            respond("""{"data":{"webPath":"/files"}}""", status = HttpStatusCode.Forbidden)
        }.use { engine ->
            ServerSites(instanceOrigin(session.origin), engine, session).use { sites ->
                val error = assertFailsWith<SyncFailure> { sites.workspace(RecordRequest.Workspace("serverFiles")) }
                assertEquals(403, error.status)
            }
        }
    }
}
