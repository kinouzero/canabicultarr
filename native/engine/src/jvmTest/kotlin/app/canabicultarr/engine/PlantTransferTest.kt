package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.HttpStatusCode
import io.ktor.util.sha256
import java.util.Properties
import kotlin.io.path.createTempDirectory
import kotlin.test.*
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

class PlantTransferTest {
    private val work = createTempDirectory()
    private val root = work.toString()
    private val password = "test archive password"
    private val archive = work.resolve(PREVIOUS_ARCHIVE).toFile()
    private fun id() = Uuid.random().toString()
    private val session = NativeSession("https://server.example.test", id(), id(), id(),
        "2099-01-01T00:00:00Z", "a".repeat(64), newCacheKey())
    private val site = id()
    private val plant = id()
    private val ids = List(501) { id() }
    private val directory = JournalAccess(session.accountId, session.deviceId, listOf(site),
        "2099-01-01T00:00:00Z", "d".repeat(64), listOf(RemoteSite(site, "North")))
    private var count = 52
    private var note = "Checked"
    private var interrupted = false
    private var revoke = false
    private var repeated = false
    private var canCopy = true
    private val source = id()
    private val strainId = id()
    private var uploaded = false
    private var stageWeight: String? = null
    private var writes = 0
    private var corrupt = false
    private val time = 1767398400123L
    private val image = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j0wAAAABJRU5ErkJggg==")
    private val pdf = "%PDF-1.4\n%%EOF".encodeToByteArray()
    private fun file(data: ByteArray, name: String, type: String) =
        RemoteFile(id(), name, name, data.size, 1, type, sha256(data).toHexString())
    private val photo = file(image, "image.png", "image/png")
    private val manual = file(pdf, "manual.pdf", "application/pdf")
    private var attachments = emptyList<PlantFile>()
    private var downloads = 0
    private var damaged = false
    private var withPhoto = false

    @AfterTest fun cleanup() { work.toFile().deleteRecursively() }

    private fun open(key: ProfileKey = ProfileKey.Default) = JdbcSqliteDriver(
        "jdbc:sqlite:${key.directory(root)}/profile.sqlite",
        Properties().apply { setProperty("foreign_keys", "true") }, ProfileDatabase.Schema,
    )

    private fun rows(key: ProfileKey = ProfileKey.Default) = open(key).use {
        ProfileDatabase(it).recordsQueries.importedEntries(plant, ::journalEntry).executeAsList()
    }

    private fun event(i: Int): String {
        val phase = if (i == 0) "planned" else "growth"
        val kind = when (i) { 0 -> "created"; 1 -> "custom"; else -> "watered" }
        val text = if (i == 2) note else ""
        val id = if (repeated && i == 50) ids.first() else ids[i]
        val detail = when (i) {
            0 -> ""
            1 -> ""","name":"Transferred""""
            else -> ""","liters":"1.25","withFertilizer":false"""
        }
        return """{"id":"$id","version":${i + 1},"occurredAt":${1000 + i},"recordedAt":${2000 + i},"comment":"$text","action":{"kind":"$kind","phase":"$phase","changedStage":${i < 2}$detail}}"""
    }

