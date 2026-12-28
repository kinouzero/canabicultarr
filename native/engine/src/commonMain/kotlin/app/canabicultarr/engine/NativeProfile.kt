package app.canabicultarr.engine

import app.cash.sqldelight.db.SqlDriver
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

@Serializable
data class ConnectionState(
    val origin: String,
    val expiresAt: String,
    val pending: Int,
    val sites: List<String> = emptyList(),
    val truncated: Boolean = false,
    val error: String? = null,
    val journal: ConnectedJournal? = null,
    val media: ConnectedMedia? = null,
    val stock: ConnectedStock? = null,
    val issue: String? = null,
    val accepted: Boolean = false,
    val workspaceEnabled: Boolean = false,
    val pendingWorkspace: Int = 0,
) {
    val pendingBreakdown: Map<String, Int> = buildMap {
        if (error == null && pending > 0) {
            fun count(key: String, drafts: List<*>?) {
                if (!drafts.isNullOrEmpty()) put(key, drafts.size)
            }
            if (pendingWorkspace > 0) put("offlineQueue", pendingWorkspace)
            count("pendingNotes", journal?.drafts)
            count("pendingCare", media?.careDrafts)
            count("pendingPhotos", media?.uploads)
            count("pendingStock", stock?.drafts)
        }
    }
}

