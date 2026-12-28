package app.canabicultarr.engine

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking

class ServerDeviceEditorsTest {
    private val session = NativeSession(
        "https://server.example.test", Uuid.random().toString(), Uuid.random().toString(), Uuid.random().toString(),
        "2099-01-01T00:00:00Z", "c".repeat(64), newCacheKey(),
    )

    @Test
    fun editorValidatesSourceAndVersionBeforeSendingAndOnlyUsesLocalWebPaths() = runBlocking {
        val link = Uuid.random().toString()
        val edit = RecordRequest.Workspace("serverEditSource", id = "bluetooth:$link:3")
        var requests = 0
        MockEngine {
            requests++
            respond("""{"data":{"values":{"is_enabled":"true","confirm":"false"}}}""")
        }.use { client ->
            ServerSites(instanceOrigin(session.origin), client, session).use { sites ->
                val panel = sites.workspace(edit).panel!!
                assertEquals("/integrations/bluetooth", panel.webPath)
                assertEquals(listOf("is_enabled", "confirm"), panel.fields.map { it.key })
                assertTrue(panel.fields.all { it.kind == "toggle" })
                for (id in listOf("mqtt:$link:0", "unknown:$link:2", "http:$link", "homebridge:$link:1:extra")) {
                    assertEquals(422, sites.workspace(edit.copy(id = id)).status)
                }
                val unconfirmed = mapOf("is_enabled" to "false", "confirm" to "false")
                assertEquals(422, sites.workspace(edit.copy(save = true, values = unconfirmed)).status)
                assertEquals(1, requests)
            }
        }
    }

    @Test
    fun providerActionsRequireAnAllowedIntegrationAndExplicitConfirmation() = runBlocking {
        val record = Uuid.random().toString()
        val discovery = Uuid.random().toString()
        val confirmations = mapOf(
            "serverImportRemote" to "homebridge:$record",
            "serverCollectSource" to "home_assistant:$record:3",
            "serverRevokeHttp" to "http:$record:1",
            "serverRemoveSource" to "mqtt:$record:1",
            "serverScanBluetooth" to record,
            "serverPairBluetooth" to "$discovery:$record:" + Uuid.random().toString(),
            "serverReadBluetooth" to "$record:2:$discovery",
            "serverUnpairBluetooth" to "$record:2",
            "serverLinkMqtt" to record,
        )
        var requests = 0
        MockEngine {
            requests++
            respond("""{"data":{"saved":true}}""")
        }.use { client ->
            ServerSites(instanceOrigin(session.origin), client, session).use { sites ->
                for ((screen, id) in confirmations) {
                    val values = buildMap {
                        put("confirm", "true")
                        if (screen == "serverLinkMqtt") put("topic", "test/sensor")
                    }
                    val request = RecordRequest.Workspace(screen, id, save = true, values = values)
                    assertEquals(422, sites.workspace(request.copy(id = "$id:extra")).status, screen)
                    assertEquals(422, sites.workspace(request.copy(values = values + ("confirm" to "false"))).status, screen)
                    assertEquals(200, sites.workspace(request).status, screen)
                }
                assertEquals(confirmations.size, requests)
            }
        }
    }

    @Test
    fun channelKeyIsOnlyEditableOnCreationAndTasksRequireADeviceRevisionAndConfirmation() = runBlocking {
        val asset = Uuid.random().toString()
        val record = Uuid.random().toString()
        val hash = "d".repeat(16)
        val add = RecordRequest.Workspace("serverAddChannel", id = "$asset:$record:$hash", save = true, values = mapOf(
            "channel_key" to "probe", "name" to "Probe", "description" to "", "expected_interval_seconds" to "",
            "is_enabled" to "true", "confirm" to "true",
        ))
        val complete = RecordRequest.Workspace("serverCompleteTask", id = "$asset:$record:3",
            save = true, values = mapOf("confirm" to "true"))
        var requests = 0
        MockEngine {
            requests++
            respond("""{"data":{"saved":true}}""")
        }.use { client ->
            ServerSites(instanceOrigin(session.origin), client, session).use { sites ->
                assertEquals(200, sites.workspace(add).status)
                val edit = add.copy(screen = "serverEditChannel", id = "$record:$hash")
                assertEquals(422, sites.workspace(edit).status)
                assertEquals(200, sites.workspace(edit.copy(values = edit.values - "channel_key")).status)
                assertEquals(422, sites.workspace(complete.copy(id = "$asset:$record")).status)
                assertEquals(422, sites.workspace(complete.copy(values = mapOf("confirm" to "false"))).status)
                assertEquals(200, sites.workspace(complete).status)
                assertEquals(3, requests)
            }
        }
    }
}