    private suspend fun refresh(action: MediaAction): ConnectionState {
        val engine = MockEngine { request ->
            when (request.url.encodedPath.removePrefix("/api/v1/native/")) {
                "offline-sites" -> respond("""{"data":${Json.encodeToString(directory)}}""")
                "offline-journal" -> respond("""{"data":{"changes":[],"cursor":"current","hasMore":false}}""")
                "offline-files/${photo.id}", "offline-files/${manual.id}" -> {
                    downloads++
                    val bytes = if (request.url.encodedPath.endsWith(photo.id)) image else pdf
                    respond(if (damaged) bytes.copyOf().apply { set(2, 0) } else bytes)
                }
                "offline-plants/import" -> {
                    val raw = request.body.toByteArray().decodeToString()
                    assertFalse(raw.contains(password))
                    val multipart = !raw.startsWith("{")
                    val json = if (multipart) raw.substringAfter("\r\n\r\n").substringBefore("\r\n--") else raw
                    val payload = Json.parseToJsonElement(json).jsonObject
                    if (withPhoto) {
                        val manifest = payload.getValue("files").jsonArray.single().jsonObject
                        assertEquals(photo.sha256, manifest.getValue("sha256").jsonPrimitive.content)
                        assertEquals(ids[2], manifest.getValue("eventId").jsonPrimitive.content)
                        assertEquals(payload.getValue("preview").jsonPrimitive.content == "false", multipart)
                        if (multipart) {
                            assertTrue(raw.contains("photos[${ids[2]}]"))
                            assertTrue(raw.contains(image.decodeToString()))
                        }
                    }
                    assertEquals(site, payload.getValue("location").jsonObject.getValue("id").jsonPrimitive.content)
                    assertEquals(strainId, payload.getValue("strain").jsonObject.getValue("id").jsonPrimitive.content)
                    assertEquals(session.accountId, payload.getValue("account_id").jsonPrimitive.content)
                    assertEquals(session.deviceId, payload.getValue("device_id").jsonPrimitive.content)
                    val events = payload.getValue("events").jsonArray
                    if (payload.getValue("preview").jsonPrimitive.content == "true") {
                        assertTrue(events.isEmpty())
                        assertFalse(raw.contains("Sample note"))
                        val version = if (uploaded) 3 else null
                        val fileCount = payload["files"]?.jsonArray?.size ?: 0
                        respond("""{"data":{"stamp":"${"f".repeat(64)}","conflict":false,"files":$fileCount,"version":$version}}""")
                    } else {
                        assertTrue(archive.length() > 0)
                        assertEquals(listOf(ids[0], ids[1], ids[2]), events.map { it.jsonObject.getValue("id").jsonPrimitive.content })
                        assertEquals("Sample note", events[2].jsonObject.getValue("comment").jsonPrimitive.content)
                        assertEquals(stageWeight, events[1].jsonObject["weightGrams"]?.jsonPrimitive?.content)
                        assertFalse("weightGrams" in events[2].jsonObject)
                        assertEquals("f".repeat(64), payload.getValue("stamp").jsonPrimitive.content)
                        writes++
                        uploaded = true
                        if (interrupted) respond("", HttpStatusCode.ServiceUnavailable)
                        else respond("""{"data":{"id":"$source","version":3}}""", HttpStatusCode.Created)
                    }
                }
                "offline-plants/$source/history" -> {
                    assertTrue(uploaded)
                    val rows = (0..2).joinToString(",") { n ->
                        val comment = if (n != 2) "" else if (corrupt) "Revised" else "Sample note"
                        val stage = if (n == 0) "planned" else "growth"
                        val weight = if (n == 1 && stageWeight != null) ""","weightGrams":"$stageWeight"""" else ""
                        """{"id":"${ids[n]}","version":${n + 1},"occurredAt":${time + n},"recordedAt":${time + n},
                            "comment":"$comment","action":{"kind":"imported","phase":"$stage","changedStage":${n < 2}$weight}}"""
                    }
                    respond("""{"data":{"plant":{"id":"$source","version":3,"siteId":"$site","site":"North","name":"B",
                        "strain":"Target","createdAt":$time,"phase":"growth"},"events":[$rows],"hasMore":false,
                        "files":${Json.encodeToString(attachments)}}}""")
                }
                "offline-plants" -> respond("""{"data":{"creation":{"locations":[{"type":"site","id":"$site","name":"North"}],
                    "strains":[{"id":"$strainId","name":"Target"}]},"plants":[{"id":"$plant","version":$count,"canCopy":$canCopy,"canPhotograph":false,"name":"A"}]}}""")
                "offline-plants/$plant/history" -> {
                    assertEquals(directory.version, request.url.parameters["version"])
                    assertEquals(count.toString(), request.url.parameters["plant_version"])
                    val after = request.url.parameters["after"]?.toInt() ?: 0
                    if (revoke && work.toFile().list().orEmpty().any { it.endsWith(".tmp") }) {
                        respond("", HttpStatusCode.Forbidden)
                    } else if (interrupted && after > 0) {
                        respond("", HttpStatusCode.ServiceUnavailable)
                    } else {
                        val end = minOf(after + 50, count)
                        val rows = (after until end).joinToString(",") { event(it) }
                        val linked = if (after == 0) attachments else emptyList()
                        respond("""{"data":{"plant":{"id":"$plant","version":$count,"siteId":"$site","site":"North","name":"A","strain":"Sample","createdAt":900,"phase":"growth"},"files":${Json.encodeToString(linked)},"events":[$rows],"hasMore":${end < count}}}""")
                    }
                }
                else -> error("Unexpected endpoint")
            }
        }
        return engine.use {
            ServerSites(instanceOrigin(session.origin), engine, session).use { server ->
                NativeProfile(server, root, ::open).use { it.refresh(media = action) }
            }
        }
    }

