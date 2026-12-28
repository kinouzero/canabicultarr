package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.db.Site_note
import app.cash.sqldelight.db.SqlDriver
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class RemoteSite(val id: String, val name: String)

@Serializable
internal data class JournalAccess(
    val accountId: String,
    val deviceId: String,
    val journalSiteIds: List<String>,
    val expiresAt: String,
    val version: String,
    val sites: List<RemoteSite> = emptyList(),
    val truncated: Boolean = false,
    val stockEnabled: Boolean = false,
    val sharedStock: List<StockChoice> = emptyList(),
    val managedStockIds: List<String>? = null,
    val fileVersion: String? = null,
    val canCreateFirstSite: Boolean = false,
    val workspaceEnabled: Boolean = false,
    val guestWorkspace: Boolean = false,
    val journalBatchSize: Int = 1,
    val journalBatchBytes: Int? = null,
    val nextPage: Int? = null,
)

// Stay inside the per-minute request budget even on a large installation.
internal const val MAX_CATALOG_PAGES = 20

internal fun nextCatalogPage(current: Int, next: Int?): Int? {
    if (next != null && next != current + 1) throw SyncFailure(502)
    if (next != null && next > MAX_CATALOG_PAGES) throw SyncFailure(413)
    return next
}

@Serializable
internal data class NoteUpload(
    @SerialName("operation_id") val operationId: String,
    @SerialName("account_id") val accountId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("site_id") val siteId: String,
    val title: String,
    val body: String,
    @SerialName("occurred_at") val occurredAt: String,
)

internal val digestPattern = Regex("[0-9a-f]{64}")

internal class SyncFailure(
    val status: Int,
    val unavailable: Boolean = status == 408 || status == 500 || status == 503 || status == 504,
    val retryAfterMillis: Long = 0,
) : Exception() {
    val denied get() = status == 401 || status == 403 || status == 419
}

