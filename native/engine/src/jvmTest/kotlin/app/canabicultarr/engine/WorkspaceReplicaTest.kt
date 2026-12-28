package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*

class WorkspaceReplicaTest {
    private val root = createTempDirectory()
    private val plant = Uuid.random().toString()
    private val home = Workspace("serverHome")
    private val edit = Workspace("serverEditPlant", "$plant:1")
    private val session = NativeSession(
        "https://server.example.test", Uuid.random().toString(), Uuid.random().toString(), Uuid.random().toString(),
        "2027-02-01T00:00:00Z", "a".repeat(64), newCacheKey(),
    )
    private var time = Instant.parse("2027-01-03T00:00:00Z").toEpochMilliseconds()
    private val clock = object : Clock { override fun now() = Instant.fromEpochMilliseconds(time) }
    private var access = JournalAccess(session.accountId, session.deviceId, emptyList(),
        "2027-01-15T00:00:00Z", "a".repeat(64), workspaceEnabled = true)
    private var offline = false
    private var throttled = false
    private var lost = false
    private var deny = false
    private var revision = 1
    private var name = "Fern"
    private var notes = "Private notes"
    private val submissions = mutableListOf<String>()
    private val receipts = mutableSetOf<String>()

    private suspend fun <T> open(action: suspend NativeProfile.() -> T): T {
        MockEngine { call ->
            if (deny) return@MockEngine respond("", HttpStatusCode.Forbidden)
            if (offline) return@MockEngine respond("", HttpStatusCode.ServiceUnavailable)
            val body = when (call.url.encodedPath.substringAfterLast('/')) {
                "offline-sites" -> Json.encodeToString(access)
                "offline-journal" -> """{"changes":[],"cursor":"cursor","hasMore":false}"""
                "workspace" -> {
                    if (throttled) return@MockEngine respond("", HttpStatusCode.TooManyRequests)
                    val request = Json.parseToJsonElement(call.body.toByteArray().decodeToString()).jsonObject
                    val screen = request.getValue("screen").jsonPrimitive.content
                    val id = request.getValue("id").jsonPrimitive.content
                    if (request.getValue("save").jsonPrimitive.boolean) {
                        val operation = request.getValue("operationId").jsonPrimitive.content
                        assertNotNull(Uuid.parseOrNull(operation))
                        assertEquals(Instant.parse("2027-01-03T00:00:00Z").toEpochMilliseconds(),
                            request.getValue("occurredAt").jsonPrimitive.long)
                        submissions.add(operation)
                        if (operation !in receipts) {
                            if (id != "$plant:$revision") return@MockEngine respond("", HttpStatusCode.Conflict)
                            val values = request.getValue("values").jsonObject
                            if (screen == "serverEditPlant") {
                                name = values.getValue("name").jsonPrimitive.content
                                notes = values.getValue("notes").jsonPrimitive.content
                            }
                            revision++
                            receipts.add(operation)
                        }
                        if (lost) return@MockEngine respond("", HttpStatusCode.BadGateway)
                        """{"saved":true}"""
                    } else when (screen) {
                        "serverHome" -> """{"rows":[{"screen":"serverPlant","id":"$plant","name":"Fern"}]}"""
                        "serverPlant" -> """{"subject":"$name","rows":[{"screen":"serverEditPlant","id":"$plant:$revision"}]}"""
                        "serverEditPlant" -> """{"subject":"$name","values":{"name":"$name","notes":"$notes"}}"""
                        "serverDeletePlant", "serverRemoveReminder" -> """{"subject":"$name","values":{"confirm":"false"}}"""
                        "serverAccount" -> """{"subject":"Do not cache"}"""
                        "serverAddReminder" -> """{"subject":"$name","values":{"name":"","date":""}}"""
                        else -> error(screen)
                    }
                }
                else -> return@MockEngine respond("", HttpStatusCode.NotFound)
            }
            respond("""{"data":$body}""")
        }.use { engine ->
            ServerSites(instanceOrigin(session.origin), engine, session, clock).use { server ->
                NativeProfile(server) { key ->
                    val path = key.directory(root.toString())
                    JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
                }.use { return it.action() }
            }
        }
    }

    private fun draft() = edit.copy(save = true, values = mapOf("name" to "Moss", "notes" to "Private notes"))
    private suspend fun ready() = open {
        assertTrue(refresh().workspaceEnabled)
        assertEquals(200, workspace(home).status)
        val plantPage = workspace(Workspace("serverPlant", plant)).panel!!
        val prepare = plantPage.rows.single { it.screen == "serverOfflinePrepare" }
        assertEquals(200, workspace(Workspace(prepare.screen, prepare.id)).status)
    }

    @Test fun throttledReadsUseTheCacheOrReportTheActualRateLimit() = runBlocking {
        ready()
        throttled = true
        open {
            assertEquals("offlineWorkspace", workspace(home).panel!!.rows.first().label)
            val missing = workspace(Workspace("serverStrains"))
            assertEquals(429, missing.status)
            assertEquals("rateLimited", missing.error)
            assertNull(missing.panel)
        }
    }