    private suspend fun load() = refresh(MediaAction("gallery")).media!!.plants!!
    private suspend fun copy(proof: String? = null, secret: String = password) =
        refresh(MediaAction("copyPlant", plant, count.toLong(), proof = proof, backupPassword = if (proof == null) null else secret))

    private suspend fun seedLocal() {
        open().use { driver ->
            val db = ProfileDatabase(driver)
            db.siteQueries.insertSite(site, "Local", "local", "2026-01-03T00:00:00Z")
            val localStrain = id()
            db.recordsQueries.apply {
                insertStrain(localStrain, "Sample", "sample", time)
                insertPlant(source, site, localStrain, "B", time)
                insertStage(ids[0], source, "planned", time, time)
                insertStage(ids[1], source, "growth", time + 1, time + 1)
                stageWeight?.let { setHarvestWeight(it, ids[1]) }
                if (withPhoto) {
                    val media = MediaStore(Path(root), this)
                    media.reserve(photo.id)
                    media.writeReserved(image, Document(photo.id, photo.name, photo.mediaType, photo.size.toLong(), time))
                    attachments = listOf(PlantFile(photo, time, false, listOf(ids[2])))
                }
                insertEntry(ids[2], source, "Sample note", photo.id.takeIf { withPhoto }, time + 2, time + 2, null)
            }
        }
        val choices = assertNotNull(refresh(MediaAction("gallery")).media?.imports)
        assertEquals(source, choices.plants.single().id)
        assertEquals("North", choices.locations.single().name)
        assertEquals("Target", choices.strains.single().name)
    }

    private suspend fun upload(proof: String? = null, strain: String? = strainId) = refresh(MediaAction(
        "copyNewPlant", id = source, locationId = site, strainId = strain, proof = proof,
        backupPassword = if (proof == null) null else password,
    ))

    @Test fun localStageInPastHistoryStopsUploadBeforeAnyServerWrite() = runBlocking {
        seedLocal()
        open().use { driver ->
            val db = ProfileDatabase(driver)
            val stage = LOCAL_STAGE_PREFIX + id()
            db.customStagesQueries.add(stage, "Review", "review", 5)
            db.recordsQueries.insertStage(id(), source, stage, time + 3, time + 3)
            db.recordsQueries.insertStage(id(), source, "flowering", time + 4, time + 4)
        }
        assertEquals("customStageTransfer", upload().issue)
        assertFalse(archive.exists())
        assertEquals(0, writes)
    }

    @Test fun uploadSendsPhotoOnlyAfterBackupThenVerifiesServerBytesEvenAfterLostReceipt() = runBlocking {
        withPhoto = true
        seedLocal()
        open().use { driver ->
            val store = RecordStore(ProfileDatabase(driver), Path(root)) {}
            // Only the journal attachment belongs in this transfer, even when the plant has other photos.
            assertEquals(201, store.execute(RecordRequest.AddPhoto("local-only.png", source), image).status)
        }
        val preview = upload().media!!.transfer!!
        assertEquals(1, preview.attachments)
        assertEquals(image.size, preview.fileBytes)
        assertEquals(0, downloads)
        interrupted = true
        assertFalse(upload(preview.proof).accepted)
        assertTrue(archive.isFile)
        interrupted = false
        damaged = true
        assertNotNull(upload().issue)
        damaged = false
        assertEquals(3, upload().media!!.transfer!!.duplicates)
        assertEquals(2, downloads)
        assertEquals(1, writes)
        attachments = emptyList()
        assertTrue(upload().media!!.transfer!!.conflict)
    }

