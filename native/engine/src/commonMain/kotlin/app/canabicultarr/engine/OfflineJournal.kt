package app.canabicultarr.engine

import app.canabicultarr.db.SnapshotInfo
import io.ktor.client.request.accept
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.http.ContentType
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val JOURNAL_LIMIT = 50
private val journalOrder = compareByDescending<JournalChange.Entry> { Instant.parse(it.occurredAt) }
    .thenByDescending { it.id }

@Serializable
internal sealed interface JournalChange {
    val id: String

    @Serializable
    @SerialName("upsert")
    data class Entry(
        override val id: String,
        @SerialName("site_id") val siteId: String,
        val title: String,
        val body: String,
        @SerialName("occurred_at") val occurredAt: String,
    ) : JournalChange

    @Serializable
    @SerialName("remove")
    data class Removal(override val id: String) : JournalChange
}

@Serializable
internal data class JournalPage(val changes: List<JournalChange>, val cursor: String, val hasMore: Boolean)

@Serializable
internal data class JournalSnapshot(
    val entries: List<JournalChange.Entry>,
    val cursor: String,
    val directory: JournalAccess,
)

internal fun PairedCache.journal(record: SnapshotInfo? = current("journal")): JournalSnapshot? = record?.let {
    server.json.decodeFromString<JournalSnapshot>(read(it).decodeToString())
}

private suspend fun ServerSites.journalPage(access: JournalAccess, cursor: String?): JournalPage = mobile(
    client.prepareGet("$mobileUrl/offline-journal") {
        accept(ContentType.Application.Json)
        parameter("version", access.version)
        if (cursor != null) parameter("cursor", cursor)
    },
    // 50 web notes of 10,000 code points can each use 12 JSON bytes per escaped surrogate pair.
    maxBytes = 6L * 1024 * 1024,
)

private suspend fun PairedCache.pull(access: JournalAccess, previous: JournalSnapshot?): JournalSnapshot {
    val notes = previous?.entries.orEmpty().associateBy { it.id }.toMutableMap()
    var cursor = previous?.cursor
    // Match the web client's catch-up limit. A fresh snapshot replaces only remote notes.
    repeat(5) {
        val page = server.journalPage(access, cursor)
        if (page.cursor.length !in 1..1024 || page.changes.size > JOURNAL_LIMIT) throw SyncFailure(502)
        for (change in page.changes) {
            if (Uuid.parseOrNull(change.id) == null) throw SyncFailure(502)
            when (change) {
                is JournalChange.Removal -> notes.remove(change.id)
                is JournalChange.Entry -> {
                    if (change.siteId !in access.journalSiteIds) throw SyncFailure(403)
                    if (Instant.parseOrNull(change.occurredAt) == null ||
                        change.title.validName(160) == null || change.body.validName(10_000) == null
                    ) throw SyncFailure(502)
                    notes[change.id] = change
                }
            }
        }
        if (!page.hasMore) {
            val entries = notes.values.sortedWith(journalOrder).take(JOURNAL_LIMIT)
            val boundary = previous?.entries?.getOrNull(JOURNAL_LIMIT - 1)
            // A removal or backdated note can expose older notes absent from the delta.
            if (boundary != null && (entries.size < JOURNAL_LIMIT || journalOrder.compare(entries.last(), boundary) > 0)) {
                return pull(access, null)
            }
            return JournalSnapshot(entries, page.cursor, access)
        }
        if (cursor == null || page.cursor == cursor) throw SyncFailure(502)
        cursor = page.cursor
    }
    throw SyncFailure(409)
}

internal suspend fun PairedCache.refreshJournal(directory: JournalAccess? = null): JournalAccess {
    suspend fun refreshFromCache(reuseCursor: Boolean) = refresh("journal", if (reuseCursor) directory else null) {
        val previous = if (reuseCursor) journal() else null
        val snapshot = pull(access, previous)
        publish(server.json.encodeToString(snapshot).encodeToByteArray())
        // A cursor reset may have loaded a different grant for the remaining catalogs.
        access
    }

    return try {
        refreshFromCache(true)
    } catch (failure: SyncFailure) {
        if (failure.status != 409) throw failure
        refreshFromCache(false)
    }
}