    @Test fun refreshUpdatesDetailsWithoutReplacingAnOpenEditorsBaseline() = runBlocking {
        ready()
        name = "Remote edit"
        time += 90_000
        open { refresh() }
        offline = true
        open {
            assertEquals("Remote edit", workspace(Workspace("serverPlant", plant)).panel!!.subject)
            assertEquals("Fern", workspace(edit).panel!!.fields.first().value)
        }
    }

    @Test fun cachedFormsAndEditsSurviveRestartButAreBoundToTheAccessRevision() = runBlocking {
        ready()
        open { assertEquals(200, workspace(Workspace("serverAccount")).status) }
        offline = true
        open {
            assertTrue(refresh().workspaceEnabled)
            assertEquals("offlineWorkspace", workspace(home).panel!!.rows.first().label)
            assertEquals("Fern", workspace(edit).panel!!.fields.first().value)
            assertNull(workspace(Workspace("serverAccount")).panel)
            assertEquals(200, workspace(draft()).status)
            assertEquals("offlineAlreadyQueued", workspace(draft()).error)
        }
        assertEquals(1, open { refresh() }.pendingBreakdown["offlineQueue"])
        assertTrue(root.toFile().walkTopDown().filter { it.isFile }.none { file ->
            val raw = file.readBytes().toString(Charsets.ISO_8859_1)
            "Private notes" in raw || "Moss" in raw
        })
        offline = false
        access = access.copy(version = "b".repeat(64))
        assertEquals(1, open { refresh() }.pending)
        assertTrue(submissions.isEmpty())
        open {
            val row = workspace(Workspace("serverOfflineQueue")).panel!!.rows.single()
            assertEquals("accessDenied", row.badge)
            assertTrue(row.name.isEmpty())
            assertEquals(422, workspace(Workspace("serverOfflineRetry", row.id)).status)
            val remove = Workspace("serverOfflineDiscard", row.id, save = true)
            assertEquals(422, workspace(remove).status)
            assertEquals(200, workspace(remove.copy(values = mapOf("confirm" to "true"))).status)
            assertEquals(0, refresh().pending)
        }
    }

    @Test fun idempotentRetryOfAnAcknowledgedChangeUsesTheSameOperationAcrossRestarts() = runBlocking {
        ready()
        lost = true
        assertEquals(200, open { workspace(draft()) }.status)
        lost = false
        time += 30_000
        assertEquals(0, open { refresh() }.pending)
        assertEquals(2, submissions.size)
        assertEquals(1, submissions.distinct().size)
        assertEquals(2, revision)
        assertEquals("Moss", name)
    }

    @Test fun conflictNeedsAReviewAndPreservesUneditedRemoteFields() = runBlocking {
        ready()
        offline = true
        assertEquals(200, open { workspace(draft()) }.status)
        offline = false
        revision++
        name = "Thyme"
        notes = "Another change"
        open {
            val review = refresh()
            assertEquals("offlineReview", review.issue)
            val row = workspace(Workspace("serverOfflineQueue")).panel!!.rows.single()
            assertEquals("serverChanged", row.badge)
            val compare = Workspace("serverOfflineMerge", row.id)
            val fields = workspace(compare).panel!!.fields
            assertEquals("offlineRemote", fields.first().value)
            fun merged(fields: List<Field>) = compare.copy(save = true,
                values = mapOf("name" to "offlineLocal", fields.last().key to "true"))
            val declined = merged(fields).copy(values = mapOf("name" to "offlineLocal", fields.last().key to "false"))
            assertEquals(422, workspace(declined).status)
            assertEquals("Thyme", name)
            revision++
            notes = "Latest notes"
            assertEquals(409, workspace(merged(fields)).status)
            assertEquals(200, workspace(merged(workspace(compare).panel!!.fields)).status)
            assertEquals(0, refresh().pending)
        }
        assertEquals("Moss", name)
        assertEquals("Latest notes", notes)
        assertEquals(2, submissions.distinct().size)
    }

    @Test fun deleteRequiresExplicitConfirmationAndOfflineAccessStopsAtExpiryAndRevocation() = runBlocking {
        ready()
        val remove = Workspace("serverDeletePlant", edit.id)
        assertEquals(200, open { workspace(remove) }.status)
        offline = true
        val save = remove.copy(save = true, values = mapOf("confirm" to "false"))
        assertEquals(422, open { workspace(save) }.status)
        assertEquals(200, open { workspace(save.copy(values = mapOf("confirm" to "true"))) }.status)
        time += 86_400_001
        assertEquals(403, open { workspace(home) }.status)
        offline = false
        assertEquals(0, open { refresh() }.pending)
        assertEquals(1, submissions.size)
        assertEquals(200, open { workspace(home) }.status)
        deny = true
        assertEquals(403, open { workspace(home) }.status)
        deny = false
        offline = true
        assertEquals(403, open { workspace(home) }.status)
    }
}