    @Test fun previewCountsAnOversizedPhotoAndAnExtraPhotoWithoutSendingAnyBytes() = runBlocking {
        seedLocal()
        open().use { driver ->
            val store = RecordStore(ProfileDatabase(driver), Path(root)) {}
            val large = image.copyOfRange(0, 24) + ByteArray(TRANSFER_LIMIT) + image.copyOfRange(24, image.size)
            for ((i, bytes) in (listOf(large) + List(5) { image }).withIndex()) {
                assertEquals(201, store.execute(RecordRequest.AddEntry(source, "Photo $i"), bytes).status)
            }
        }
        val preview = assertNotNull(upload().media?.transfer)
        assertEquals(4, preview.attachments)
        assertEquals(4 * image.size, preview.fileBytes)
        assertEquals(2, preview.excluded)
        assertEquals(0, writes)
        assertFalse(archive.exists())
    }

    @Test fun galleryAndActionFilesAreVerifiedDeduplicatedAndRestoredWithTheirLinks() = runBlocking {
        load()
        attachments = listOf(PlantFile(photo, time, true, listOf(ids[1], ids[51])),
            PlantFile(manual, time + 1, false, listOf(ids[2])))
        val plan = copy().media!!.transfer!!
        assertEquals(2, plan.attachments)
        assertEquals(pdf.size + image.size, plan.fileBytes)
        assertEquals(0, downloads)
        damaged = true
        assertFalse(copy(plan.proof).accepted)
        assertTrue(rows().isEmpty())
        assertFalse(archive.exists())
        damaged = false
        assertTrue(copy(plan.proof).accepted)
        assertEquals(3, downloads)
        assertNull(copy().media!!.transfer!!.proof)
        val links = attachments.flatMap { it.links(plant) }.toSet()
        fun verify(key: ProfileKey) = open(key).use { driver ->
            val db = ProfileDatabase(driver)
            val directory = key.directory(root)
            val media = MediaStore(directory, db.recordsQueries)
            assertEquals(links, db.recordsQueries.plantFiles(plant, listOf(photo.id, manual.id), ::PlantLink).executeAsList().toSet())
            assertContentEquals(image, media.bytes(media.open(photo.id)))
            assertContentEquals(pdf, media.bytes(media.open(manual.id)))
            val store = RecordStore(db, directory) {}
            val files = store.execute(RecordRequest.Documents(plantId = plant))
            assertEquals(listOf(manual.id, photo.id), files.data.map { it.id })
            val photos = store.execute(RecordRequest.Documents(plantId = plant, photosOnly = true))
            assertEquals(media.open(photo.id), photos.data.single())
            assertFalse(photos.hasNext)
            assertTrue(store.execute(RecordRequest.Documents(plantId = site)).data.isEmpty())
            val exported = store.execute(RecordRequest.ExportDocument(manual.id)).data.single() as ExportedDocument
            assertEquals("Canabicultarr-${manual.id}.pdf", exported.file.name)
            assertContentEquals(pdf, kotlin.io.encoding.Base64.decode(exported.file.content))
            val page = store.execute(RecordRequest.Entries(plant)).data
            val row = page.filterIsInstance<JournalEntry>().first { it.id == ids[51] }
            assertEquals(media.open(photo.id).path, row.photoPath)
        }
        verify(ProfileKey.Default)
        count++
        load()
        assertTrue(copy(copy().media!!.transfer!!.proof).accepted)
        assertEquals(3, downloads)
        val restored = ProfileKey.local(Uuid.random())
        val result = BackupRequest("restore", password).execute(restored.directory(root), Path(archive.path), { open(restored) }, { false })
        assertNull(result.error)
        assertEquals(4, result.data.single().links)
        verify(restored)
    }

    @Test fun newFilesCanBeCopiedWithoutNewEventsAndAFailedLinkRollsBackTheBytes() = runBlocking {
        load()
        assertTrue(copy(copy().media!!.transfer!!.proof).accepted)
        attachments = listOf(PlantFile(photo, time, true, listOf(ids[2])))
        val plan = copy().media!!.transfer!!
        assertEquals(0, plan.incoming)
        val proof = assertNotNull(plan.proof)
        open().use { driver ->
            driver.execute(null, """CREATE TRIGGER stop_links BEFORE INSERT ON plant_file
                BEGIN SELECT RAISE(ABORT, 'out of space'); END""", 0)
        }
        assertEquals("storageUnavailable", copy(proof).issue)
        assertFalse(work.resolve("media").resolve(photo.id).toFile().exists())
        open().use { driver ->
            assertNull(ProfileDatabase(driver).recordsQueries.findDocument(photo.id).executeAsOneOrNull())
            driver.execute(null, "DROP TRIGGER stop_links", 0)
        }
        attachments = listOf(PlantFile(photo, time, true, listOf(ids[3])))
        assertEquals("plantTransferChanged", copy(proof).issue)
        assertTrue(copy(copy().media!!.transfer!!.proof).accepted)
        assertEquals(52, rows().size)
    }

