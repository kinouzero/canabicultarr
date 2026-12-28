package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.db.Site_journal
import app.canabicultarr.db.SharingQueries
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement

@Serializable
private class SharingRequest(
    val operation: String,
    val body: JsonObject = JsonObject(emptyMap()),
    val token: String = "",
    val version: String = "",
    val cursor: String = "",
    val item: String = "",
    val revision: Long = 0,
    val page: Int = 1,
    @SerialName("site_id") val siteId: String = "",
)

@Serializable
internal class SharingReply(val status: Int, val data: JsonElement? = null, val error: String? = null)

@Serializable private class PairRequest(val code: String, val label: String)
@Serializable private class Receipt(val id: String)
@Serializable private class DeviceName(val id: String, val label: String)
@Serializable private class Device(val id: String, val label: String, val expiresAt: String, val plants: Boolean = false, val workspace: Boolean = false)
@Serializable private class LocalNote(val title: String, val body: String, val operationId: String)
@Serializable private class Directory(
    val devices: List<Device>, val notes: List<JournalItem>, val code: String? = null, val plants: Boolean = false,
    val resources: ResourcePage? = null,
)

// Keep the read-only projection separate from the server's writable catalog.
@Serializable
private class SharedPlant(val id: String, val name: String, val location: List<String>, val strain: String, val phase: String,
    val version: Long, val canCopy: Boolean, val summary: PlantSummary,
) {
    val phaseName: String? = null
    val canPhotograph = false
    val canMaintain = false
    val canWater = false
}

@Serializable
private class SharedPlants(
    val version: String, val plants: List<SharedPlant>, val truncated: Boolean, val nextPage: Int?,
)

private val catalogJson = Json { encodeDefaults = true }

private fun timestamp(ms: Long) = Instant.fromEpochMilliseconds(ms).toString()
internal fun digest(value: String) = CryptographyProvider.Default.get(SHA256).hasher()
    .hashBlocking(value.encodeToByteArray()).toHexString()

internal inline fun <reified T> reply(data: T, status: Int = 200) =
    SharingReply(status, Json.encodeToJsonElement(data))

