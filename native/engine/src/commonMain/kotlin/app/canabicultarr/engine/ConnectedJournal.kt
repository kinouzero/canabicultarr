package app.canabicultarr.engine

import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

@Serializable
class JournalAction(
    val kind: String,
    val siteId: String? = null,
    val title: String? = null,
    val body: String? = null,
    val id: String? = null,
    val attempts: Long? = null,
    val proof: String? = null,
    val backupPassword: String? = null,
)

@Serializable
class JournalSite(val id: String, val name: String)

@Serializable
class JournalItem(
    val id: String,
    val site: String?,
    val title: String,
    val body: String,
    val occurredAt: Long,
    val attempts: Long = 0,
    val error: String? = null,
    val retryAt: Long? = null,
    val paused: Boolean = false,
)

@Serializable
class ConnectedJournal(
    val lastSync: Long,
    val lastUpload: Long?,
    val offline: Boolean,
    val targets: List<JournalSite>,
    val drafts: List<JournalItem>,
    val entries: List<JournalItem>,
    val transfer: JournalTransfer? = null,
    val creatingFirstSite: Boolean = false,
)

internal fun PairedCache.change(action: JournalAction) {
    val directory = journal()?.directory ?: invalid("syncFirst")
    when (action.kind) {
        "add" -> {
            val site = Uuid.parseOrNull(action.siteId.orEmpty()) ?: invalid("siteUnavailable")
            if (site.toString() !in directory.journalSiteIds) invalid("siteUnavailable")
            sync.enqueue(directory, site, action.title.orEmpty(), action.body.orEmpty())
        }
        "retry", "discard" -> {
            val row = sync.pending().firstOrNull {
                it.operation_id == action.id && it.attempts == action.attempts && it.retry_at == null
            } ?: invalid("draftChanged")
            val updated = if (action.kind == "retry") {
                if (row.error == "draftDamaged") invalid("draftDamaged")
                if (row.site_id !in directory.journalSiteIds) invalid("siteUnavailable")
                sync.resume(row.operation_id, row.attempts)
            } else {
                sync.discardPausedNote(row)
            }
            if (!updated) invalid("draftChanged")
        }
        else -> invalid()
    }
}

internal fun PairedCache.connected(
    offline: Boolean, transfer: JournalTransfer?, stockTransfer: StockTransfer?,
    standaloneItems: (List<String>) -> List<StockChoice>,
    onDamage: () -> Unit, standaloneSites: () -> List<JournalSite>,
): ConnectionState? {
    val record = current("journal") ?: return null
    val snapshot = journal(record) ?: return null
    val directory = snapshot.directory
    val creating = !offline && directory.canCreateFirstSite
    val targets = directory.sites.filter { it.id in directory.journalSiteIds }.map { JournalSite(it.id, it.name) }
    val names = targets.associate { it.id to it.name }
    val drafts = sync.pending().map { row ->
        val site = names[row.site_id]
        JournalItem(
            row.operation_id, site, if (site != null) row.title else "", if (site != null) row.body else "",
            row.occurred_at, row.attempts, row.error, row.retry_at?.takeIf { it > 0 }, row.retry_at == null,
        )
    }
    val entries = snapshot.entries.mapNotNull { item ->
        val site = names[item.siteId] ?: return@mapNotNull null
        JournalItem(item.id, site, item.title, item.body, Instant.parse(item.occurredAt).toEpochMilliseconds())
    }
    return ConnectionState(
        server.address, checkNotNull(server.session).expiresAt, sync.pendingCount(),
        directory.sites.map { it.name }, directory.truncated,
        workspaceEnabled = directory.workspaceEnabled && (!offline || WorkspaceReplica(this, directory).available()),
        pendingWorkspace = sync.workspace.size(scope).executeAsOne().toInt(),
        stock = stockState(directory, !offline, stockTransfer, standaloneItems, onDamage),
        journal = ConnectedJournal(
            checkNotNull(record.saved_at), sync.lastSent(), offline,
            if (creating) standaloneSites() else targets, drafts, entries, transfer, creating,
        ),
    )
}