    @Test fun untrustedManifestCannotReferenceOtherEventsOrExceedTheFileBudget() = runBlocking {
        load()
        attachments = listOf(PlantFile(photo, time, true, listOf(id())))
        assertEquals("invalidServerResponse", copy().issue)
        attachments = List(5) { PlantFile(photo.copy(id = id()), time, true, emptyList()) }
        assertEquals("invalidServerResponse", copy().issue)
        assertEquals(0, downloads)
        assertTrue(rows().isEmpty())
    }

    @Test fun standaloneUploadChecksReceiptAndDetectsRemoteCorrections() = runBlocking {
        stageWeight = "122.45"
        seedLocal()
        assertEquals("plantTransferChanged", upload(strain = null).issue)
        val plan = assertNotNull(upload().media?.transfer)
        assertEquals(2, plan.stages)
        assertEquals(3, plan.incoming)
        assertFalse(archive.exists())
        assertTrue(upload(assertNotNull(plan.proof)).media!!.transfer!!.completed)
        assertEquals(3, upload().media!!.transfer!!.duplicates)
        stageWeight = "122.46"
        assertTrue(upload().media!!.transfer!!.conflict)
        stageWeight = "122.45"
        corrupt = true
        val changed = upload().media!!.transfer!!
        assertTrue(changed.conflict)
        assertNull(changed.proof)
        assertEquals(1, writes)
    }

    @Test fun lostUploadReceiptIsReconciledWithoutRepeatingTheWrite() = runBlocking {
        seedLocal()
        val preview = upload().media!!.transfer!!
        interrupted = true
        assertFalse(upload(preview.proof).accepted)
        interrupted = false
        val replay = upload().media!!.transfer!!
        assertEquals(3, replay.duplicates)
        assertNull(replay.proof)
        assertEquals(1, writes)
    }

    @Test fun localEditsInvalidateConfirmationBeforeSendingNotes() = runBlocking {
        seedLocal()
        val preview = upload().media!!.transfer!!
        open().use { driver ->
            ProfileDatabase(driver).recordsQueries.insertEntry(id(), source, "Later", null, time + 3, time + 3, null)
        }
        assertEquals("plantTransferChanged", upload(preview.proof).issue)
        assertFalse(archive.exists())
        assertEquals(0, writes)
    }

    @Test fun previewBackupReopenAndAppendKeepAllOriginalDatesAndLocalNotes() = runBlocking {
        assertTrue(load().single().canCopy)
        val plan = assertNotNull(copy().media?.transfer)
        assertTrue(plan.createPlant && plan.createSite)
        assertEquals(52, plan.incoming)
        assertEquals(2, plan.stages)
        assertTrue(rows().isEmpty())
        assertFalse(archive.exists())
        assertEquals("transferPasswordLength", copy(plan.proof, "short").issue)
        assertTrue(copy(plan.proof).accepted)
        val original = archive.readBytes()
        assertTrue(original.isNotEmpty())
        val first = rows()
        assertEquals(52, first.size)
        assertEquals("Transferred", first[1].action?.name)
        assertEquals("1.25", first[2].action?.liters)
        assertEquals(false, first[2].action?.withFertilizer)
        assertEquals("Checked", first[2].note)
        assertEquals(1002L, first[2].occurredAt)
        assertEquals(2002L, first[2].createdAt)
        val replay = copy().media!!.transfer!!
        assertEquals(52, replay.duplicates)
        assertNull(replay.proof)
        assertEquals("plantTransferChanged", copy(plan.proof).issue)
        assertContentEquals(original, archive.readBytes())
        open().use { driver ->
            val db = ProfileDatabase(driver)
            val siteId = db.siteQueries.siteByKey("north").executeAsOne()
            val local = db.recordsQueries.plants(siteId, 20, 0, ::Plant).executeAsOne()
            assertEquals(plant, local.id)
            assertEquals("growth", local.stage)
            assertEquals("Sample", local.strain)
            db.recordsQueries.insertEntry(id(), plant, "Local note", null, 3000, 3000, null)
        }
        count++
        load()
        val next = copy().media!!.transfer!!
        assertEquals(1, next.incoming)
        assertTrue(copy(next.proof).accepted)
        assertEquals(53, rows().size)
        val restored = ProfileKey.local(Uuid.random())
        val result = BackupRequest("restore", password).execute(restored.directory(root), Path(archive.path), { open(restored) }, { false })
        assertNull(result.error)
        assertEquals(53, result.data.single().entries)
        assertEquals(first, rows(restored))
        note = "Corrected"
        val conflict = copy().media!!.transfer!!
        assertTrue(conflict.conflict)
        assertNull(conflict.proof)
        assertEquals("Checked", rows()[2].note)
    }