/** The host supplies the site and the channel. A network message cannot choose either. */
internal class SharedSite(
    private val database: ProfileDatabase,
    private val siteId: String,
    private val clock: Clock = Clock.System,
    private val media: MediaStore? = null,
) {
    private val resources = SharedResources(database, media)
    private val stock = SharedStock(database)
    private val queries: SharingQueries = database.sharingQueries

    fun execute(input: String, local: Boolean): SharingReply = try {
        val request = Json.decodeFromString<SharingRequest>(input)
        fun run(copy: GuestFileCopy? = null): SharingReply {
            val now = clock.now().toEpochMilliseconds()
            val site = queries.sharedSite(siteId, ::RemoteSite).executeAsOneOrNull()
                ?: return SharingReply(404, error = "siteUnavailable")
            return if (local) manage(request, now) else remote(request, site, now, copy)
        }
        val envelope = if (!local && request.operation == "workspace" && digestPattern.matches(request.token))
            Json.decodeFromJsonElement<GuestRequest>(request.body) else null
        val selection = envelope?.request?.values?.get("guestFile").orEmpty()
        if (selection.isEmpty()) queries.transactionWithResult { run() } else {
            // Reserve a private copy before the write transaction. Recheck all grants on commit.
            val storage = media ?: invalid("storageUnavailable")
            val now = clock.now().toEpochMilliseconds()
            val device = queries.authorized(siteId, digest(request.token), now).executeAsOneOrNull() ?: missing()
            val received = envelope?.operationId?.let {
                database.offlineWorkspaceQueries.receipt(device.id, it).executeAsOneOrNull()
            }
            if (received != null) queries.transactionWithResult { run() } else {
                val copy = database.prepareGuestCopy(siteId, device.id, storage, selection, now)
                storage.save(listOf(copy.pending), {}) {
                    val status = run(copy)
                    if (status.status != 200) throw LocalFailure(status.status, status.error ?: "accessDenied")
                    status
                }
            }
        }
    } catch (failure: LocalFailure) {
        SharingReply(failure.status, error = failure.code)
    } catch (_: IllegalArgumentException) {
        SharingReply(422, error = "invalidRequest")
    }

    private fun manage(request: SharingRequest, now: Long): SharingReply {
        val plants = request.operation == "invitePlants"
        var code: String? = null
        var page: ResourcePage? = null
        when (request.operation) {
            "view" -> Unit
            "resources" -> page = resources.manage(siteId, request.body, now)
            "invite", "invitePlants" -> {
                queries.clearExpired(now)
                queries.cancelInvite(siteId)
                if (queries.devices(siteId, now).executeAsList().size >= 25) invalid("sharingFull")
                code = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(CryptographyRandom.nextBytes(32))
                queries.invite(Uuid.random().toString(), siteId, digest(code), now + 300_000, if (plants) 1L else 0L)
            }
            "cancel" -> queries.cancelInvite(siteId)
            "renameDevice" -> {
                val change = Json.decodeFromJsonElement<DeviceName>(request.body)
                val label = change.label.validName(80) ?: invalid("invalidName")
                if (queries.renameDevice(label, siteId, change.id, now).value != 1L) missing()
            }
            "sharePlants", "hidePlants" -> {
                val id = Json.decodeFromJsonElement<Receipt>(request.body).id
                val allowed = if (request.operation == "sharePlants") 1L else 0L
                if (queries.setPlantAccess(allowed, siteId, id, now).value != 1L) missing()
                if (allowed == 0L) {
                    database.revokeGuestPrivileges(id)
                    queries.clearHistories(id)
                    queries.clearPoints(id)
                }
            }
            "shareWorkspace", "hideWorkspace" -> {
                val id = Json.decodeFromJsonElement<Receipt>(request.body).id
                val allowed = if (request.operation == "shareWorkspace") 1L else 0L
                if (queries.setWorkspaceAccess(allowed, siteId, id, now).value != 1L) throw LocalFailure(403, "accessDenied")
                if (allowed == 0L) {
                    database.revokeGuestPrivileges(id)
                    queries.clearPoints(id)
                }
            }
            "revoke" -> queries.revoke(siteId, Json.decodeFromJsonElement<Receipt>(request.body).id)
            "write" -> {
                val note = Json.decodeFromJsonElement<LocalNote>(request.body)
                append("local", note.operationId, note.title, note.body, now)
            }
            else -> invalid()
        }
        val devices = queries.devices(siteId, now).executeAsList().map {
            Device(it.id, checkNotNull(it.label), timestamp(it.expires_at), it.share_plants == 1L, it.share_workspace == 1L)
        }
        val notes = queries.recent(siteId).executeAsList().map {
            JournalItem(it.id, null, it.title, it.body, it.occurred_at)
        }
        return reply(Directory(devices, notes, code, plants, page))
    }

    private fun redeem(request: PairRequest, now: Long): SharingReply {
        val label = request.label.validName(80) ?: invalid()
        if (!pairingCode.matches(request.code)) invalid()
        val key = digest(request.code)
        val device = queries.pending(siteId, key, now).executeAsOneOrNull() ?: return SharingReply(422)
        val token = newCacheKey()
        val expiration = now + 30L * 24 * 60 * 60 * 1000
        if (queries.redeem(label, digest(token), expiration, device, siteId, key, now).value != 1L) {
            return SharingReply(422)
        }
        return reply(SessionReply(siteId, device, timestamp(expiration), token), 201)
    }

    private fun remote(request: SharingRequest, site: RemoteSite, now: Long, copy: GuestFileCopy?): SharingReply {
        if (request.operation == "redeem") return redeem(Json.decodeFromJsonElement(request.body), now)
        if (!digestPattern.matches(request.token)) return SharingReply(401)
        val device = queries.authorized(siteId, digest(request.token), now).executeAsOneOrNull()
            ?: return SharingReply(401)
        val plants = device.share_plants == 1L
        val workspace = plants && device.share_workspace == 1L
        val scope = "$siteId/${site.name}"
        fun revision(number: Long, key: String = scope) = digest(if (number == 0L) key else "resources/$number/$key")
        val version = revision(device.resource_revision, if (plants) "plants/$scope" else scope)
        return when (request.operation) {
            "disconnect" -> {
                queries.revoke(siteId, device.id)
                SharingReply(204)
            }
            "sites" -> {
                val managed = queries.managedItems(device.id).executeAsList().toSet()
                val items = resources.stock(device.id)
                val editable = items.filter { it.id in managed && it.supportsStockSync() }.map { it.id }.toSet()
                reply(JournalAccess(
                    siteId, device.id, listOf(siteId), timestamp(device.expires_at), version, listOf(site),
                    stockEnabled = editable.isNotEmpty(), managedStockIds = editable.toList(),
                    sharedStock = items.filterNot { it.id in editable }.map { it.choice().copy(depleted = it.balance == 0L) },
                    fileVersion = revision(device.file_revision), workspaceEnabled = workspace, guestWorkspace = workspace,
                    journalBatchSize = TRANSFER_PAGE, journalBatchBytes = 32 * 1024,
                ))
            }
            "workspace" -> {
                if (!workspace) return SharingReply(403)
                val envelope = Json.decodeFromJsonElement<GuestRequest>(request.body)
                if (envelope.version != version) return SharingReply(409)
                database.submitGuestForm(site, device.id, envelope, now, media, copy)
            }
            "stock", "ledger" -> when {
                request.version != version -> SharingReply(409)
                request.operation == "stock" -> stock.list(device.id, site)
                else -> stock.history(device.id, site, request.item, request.revision)
            }
            "movement" -> stock.move(device.id, site, request.item, request.body, now)
            "appendLedger" -> stock.append(device.id, site, request.item, request.body, version)
            "journal" -> if (request.version == version) feed(request.cursor) else SharingReply(409)
            "transfer" -> {
                if (request.siteId != siteId) return SharingReply(403)
                if (request.version != version) return SharingReply(409)
                if (request.cursor.isNotEmpty() && Uuid.parseOrNull(request.cursor) == null) invalid()
                val rows = queries.transferNotes(siteId, request.cursor, TRANSFER_PAGE + 1L).executeAsList()
                reply(TransferPage(rows.take(TRANSFER_PAGE).map {
                    JournalChange.Entry(it.id, siteId, it.title, it.body, timestamp(it.occurred_at))
                }, rows.size > TRANSFER_PAGE))
            }
            "note" -> {
                val note = Json.decodeFromJsonElement<NoteUpload>(request.body)
                if (note.accountId != siteId || note.siteId != siteId || note.deviceId != device.id) {
                    return SharingReply(403)
                }
                val saved = append(device.id, note.operationId, note.title, note.body, noteTime(note.occurredAt, now))
                reply(Receipt(saved.id), if (saved.created) 201 else 200)
            }
            "batch" -> {
                val batch = Json.decodeFromJsonElement<NoteBatch>(request.body)
                if (batch.accountId != siteId || batch.siteId != siteId || batch.deviceId != device.id) {
                    return SharingReply(403)
                }
                if (batch.version != version) return SharingReply(409)
                if (batch.notes.size !in 1..TRANSFER_PAGE || batch.notes.distinctBy { it.id }.size != batch.notes.size) invalid()
                // An invalid entry throws inside execute's transaction, rolling back the whole batch.
                val saved = batch.notes.map { note ->
                    append(device.id, note.id, note.title, note.body, noteTime(note.time, now))
                }
                reply(saved.map { it.id }, if (saved.any { it.created }) 201 else 200)
            }
            "plants" -> when {
                request.version != version -> SharingReply(409)
                request.page !in 1..MAX_CATALOG_PAGES -> invalid()
                !plants -> reply(SharedPlants(version, emptyList(), false, null))
                else -> plantCatalog(device.id, site, request.page, version)
            }
            "history" -> when {
                !plants -> SharingReply(403)
                request.version != version -> SharingReply(409)
                else -> resources.histories.page(device.id, site, request.item, request.revision, request.cursor)
            }
            "files" -> resources.search(device.id, request.body)
            "selection" -> resources.select(device.id, request.body, now, device.expires_at)
            "download" -> resources.download(device.id, siteId, plants, request.body)
            else -> SharingReply(404)
        }
    }

    private fun plantCatalog(device: String, site: RemoteSite, page: Int, version: String): SharingReply {
        val size = 100
        val rows = queries.sharedPlants(device, siteId, "", 0L, size + 1L, (page - 1L) * size).executeAsList()
        val more = rows.size > size
        val catalog = StageCatalog(database)
        val plants = rows.take(size).map { plant ->
            SharedPlant(plant.id, plant.name ?: plant.strain, listOf(site.name), plant.strain, catalog.snapshot(plant.stage),
                plant.revision.coerceAtLeast(1L), plant.revision in 1..MAX_EVENTS.toLong(),
                PlantSummary(dueAt = plant.due_at, stageReminder = plant.label))
        }
        val result = SharedPlants(
            version, plants, truncated = more && page == MAX_CATALOG_PAGES,
            nextPage = if (more && page < MAX_CATALOG_PAGES) page + 1 else null,
        )
        return SharingReply(200, catalogJson.encodeToJsonElement(result))
    }

    private fun noteTime(value: String, now: Long) =
        Instant.parseOrNull(value)?.toEpochMilliseconds()?.takeIf { it in 1..(now + 300_000) } ?: invalid()

    private class SavedNote(val id: String, val created: Boolean)

    private fun append(device: String, operation: String, rawTitle: String, rawBody: String, time: Long): SavedNote {
        if (Uuid.parseOrNull(operation)?.toString() != operation) invalid()
        val title = rawTitle.validName(160) ?: invalid("invalidName")
        val body = rawBody.validName(2000) ?: invalid("invalidName")
        val previous = queries.receipt(device, operation).executeAsOneOrNull()
        if (previous != null) {
            if (previous.site_id != siteId || previous.title != title || previous.body != body ||
                (device != "local" && previous.occurred_at != time)
            ) throw LocalFailure(409, "draftChanged")
            return SavedNote(previous.id, false)
        }
        val id = Uuid.random().toString()
        queries.insertNote(id, siteId, device, operation, title, body, time)
        return SavedNote(id, true)
    }

    private fun feed(cursor: String): SharingReply {
        val last = queries.lastSequence(siteId).executeAsOne().max ?: 0L
        val rows: List<Site_journal> = if (cursor.isEmpty()) queries.recent(siteId).executeAsList()
        else {
            val position = cursor.toLongOrNull()?.takeIf { it in 0..last } ?: return SharingReply(409)
            queries.changes(siteId, position).executeAsList()
        }
        val changes = rows.take(50).map {
            JournalChange.Entry(it.id, siteId, it.title, it.body, timestamp(it.occurred_at))
        }
        val next = if (rows.size > 50) rows[49].sequence else last
        return reply(JournalPage(changes, next.toString(), rows.size > 50))
    }
}