/** Only this paired installation can see its downloads or operate on its outbox. */
internal class NativeProfile(
    private val server: ServerSites, private val root: String? = null, private val open: (ProfileKey) -> SqlDriver,
) : AutoCloseable {
    private val session = checkNotNull(server.session)
    private val sync = PairedSync(
        server, Uuid.parse(session.installationId), Uuid.parse(session.accountId), Uuid.parse(session.deviceId),
        open, server.clock,
    )

    suspend fun refresh(
        action: JournalAction? = null, media: MediaAction? = null, photo: ByteArray? = null,
        stock: StockAction? = null,
    ): ConnectionState {
        require(listOfNotNull(action, media, stock).size <= 1)
        require(media.accepts(photo))
        var accepted = false
        fun failed(error: String) = ConnectionState(
            session.origin, session.expiresAt, sync.pendingCount(), error = error, accepted = accepted,
        )
        if (session.expired(server.clock)) {
            sync.clearDownloads()
            return failed("sessionExpired")
        }
        val cache = sync.journalCache
        var issue: String? = null
        var transfer: JournalTransfer? = null
        var stockTransfer: StockTransfer? = null
        var plantTransfer: PlantTransfer? = null
        val copyingPlant = media?.kind in setOf("copyPlant", "copyNewPlant")
        val copyingStock = stock?.kind in setOf("copyToLocal", "copyToServer", "copyNewStock")
        val copying = copyingPlant || copyingStock || action?.kind in setOf("copyToLocal", "copyToServer", "copyToNewSite")
        if (action != null || media != null || stock != null) {
            try {
                if (cache == null) invalid("pairAgain")
                if (copyingPlant) {
                    plantTransfer = sync.transferPlant(checkNotNull(media), checkNotNull(root), open)
                    accepted = plantTransfer.completed
                } else if (copyingStock) {
                    stockTransfer = sync.transferStock(checkNotNull(stock), checkNotNull(root), open)
                    accepted = stockTransfer.completed
                } else if (copying) {
                    transfer = sync.transferJournal(checkNotNull(action), checkNotNull(root), open)
                    accepted = transfer.completed
                } else if (stock != null) {
                    accepted = cache.changeStock(stock)
                } else if (action != null) {
                    cache.change(action)
                    accepted = true
                } else {
                    accepted = cache.changeMedia(checkNotNull(media), photo)
                }
            } catch (failure: LocalFailure) {
                issue = failure.code
            } catch (failure: SyncFailure) {
                if (failure.denied) {
                    sync.clearDownloads()
                    return failed(failure.messageKey())
                }
                issue = if (copying) failure.messageKey() else "syncFirst"
            }
        }
        var offlineCatalog = false
        suspend fun refreshCatalog(unavailable: String, load: suspend () -> Unit) {
            try {
                load()
            } catch (failure: SyncFailure) {
                val warning = when (failure.status) {
                    413 -> "catalogTooLarge"
                    404, 409, 410, 422 -> unavailable
                    else -> {
                        if (!failure.unavailable) throw failure
                        // Keep the last authorized copy, but still check other services for revocations.
                        offlineCatalog = true
                        failure.messageKey()
                    }
                }
                if (issue == null) issue = warning
            }
        }
        fun state(offline: Boolean, results: List<LibraryFile>? = null): ConnectionState? {
            fun localStock(linked: List<String>): List<StockChoice> {
                val records = localCall({ false }, { open(ProfileKey.Default) }) { db, _ ->
                    LocalResult(200, db.recordsQueries.importCandidates(linked, ::StockChoice).executeAsList())
                }
                if (records.error != null) issue = records.error
                return records.data
            }
            fun damaged() {
                if (issue == null) issue = "offlineCopyDamaged"
            }
            val connected = cache?.connected(offline, transfer.takeUnless { offline }, stockTransfer, ::localStock, ::damaged) {
                val sites = localSites(SiteRequest.ListPage(perPage = 50), { false }) { open(ProfileKey.Default) }
                if (sites.error != null) issue = sites.error
                sites.data.map { JournalSite(it.id, it.name) }
            } ?: return null
            val transfers = try {
                cache.media(media, results, ::damaged, !offline && connected.pending == 0) {
                    TransferProfile(checkNotNull(root), open).readWrite { it.standalonePlants() }
                }
            } catch (failure: LocalFailure) {
                issue = failure.code
                cache.media(null, null, ::damaged)
            }
            return connected.copy(issue = issue, accepted = accepted, media = transfers.copy(
                transfer = plantTransfer?.takeIf { plan ->
                    if (plan.locationId != null) {
                        !offline && (plan.completed || transfers.imports?.includes(plan) == true)
                    } else transfers.plants.orEmpty().any { it.canCopy && it.id == plan.id && it.version == plan.version }
                },
            ))
        }
        return try {
            // Revalidate a loaded gallery even when the new access revision clears its stale snapshot.
            val hadGallery = cache?.current("gallery") != null
            val access = sync.access()
            if (cache == null) {
                ConnectionState(
                    session.origin, session.expiresAt, sync.pendingCount(), access.sites.map { it.name },
                    access.truncated, issue = "pairAgain",
                )
            } else {
                fun fileIssue(code: String) {
                    issue = code
                }

                val directory = try {
                    if (!copying) {
                        sync.flush(access)
                        if (access.workspaceEnabled && WorkspaceReplica(cache, access).flush() && issue == null) {
                            issue = "offlineReview"
                        }
                    }
                    cache.refreshJournal(access)
                } catch (failure: SyncFailure) {
                    // Before falling back offline, check the existing selection without starting new downloads.
                    if (failure.unavailable && cache.current("journal") != null) cache.syncFiles(access, null, ::fileIssue)
                    throw failure
                }
                if (!copying || (copyingStock && sync.pendingCount() == 0)) {
                    refreshCatalog("stockUnavailable") { cache.syncStock(directory, copyingStock || stock?.kind == "load") }
                }
                var results: List<LibraryFile>? = null
                if (!copying) {
                    refreshCatalog("plantsUnavailable") { cache.syncPlants(directory, hadGallery || media?.kind == "gallery") }
                    results = cache.syncFiles(directory, media, ::fileIssue)
                } else if (media?.kind == "copyPlant" && issue == "plantTransferChanged") {
                    // Drop stale targets without flushing pending edits during a transfer.
                    refreshCatalog("plantsUnavailable") { cache.refreshGallery(directory) }
                }
                if (directory.workspaceEnabled && !copying && action == null && media == null && stock == null) {
                    refreshCatalog("offlineReview") { WorkspaceReplica(cache, directory).reconcile() }
                }
                if (session.expired(server.clock)) throw SyncFailure(401)
                state(offline = offlineCatalog, results) ?: failed("syncFirst")
            }
        } catch (failure: SyncFailure) {
            if (failure.denied || session.expired(server.clock)) {
                sync.clearDownloads()
                return failed(if (session.expired(server.clock)) "sessionExpired" else failure.messageKey())
            }
            if (failure.unavailable || failure.status == 429) {
                val cached = try {
                    state(offline = true)
                } catch (_: SyncFailure) {
                    null
                }
                if (cached != null) return cached.copy(issue = issue ?: failure.messageKey())
            }
            failed(failure.messageKey())
        }
    }

    suspend fun workspace(request: RecordRequest.Workspace, photo: ByteArray? = null): RecordResult = try {
        val cache = sync.journalCache
        val access = cache?.journal()?.directory
        when {
            session.expired(server.clock) -> throw SyncFailure(401)
            access?.workspaceEnabled != true -> RecordResult(403, error = "accessDenied")
            else -> {
                val replica = WorkspaceReplica(cache, access)
                if (request.exportFormat.isNotEmpty()) {
                    connectedPanel(request, server.clock.now().toEpochMilliseconds(), photo) { replica.remote(it, photo) }
                } else connectedPanel(request, server.clock.now().toEpochMilliseconds(), photo) { replica.open(it, photo) }
            }
        }
    } catch (failure: SyncFailure) {
        if (failure.denied) sync.clearDownloads()
        val chart = request.screen in readingReports || request.screen in readingComparisons
        val key = when (failure.status) {
            404 -> "notFound"
            409 -> if (chart) "serverReadingUnits" else "serverChanged"
            413 -> if (chart) "serverReportTooLarge" else failure.messageKey()
            422 -> "invalidWorkspace"
            else -> failure.messageKey()
        }
        RecordResult(failure.status, error = key)
    }

    suspend fun disconnect(localOnly: Boolean, confirmPending: Boolean) {
        if (!confirmPending && sync.pendingCount() > 0) throw SyncFailure(409)
        if (!localOnly) server.disconnect()
        sync.clearDownloads()
    }

    override fun close() = sync.close()
}

internal fun SyncFailure.messageKey() = when (status) {
    401, 419 -> "sessionExpired"
    403 -> "accessDenied"
    409 -> "deviceConflict"
    413 -> "catalogTooLarge"
    422 -> "loginFailed"
    429 -> "rateLimited"
    else -> if (unavailable) "serverUnavailable" else "invalidServerResponse"
}