    @Test fun archivedStrainBlocksAFirstCopyButAllowsNewEntriesOnAnExistingCopy() = runBlocking {
        load()
        open().use { ProfileDatabase(it).recordsQueries.insertStrain(strainId, "Sample", "sample", time) }
        val preview = assertNotNull(copy().media?.transfer?.proof)
        open().use { ProfileDatabase(it).strainArchiveQueries.archive(strainId) }
        assertEquals("plantTransferChanged", copy(preview).issue)
        val blocked = assertNotNull(copy().media?.transfer)
        assertTrue(blocked.conflict)
        assertNull(blocked.proof)
        assertTrue(rows().isEmpty())
        open().use { ProfileDatabase(it).strainArchiveQueries.restore(strainId) }
        assertTrue(copy(copy().media!!.transfer!!.proof).accepted)
        open().use { ProfileDatabase(it).strainArchiveQueries.archive(strainId) }
        count++
        load()
        val append = assertNotNull(copy().media?.transfer)
        assertEquals(1, append.incoming)
        assertTrue(copy(append.proof).accepted)
        assertEquals(count, rows().size)
    }

    @Test fun changedHistoryInterruptedPagesAndLastMomentRevocationCannotWrite() = runBlocking {
        load()
        val proof = assertNotNull(copy().media?.transfer?.proof)
        note = "Corrected"
        assertEquals("plantTransferChanged", copy(proof).issue)
        note = "Checked"
        interrupted = true
        assertEquals("serverUnavailable", copy(proof).issue)
        interrupted = false
        repeated = true
        assertEquals("invalidServerResponse", copy().issue)
        repeated = false
        revoke = true
        assertEquals("accessDenied", copy(proof).error)
        assertFalse(archive.exists())
        assertTrue(rows().isEmpty())
    }

    @Test fun interruptedLocalWriteRollsBackTheSiteStrainStagesAndEvents() = runBlocking {
        load()
        val proof = assertNotNull(copy().media?.transfer?.proof)
        open().use { driver ->
            driver.execute(null, """CREATE TRIGGER stop_copy BEFORE INSERT ON journal_entry
                WHEN NEW.occurred_at = 1025 BEGIN SELECT RAISE(ABORT, 'out of space'); END""", 0)
        }
        assertEquals("storageUnavailable", copy(proof).issue)
        open().use { driver ->
            val db = ProfileDatabase(driver)
            assertFalse(db.recordsQueries.plantExists(plant).executeAsOne())
            assertNull(db.siteQueries.siteByKey("north").executeAsOneOrNull())
            assertNull(db.recordsQueries.strainByKey("sample").executeAsOneOrNull())
            assertTrue(db.recordsQueries.stages(plant, 20, 0, ::Stage).executeAsList().isEmpty())
            driver.execute(null, "DROP TRIGGER stop_copy", 0)
        }
        assertTrue(rows().isEmpty())
        assertTrue(copy(proof).accepted)
        assertEquals(count, rows().size)
    }

    @Test fun unauthorizedOrOversizedHistoriesNeverOfferConfirmation() = runBlocking {
        canCopy = false
        assertTrue(load().isEmpty())
        assertEquals("plantTransferChanged", copy().issue)
        canCopy = true
        count = 501
        load()
        assertEquals("plantTransferLimit", copy().issue)
        count = 500
        load()
        assertEquals(500, copy().media!!.transfer!!.incoming)
        assertTrue(rows().isEmpty())
    }
}