/** Created only for a paired profile. Serial calls on a worker, never a transaction across HTTP. */
internal class PairedSync(
    val server: ServerSites,
    serverId: Uuid,
    accountId: Uuid,
    deviceId: Uuid,
    open: (ProfileKey) -> SqlDriver,
    private val clock: Clock = Clock.System,
) : AutoCloseable {
    val journalCache by lazy { server.session?.journalKey?.let { PairedCache(this, JournalVault(it)) } }
    private val account = accountId.toString()
    private val device = deviceId.toString()
    val scope = "$serverId/$account/$device/${server.baseUrl}"
    private val driver = open(ProfileKey.remote(serverId, accountId))
    private val database = ProfileDatabase(driver)
    private val notes = database.siteNotesQueries
    val workspace = database.offlineWorkspaceQueries
    val snapshots = database.snapshotsQueries
    val care = database.careUploadsQueries
    val photos = database.galleryUploadsQueries
    val movements = database.stockUploadsQueries

    fun clearDownloads() = snapshots.transaction {
        workspace.clearPages(scope)
        snapshots.remove(scope, "journal")
        snapshots.remove(scope, "gallery")
        snapshots.remove(scope, "stock")
        snapshots.remove(scope, "files")
        snapshots.removeParts(scope)
    }

    suspend fun access(): JournalAccess = try {
        val first = server.journalAccess()
        if (!first.validPage()) throw SyncFailure(403)
        // Revoke stale downloads even if the connection drops before the last page.
        fun discardStale(until: Instant) = snapshots.transaction {
            val expiry = until.toEpochMilliseconds()
            snapshots.revokeDirectory(scope, first.version, expiry)
            if (first.workspaceEnabled) {
                workspace.expirePages(scope, first.workspaceRevision, now(), expiry)
            } else workspace.clearPages(scope)
            workspace.pauseStale(scope, first.workspaceRevision)
            // A Desktop host may revoke just one item while leaving the others writable.
            if (!first.stockEnabled) {
                snapshots.remove(scope, "stock")
                movements.pauseDenied(scope)
            } else if (first.managedStockIds != null) {
                val allowed = first.managedStockIds.toSet()
                for (row in movements.pending(scope).executeAsList()) {
                    if (row.retry_at != null && row.item_id !in allowed) {
                        movements.failed("accessDenied", null, scope, row.operation_id, row.attempts)
                    }
                }
            }
            if (snapshots.revokeFiles(scope, first.fileVersion ?: first.version, expiry).value > 0) {
                snapshots.removeParts(scope)
            }
        }
        var expiresAt = Instant.parse(first.expiresAt)
        discardStale(expiresAt)
        val sites = first.sites.toMutableList()
        val grants = first.journalSiteIds.toMutableList()
        var page = first
        var number = 1
        while (true) {
            number = nextCatalogPage(number, page.nextPage) ?: break
            page = server.journalAccess(number, first.version)
            if (!page.validPage() || page.version != first.version || page.fileVersion != first.fileVersion ||
                page.stockEnabled != first.stockEnabled || page.sharedStock != first.sharedStock ||
                page.managedStockIds != first.managedStockIds || page.workspaceEnabled != first.workspaceEnabled ||
                page.guestWorkspace != first.guestWorkspace || page.canCreateFirstSite || page.journalBatchSize != first.journalBatchSize ||
                page.journalBatchBytes != first.journalBatchBytes
            ) throw SyncFailure(403)
            // The combined offline copy cannot outlive any page of its access grant.
            val pageExpiry = Instant.parse(page.expiresAt)
            if (pageExpiry < expiresAt) {
                expiresAt = pageExpiry
                discardStale(expiresAt)
            }
            sites.addAll(page.sites)
            grants.addAll(page.journalSiteIds)
        }
        first.copy(sites = sites, journalSiteIds = grants, expiresAt = expiresAt.toString(),
            truncated = page.truncated, nextPage = null)
            .also {
                if (!it.valid()) throw SyncFailure(403)
                pauseDeniedNotes(it)
            }
    } catch (failure: SyncFailure) {
        if (failure.denied || failure.status == 413) clearDownloads()
        throw failure
    }

    // A grant can disappear and return before the next retry or while the journal is unavailable.
    private fun pauseDeniedNotes(access: JournalAccess) = snapshots.transaction {
        for (row in notes.scheduled(scope).executeAsList()) {
            if (row.site_id !in access.journalSiteIds) {
                notes.failed("siteUnavailable", null, scope, row.operation_id, row.attempts)
            }
        }
    }

    private fun draft(row: Site_note): Site_note {
        val vault = journalCache?.vault ?: return row
        val context = "$scope/note/${row.operation_id}/${row.site_id}/${row.occurred_at}"
        fun read(field: String, value: String) = try {
            vault.open("$context/$field", Base64.decode(value)).decodeToString(throwOnInvalidSequence = true)
        } catch (_: IllegalArgumentException) {
            throw SyncFailure(409)
        }
        return row.copy(title = read("title", row.title), body = read("body", row.body))
    }

    fun pending() = notes.pending(scope).executeAsList().map { row ->
        try {
            draft(row)
        } catch (_: SyncFailure) {
            // Keep the operation available for review without ever exposing or uploading ciphertext.
            row.copy(title = "", body = "", error = "draftDamaged")
        }
    }

    fun pendingCount() = notes.pendingCount(scope).executeAsOne().toInt()
    fun pendingPhotos() = photos.pendingPhotos(scope).executeAsList()
    fun lastSent() = listOfNotNull(
        care.lastSent(scope).executeAsOneOrNull(),
        movements.lastSent(scope).executeAsOneOrNull(),
        notes.lastSent(scope).executeAsOneOrNull(), photos.lastSent(scope).executeAsOneOrNull()
    ).maxOrNull()

    fun checkQueueLimit() {
        if (pendingCount() >= 20) throw LocalFailure(409, "queueFull")
    }

    fun enqueue(access: JournalAccess, siteId: Uuid, title: String, body: String): String {
        if (!access.valid() || siteId.toString() !in access.journalSiteIds) throw SyncFailure(403)
        val heading = title.validName(160) ?: invalid("invalidName")
        val content = body.validName(2000) ?: invalid("invalidName")
        return notes.transactionWithResult {
            checkQueueLimit()
            val id = Uuid.random().toString()
            val time = now()
            fun store(field: String, value: String): String {
                val vault = journalCache?.vault ?: return value
                return Base64.encode(vault.seal("$scope/note/$id/$siteId/$time/$field", value.encodeToByteArray()))
            }
            notes.enqueue(id, scope, siteId.toString(), store("title", heading), store("body", content), time)
            id
        }
    }

    // Only the unchanged operation can be resumed. Editing it would invalidate the server receipt.
    fun resume(id: String, attempts: Long? = null): Boolean {
        val expected = attempts ?: pending().firstOrNull { it.operation_id == id }?.attempts ?: return false
        return notes.resume(scope, id, expected).value == 1L
    }

    fun discardPausedNote(row: Site_note) = notes.discardPaused(scope, row.operation_id, row.attempts).value == 1L

    fun checkTransferLimit(size: Long) {
        checkQueueLimit()
        val files = pendingPhotos().sumOf { it.byte_count }
        val attachments = care.pending(scope).executeAsList().sumOf { if (it.document_id == null) it.byte_count else 0L }
        if (files + attachments + size > 4 * 1024 * 1024) throw LocalFailure(409, "queueFull")
    }

    suspend fun flush(directory: JournalAccess? = null) = dispatch(
        notes.due(scope, now()).executeAsList(), ::fail, directory,
    ) { stored, access ->
        val row = draft(stored)
        if (row.site_id !in access.journalSiteIds) throw SyncFailure(422)
        val upload = NoteUpload(
            row.operation_id, account, device, row.site_id, row.title, row.body,
            Instant.fromEpochMilliseconds(row.occurred_at).toString(),
        )
        val event = server.uploadNote(upload)
        notes.transaction {
            if (notes.acknowledge(event.toString(), now(), scope, row.operation_id).value == 0L) {
                // A concurrent acknowledgment already marked the row sent and makes this update a no-op.
                notes.failed("receiptConflict", null, scope, row.operation_id, row.attempts)
            }
        }
    }

    suspend fun <T> dispatch(
        batch: List<T>,
        fail: (T, SyncFailure) -> Unit,
        directory: JournalAccess? = null,
        send: suspend (T, JournalAccess) -> Unit,
    ) {
        if (batch.isEmpty()) return
        val access = try {
            directory ?: access()
        } catch (failure: SyncFailure) {
            batch.forEach { fail(it, failure) }
            return
        }
        for ((index, row) in batch.withIndex()) {
            if (!access.valid()) {
                val expired = SyncFailure(403)
                batch.drop(index).forEach { fail(it, expired) }
                return
            }
            try {
                send(row, access)
            } catch (failure: SyncFailure) {
                if (failure.denied) clearDownloads()
                fail(row, failure)
                // A rejected payload or a missing target affects only the current operation.
                if (failure.status !in listOf(404, 409, 410, 413, 415, 422)) {
                    batch.drop(index + 1).forEach { fail(it, failure) }
                    if (directory != null) throw failure
                    return
                }
            }
        }
    }

    private fun fail(row: Site_note, failure: SyncFailure) {
        val (reason, retry) = failureState(failure, row.attempts, "siteUnavailable")
        notes.failed(reason, retry, scope, row.operation_id, row.attempts)
    }

    fun failureState(failure: SyncFailure, attempts: Long, unavailable: String): Pair<String, Long?> {
        val status = failure.status
        val reason = when (status) {
            401, 403, 419 -> "accessDenied"
            409 -> "operationConflict"
            404, 410, 422 -> unavailable
            413 -> "uploadTooLarge"
            415 -> "uploadUnsupported"
            408, 429, in 500..599 -> {
                val delay = 15_000L shl attempts.coerceAtMost(5).toInt()
                val backoff = delay.coerceIn(if (status == 429) 60_000L else 15_000L, 300_000L)
                val message = if (status == 429) "rateLimited" else "serverUnavailable"
                return message to (now() + maxOf(backoff, failure.retryAfterMillis))
            }
            else -> "invalidServerResponse"
        }
        return reason to null
    }

    private fun JournalAccess.validPage() = sites.size <= 50 && journalSiteIds.size <= 50 &&
        (nextPage == null || (truncated && sites.size == 50)) && valid()

    private fun JournalAccess.valid() = accountId == account && deviceId == device &&
        (fileVersion == null || digestPattern.matches(fileVersion)) &&
        (if (managedStockIds == null) !stockEnabled || sharedStock.isEmpty() else
            (stockEnabled == managedStockIds.isNotEmpty() && managedStockIds.size + sharedStock.size <= 100 &&
                managedStockIds.distinct().size == managedStockIds.size &&
                managedStockIds.all { id -> Uuid.parseOrNull(id) != null && sharedStock.none { it.id == id } })) &&
        sharedStock.size <= 100 &&
        sharedStock.distinctBy { it.id }.size == sharedStock.size &&
        sharedStock.all { Uuid.parseOrNull(it.id) != null && it.name.validName(240) == it.name } &&
        journalBatchSize in 1..TRANSFER_PAGE && (journalBatchBytes == null || journalBatchBytes > 0) &&
        (!canCreateFirstSite || (sites.isEmpty() && journalSiteIds.isEmpty() && !truncated)) &&
        sites.size <= 50 * MAX_CATALOG_PAGES && sites.all { Uuid.parseOrNull(it.id) != null && it.name.isNotBlank() && it.name.length <= 240 } &&
        sites.distinctBy { it.id }.size == sites.size &&
        (server.session == null || sites.map { it.id }.toSet().containsAll(journalSiteIds)) &&
        digestPattern.matches(version) && journalSiteIds.distinct().size == journalSiteIds.size && journalSiteIds.all { Uuid.parseOrNull(it) != null } &&
        Instant.parseOrNull(expiresAt)?.let { it > clock.now() } == true

    fun now() = clock.now().toEpochMilliseconds()

    override fun close() = driver.close()
}
