package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import java.security.MessageDigest
import java.util.Properties
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

class PairedCacheTest {
    private val root = createTempDirectory()
    private val installation = Uuid.random()
    private val account = Uuid.random()
    private val site = Uuid.random()
    private val device = Uuid.random()
    private val plant = Uuid.random()
    private val file = Uuid.random()
    private var plantVersion = 2L
    private val png = java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )
    private val ids = listOf(file)
    private var time = Instant.parse("2026-01-03T00:00:00Z").toEpochMilliseconds()
    private val clock = object : Clock {
        override fun now() = Instant.fromEpochMilliseconds(time)
    }
    private val expiry = "2026-01-04T00:00:00Z"
    private var directory = JournalAccess(
        account.toString(), device.toString(), listOf(site.toString()), expiry, "d".repeat(64),
    )
    private val bytes = ByteArray(300_025) { (it % 256).toByte() }
    private val digest = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private var metadata = RemoteFile(file.toString(), "note.txt", "Note", bytes.size, 1, "text/plain", digest)
    private var ticketStatus = HttpStatusCode.OK
    private var checks = 0
    private var transfer: MockRequestHandler = { error("Unexpected request to ${it.url.encodedPath}") }
    private suspend fun PairedCache.galleryPermission(): PhotoPermission {
        refreshGallery(sync.access())
        val target = gallery()!!.plants.single()
        return permission(target.id, target.version)
    }

    private val engine = MockEngine { request ->
        when (request.url.encodedPath.removePrefix("/api/v1/account/mobile-devices/")) {
            "offline-sites" -> respond("""{"data":${Json.encodeToString(directory)}}""")
            "offline-plants" -> {
                assertEquals(directory.version, request.url.parameters["version"])
                respond("""{"data":{"plants":[
                    {"id":"$plant","version":$plantVersion,"canPhotograph":true},
                    {"id":"${Uuid.random()}","version":1,"canPhotograph":false}
                ]}}""")
            }
            "offline-files/selection" -> {
                val input = request.body.toByteArray().decodeToString()
                if (input.contains("\"ticket\"")) {
                    assertEquals("""{"ticket":"scope"}""", input)
                    checks++
                    respond("""{"data":{"valid":true}}""", ticketStatus)
                } else {
                    assertEquals("""{"ids":["$file"]}""", input)
                    respond("""{"data":{"files":[${Json.encodeToString(metadata)}],"ticket":"scope","expiresAt":"$expiry"}}""")
                }
            }
            else -> transfer(request)
        }
    }
    private val server = ServerSites(Url("https://server.example.test"), engine)
    private val vault = object : SnapshotVault {
        private val key = KeyGenerator.getInstance("AES").generateKey()
        override fun seal(context: String, data: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(context.encodeToByteArray())
            return cipher.iv + cipher.doFinal(data)
        }
        override fun open(context: String, sealed: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, sealed, 0, 12))
            cipher.updateAAD(context.encodeToByteArray())
            return cipher.doFinal(sealed, 12, sealed.size - 12)
        }
    }

    private fun session(client: Uuid = device) = PairedSync(server, installation, account, client, { key ->
        val path = key.directory(root.toString())
        JdbcSqliteDriver("jdbc:sqlite:$path/profile.sqlite", Properties(), ProfileDatabase.Schema)
    }, clock)

    private suspend fun cache(client: Uuid = device, test: suspend PairedCache.() -> Unit) =
        session(client).use { PairedCache(it, vault).test() }

    @AfterTest fun finish() {
        server.close()
        engine.close()
        root.toFile().deleteRecursively()
    }

    private suspend fun interrupt() {
        transfer = {
            assertEquals("/api/v1/account/mobile-devices/offline-files/$file", it.url.encodedPath)
            assertNull(it.headers[HttpHeaders.Range])
            respond(bytes.copyOf(262_150))
        }
        cache {
            assertEquals(503, assertFailsWith<SyncFailure> { downloadFiles(ids) }.status)
            assertNull(file(file))
            assertEquals(0, checks)
        }
    }

    @Test
    fun restartResumesAtLastCompleteBlockAndRequiresRevalidation() = runBlocking {
        interrupt()
        transfer = {
            assertEquals("bytes=262144-", it.headers[HttpHeaders.Range])
            assertEquals("\"$digest\"", it.headers[HttpHeaders.IfRange])
            respond(bytes.copyOfRange(262_144, bytes.size), HttpStatusCode.PartialContent, headersOf(
                HttpHeaders.ContentRange to listOf("bytes 262144-300024/300025"),
                HttpHeaders.ETag to listOf("\"$digest\""),
            ))
        }
        cache { downloadFiles(ids) }
        assertEquals(1, checks)
        cache(Uuid.random()) { assertNull(file(file)) }
        cache {
            assertEquals(listOf(metadata), files())
            assertContentEquals(bytes, file(file))
            transfer = { error("A verified file should not be downloaded twice") }
            ticketStatus = HttpStatusCode.Conflict
            assertEquals(409, assertFailsWith<SyncFailure> { downloadFiles(ids) }.status)
            assertNull(file(file))
            assertTrue(db.storedFiles(scope).executeAsList().isEmpty())
        }
    }

    @Test
    fun desktopDownloadSurvivesOnlyUnrelatedGrantChanges() = runBlocking {
        directory = directory.copy(fileVersion = "1".repeat(64))
        interrupt()
        directory = directory.copy(version = "2".repeat(64))
        transfer = {
            assertEquals("bytes=262144-", it.headers[HttpHeaders.Range])
            respond(bytes.copyOfRange(262_144, bytes.size), HttpStatusCode.PartialContent, headersOf(
                HttpHeaders.ContentRange to listOf("bytes 262144-300024/300025"),
                HttpHeaders.ETag to listOf("\"$digest\""),
            ))
        }
        cache {
            val access = sync.access()
            downloadFiles(ids, access, assertNotNull(selection()))
            assertContentEquals(bytes, file(file))
        }
        directory = directory.copy(version = "3".repeat(64))
        cache {
            sync.access()
            assertContentEquals(bytes, file(file))
            directory = directory.copy(fileVersion = "4".repeat(64))
            sync.access()
            assertNull(file(file))
            assertTrue(db.storedFiles(scope).executeAsList().isEmpty())
        }
    }

    @Test
    fun shorteningFileAccessClearsPartialBytesDespiteAStableRevision() = runBlocking {
        directory = directory.copy(fileVersion = "a".repeat(64))
        interrupt()
        directory = directory.copy(expiresAt = "2026-01-03T00:01:00Z")
        cache {
            sync.access()
            assertNull(selection())
            assertTrue(db.storedFiles(scope).executeAsList().isEmpty())
        }
    }

    @Test
    fun fullResponsesReplacePrefixesAndNewRevisionsNeverReuseOldBytes() = runBlocking {
        interrupt()
        transfer = {
            assertNotNull(it.headers[HttpHeaders.Range])
            respond(bytes)
        }
        cache {
            downloadFiles(ids)
            assertContentEquals(bytes, file(file))
            metadata = metadata.copy(version = 2)
            transfer = {
                assertNull(it.headers[HttpHeaders.Range])
                respond(bytes.reversedArray())
            }
            assertEquals(409, assertFailsWith<SyncFailure> { downloadFiles(ids) }.status)
            assertNull(file(file))
            assertEquals(1, checks)
        }
    }

    @Test
    fun invalidRangeAndOversizeSelectionCannotPublishBytes() = runBlocking {
        interrupt()
        transfer = {
            respond(bytes.copyOfRange(262_144, bytes.size), HttpStatusCode.PartialContent, headersOf(
                HttpHeaders.ContentRange to listOf("bytes 0-300024/300025"),
                HttpHeaders.ETag to listOf("\"$digest\""),
            ))
        }
        cache {
            assertEquals(409, assertFailsWith<SyncFailure> { downloadFiles(ids) }.status)
            assertEquals(422, assertFailsWith<SyncFailure> { downloadFiles(ids + ids) }.status)
            metadata = metadata.copy(size = 2 * 1024 * 1024 + 1)
            assertEquals(502, assertFailsWith<SyncFailure> { downloadFiles(ids) }.status)
            assertTrue(files().isEmpty())
            assertEquals(0, checks)
        }
    }

    private fun entry(id: Uuid, title: String): String =
        """{"type":"upsert","id":"$id","site_id":"$site","title":"$title","body":"Note","occurred_at":"2026-01-02T09:10:11.123456Z"}"""

    private fun page(cursor: String, changes: String, more: Boolean = false) =
        """{"data":{"cursor":"$cursor","hasMore":$more,"changes":[$changes]}}"""

    @Test
    fun pagesCommitTogetherAndRemoteRemovalDoesNotDiscardLocalNotes() = runBlocking {
        val first = Uuid.random()
        val second = Uuid.random()
        transfer = {
            assertNull(it.url.parameters["cursor"])
            assertEquals(directory.version, it.url.parameters["version"])
            respond(page("A", entry(first, "First")))
        }
        cache {
            sync.enqueue(directory, site, "Local", "Pending")
            refreshJournal()
        }
        var online = false
        transfer = {
            when (it.url.parameters["cursor"]) {
                "A" -> respond(page("B", """{"type":"remove","id":"$first"},${entry(second, "Old")}""", true))
                "B" -> if (online) respond(page("C", entry(second, "Updated"))) else respond("", HttpStatusCode.ServiceUnavailable)
                else -> error("Wrong cursor")
            }
        }
        cache {
            assertEquals(503, assertFailsWith<SyncFailure> { refreshJournal() }.status)
            assertEquals("First", journal()!!.entries.single().title)
        }
        online = true
        cache {
            refreshJournal()
            assertEquals("Updated", journal()!!.entries.single().title)
            assertEquals("C", journal()!!.cursor)
            assertEquals("Local", sync.pending().single().title)
        }
    }

    @Test
    fun fullJournalRestoresOlderNotesAfterRemovalOrBackdating() = runBlocking {
        val ids = List(52) { Uuid.random() }.sortedByDescending { it.toString() }
        val notes = ids.mapIndexed { i, id -> entry(id, "Entry $i") }
        var snapshots = 0
        transfer = {
            when (it.url.parameters["cursor"]) {
                null -> when (++snapshots) {
                    1 -> respond(page("A", notes.take(50).joinToString(",")))
                    2 -> respond("", HttpStatusCode.ServiceUnavailable)
                    3 -> respond(page("C", notes.subList(1, 51).joinToString(",")))
                    4 -> respond(page("D", notes.drop(2).joinToString(",")))
                    else -> error("Unnecessary download")
                }
                "A" -> respond(page("B", entry(ids[0], "Renamed")))
                "B" -> respond(page("removed", """{"type":"remove","id":"${ids[0]}"}"""))
                "C" -> respond(page("backdated", notes[1].replace("2026-01-02", "2026-01-01")))
                else -> error("Wrong cursor")
            }
        }
        cache {
            refreshJournal()
            refreshJournal()
            assertEquals("Renamed", journal()!!.entries.first().title)
            assertEquals(1, snapshots)
            sync.enqueue(directory, site, "Local", "Pending")
            assertEquals(503, assertFailsWith<SyncFailure> { refreshJournal() }.status)
            assertEquals("B", journal()!!.cursor)
            assertEquals("Renamed", journal()!!.entries.first().title)
        }
        cache {
            refreshJournal()
            assertEquals(ids.subList(1, 51).map { it.toString() }, journal()!!.entries.map { it.id })
            refreshJournal()
            assertEquals(ids.drop(2).map { it.toString() }, journal()!!.entries.map { it.id })
            assertEquals("Local", sync.pending().single().title)
        }
    }

    @Test
    fun staleCursorRecoversOnceAndExpiredDataIsHidden() = runBlocking {
        val id = Uuid.random()
        var queries = 0
        transfer = {
            queries++
            if (it.url.parameters["cursor"] == "A") respond("", HttpStatusCode.Conflict)
            else respond(page(if (queries == 1) "A" else "B", entry(id, "Remote")))
        }
        cache {
            refreshJournal()
            refreshJournal()
            assertEquals(3, queries)
            assertEquals("B", journal()!!.cursor)
            transfer = { respond(bytes) }
            downloadFiles(ids)
            time += 86_400_000
            assertNull(journal())
            assertNull(file(file))
        }
    }

    @Test
    fun accessDenialInvalidatesAllRemoteCopiesAndPreservesTheQueue() = runBlocking {
        cache {
            sync.enqueue(directory, site, "Draft", "Pending")
            transfer = { respond(bytes) }
            downloadFiles(ids)
            transfer = { respond(page("A", entry(Uuid.random(), "Remote"))) }
            refreshJournal()
            transfer = { respond("", HttpStatusCode.Forbidden) }
            assertEquals(403, assertFailsWith<SyncFailure> { refreshJournal() }.status)
        }
        cache {
            assertNull(journal())
            assertNull(file(file))
            assertTrue(db.storedFiles(scope).executeAsList().isEmpty())
            assertEquals("Pending", sync.pending().single().body)
        }
    }

    @Test
    fun staleSnapshotCannotReadAReplacementAndOversizePublishKeepsLastGoodCopy() = runBlocking {
        cache {
            val first = Refresh("journal", directory)
            first.publish("first".encodeToByteArray())
            val stale = current("journal")!!
            val next = Refresh("journal", directory)
            next.publish("second".encodeToByteArray())
            assertEquals(409, assertFailsWith<SyncFailure> { read(stale) }.status)
            val oversized = ByteArray(6 * 1024 * 1024 + 1)
            assertEquals(413, assertFailsWith<SyncFailure> { next.publish(oversized) }.status)
            assertEquals("second", read(current("journal")!!).decodeToString())
        }
    }

    @Test
    fun delayedRefreshCannotOverwriteNewerJournal() = runBlocking {
        val waiting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val id = Uuid.random()
        transfer = {
            if (waiting.complete(Unit)) {
                release.await()
                respond(page("A", entry(id, "Stale")))
            } else respond(page("B", entry(id, "Current")))
        }
        withTimeout(5_000) {
            val late = async { cache { assertEquals(412, assertFailsWith<SyncFailure> { refreshJournal() }.status) } }
            waiting.await()
            cache { refreshJournal() }
            release.complete(Unit)
            late.await()
        }
        cache { assertEquals("Current", journal()!!.entries.single().title) }
    }

    @Test
    fun fileTransferHandlesSmallNetworkWritesAndRechecksDirectoryAccess() = runBlocking {
        withTimeout(5_000) {
            val channel = ByteChannel(autoFlush = true)
            transfer = { respond(channel) }
            launch {
                for (offset in bytes.indices step 8192) {
                    channel.writeFully(bytes, offset, minOf(offset + 8192, bytes.size))
                }
                channel.flushAndClose()
            }
            cache {
                downloadFiles(ids)
                assertContentEquals(bytes, file(file))
                transfer = { respond(page("A", entry(Uuid.random(), "Before"))) }
                refreshJournal()
                directory = directory.copy(version = "b".repeat(64), journalSiteIds = emptyList())
                sync.access()
                assertNull(journal())
                assertNull(file(file))
                assertEquals(403, assertFailsWith<SyncFailure> { refreshJournal() }.status)
                assertNull(journal())
            }
        }
    }

    @Test
    fun lostPhotoReceiptReplaysSameIdVersionAndDataThenRemovesOnlySentBytes() = runBlocking {
        var upload = ""
        val photo = png.copyOf(png.size - 12) + ByteArray(300_000) + png.takeLast(12).toByteArray()
        val document = Uuid.random()
        var attempts = 0
        transfer = {
            assertEquals("/api/v1/account/mobile-devices/offline-attachments/$plant", it.url.encodedPath)
            val payload = it.body.toByteArray().toString(Charsets.ISO_8859_1)
            fun field(name: String) = payload.substringAfter("name=\"$name\"").substringAfter("\r\n\r\n").substringBefore("\r\n")
            assertEquals(upload, field("upload_id"))
            assertEquals(account.toString(), field("account_id"))
            assertEquals(device.toString(), field("device_id"))
            assertEquals("2", field("version"))
            assertEquals("1", field("gallery"))
            assertTrue("photo-$upload.png" in payload)
            assertTrue(photo.toString(Charsets.ISO_8859_1) in payload)
            if (++attempts == 1) throw kotlin.coroutines.cancellation.CancellationException("Receipt lost")
            respond("""{"data":{"id":"$document","gallery":true}}""")
        }
        cache {
            val permission = galleryPermission()
            upload = enqueuePhoto(permission, photo)
            assertFailsWith<kotlin.coroutines.cancellation.CancellationException> { flushPhotos() }
            assertNull(sync.lastSent())
        }
        plantVersion++
        cache {
            assertEquals(upload, sync.pendingPhotos().single().upload_id)
            flushPhotos()
            assertTrue(sync.pendingPhotos().isEmpty())
            assertEquals(time, sync.lastSent())
            flushPhotos()
            assertEquals(2, attempts)
        }
    }

    @Test
    fun photoConfirmedByAnotherWorkerDuringTheBatchIsNotSentAgainOrMarkedDamaged() = runBlocking {
        cache {
            val permission = galleryPermission()
            enqueuePhoto(permission, png)
            val second = enqueuePhoto(permission, png)
            var requests = 0
            transfer = {
                requests++
                session().use { other ->
                    other.photos.transaction {
                        val receipt = Uuid.random().toString()
                        assertEquals(1L, other.photos.acknowledge(receipt, time, other.scope, second).value)
                        other.photos.removeBlocks(second)
                    }
                }
                respond("""{"data":{"id":"${Uuid.random()}","gallery":true}}""")
            }
            flushPhotos()
            assertEquals(1, requests)
            assertTrue(sync.pendingPhotos().isEmpty())
            assertEquals(time, sync.lastSent())
        }
    }

    @Test
    fun versionConflictNeedsExplicitConfirmationAndCannotBeResolvedTwice() = runBlocking {
        transfer = { respond("", HttpStatusCode.Conflict) }
        cache {
            val permission = galleryPermission()
            assertFailsWith<LocalFailure> { enqueuePhoto(permission, bytes) }
            assertFailsWith<LocalFailure> { enqueuePhoto(permission, ByteArray(2_097_153)) }
            enqueuePhoto(permission, png)
            flushPhotos()
        }
        plantVersion++
        cache {
            transfer = { error("A paused upload must not run automatically") }
            flushPhotos()
            val paused = sync.pendingPhotos().single()
            assertEquals("operationConflict", paused.error)
            assertNull(paused.retry_at)
            val fresh = galleryPermission()
            assertFalse(sync.retryPhoto(paused, fresh.copy(plant = Uuid.random())))
            assertTrue(sync.retryPhoto(paused, fresh))
            assertFalse(sync.discardPausedPhoto(paused))
            assertEquals(plantVersion, sync.pendingPhotos().single().version)
            transfer = { respond("", HttpStatusCode.NotFound) }
            flushPhotos()
            val missing = sync.pendingPhotos().single()
            assertEquals("photoUnavailable", missing.error)
            assertFalse(sync.retryPhoto(paused, fresh))
            assertTrue(sync.discardPausedPhoto(missing))
            assertTrue(sync.pendingPhotos().isEmpty())
        }
    }

    @Test
    fun fullPhotoQueuePreservesBothFilesAndRecoversSpaceAfterAcknowledgment() = runBlocking {
        val full = png.copyOf(png.size - 12) + ByteArray(2_097_152 - png.size) + png.takeLast(12).toByteArray()
        cache {
            val permission = galleryPermission()
            val ids = List(2) { enqueuePhoto(permission, full) }
            assertEquals("queueFull", assertFailsWith<LocalFailure> { enqueuePhoto(permission, png) }.code)
            assertEquals(ids, sync.pendingPhotos().map { it.upload_id })
            transfer = { respond("""{"data":{"id":"${Uuid.random()}","gallery":true}}""") }
            flushPhotos()
            assertTrue(sync.pendingPhotos().isEmpty())
            enqueuePhoto(permission, png)
            assertEquals(png.size.toLong(), sync.pendingPhotos().single().byte_count)
        }
    }

    @Test
    fun expiredPermissionOrWrongDeviceCannotQueueAPhotoAndDraftLimitIsShared() = runBlocking {
        val permission = session().use { PairedCache(it, vault).galleryPermission() }
        cache(Uuid.random()) {
            assertEquals(403, assertFailsWith<SyncFailure> { enqueuePhoto(permission, png) }.status)
        }
        cache {
            repeat(19) { sync.enqueue(directory, site, "Local", "Pending $it") }
            enqueuePhoto(permission, png)
            assertEquals("queueFull", assertFailsWith<LocalFailure> { enqueuePhoto(permission, png) }.code)
            assertEquals("queueFull", assertFailsWith<LocalFailure> { sync.enqueue(directory, site, "One", "Extra") }.code)
            time += 86_400_000
            assertEquals(403, assertFailsWith<SyncFailure> { enqueuePhoto(permission, png) }.status)
        }
    }
}
