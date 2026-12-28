package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.request.accept
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val TRANSFER_PAGE = 50
private const val MAX_TRANSFER_NOTES = 500

@Serializable
internal class TransferPage(val notes: List<JournalChange.Entry>, val hasMore: Boolean)

@Serializable
class JournalTransfer(
    val kind: String, val siteId: String, val site: String, val incoming: Int, val duplicates: Int,
    val conflicts: Int, val createSite: Boolean, val proof: String? = null, val completed: Boolean = false,
)

@Serializable
private data class CopyNote(val id: String, val title: String, val body: String, val time: Long) {
    val key get() = title to time
    fun matches(other: CopyNote) = key == other.key && body == other.body

    init {
        if (Uuid.parseOrNull(id)?.toString() != id || time !in 1..253402300799999L ||
            title.validName(160) != title || body.validName(2000) != body
        ) invalid("transferUnsupported")
    }
}

@Serializable
private data class LocalJournal(val site: String?, val notes: List<CopyNote>)

private fun ProfileDatabase.localJournal(name: String): LocalJournal {
    val site = siteQueries.siteByKey(name.lowercase()).executeAsOneOrNull() ?: return LocalJournal(null, emptyList())
    val rows = sharingQueries.transferNotes(site, "", MAX_TRANSFER_NOTES + 1L).executeAsList()
    if (rows.size > MAX_TRANSFER_NOTES) invalid("transferLimit")
    return LocalJournal(site, rows.map { CopyNote(it.id, it.title, it.body, it.occurred_at) })
}

private suspend fun PairedSync.remoteJournal(access: JournalAccess, site: String): List<CopyNote> {
    val result = mutableListOf<CopyNote>()
    do {
        val page = try {
            server.mobile<TransferPage>(server.client.prepareGet("${server.mobileUrl}/journal-notes") {
                accept(ContentType.Application.Json)
                parameter("version", access.version)
                parameter("site_id", site)
                result.lastOrNull()?.let { parameter("after", it.id) }
            }, maxBytes = 6L * 1024 * 1024)
        } catch (failure: SyncFailure) {
            if (failure.status in listOf(404, 405)) invalid("transferUpgrade")
            throw failure
        }
        if (page.notes.size > TRANSFER_PAGE || (page.hasMore && page.notes.size != TRANSFER_PAGE)) throw SyncFailure(502)
        for (note in page.notes) {
            if (note.siteId != site) throw SyncFailure(403)
            if (note.id <= result.lastOrNull()?.id.orEmpty()) throw SyncFailure(502)
            val time = Instant.parseOrNull(note.occurredAt) ?: throw SyncFailure(502)
            result.add(CopyNote(note.id, note.title, note.body, time.toEpochMilliseconds()))
        }
        if (page.hasMore && result.size >= MAX_TRANSFER_NOTES) invalid("transferLimit")
    } while (page.hasMore)
    return result
}

private fun ProfileDatabase.importNotes(name: String, before: LocalJournal, notes: List<CopyNote>, now: Long) {
    transaction {
        if (localJournal(name) != before) invalid("transferChanged")
        val id = before.site ?: Uuid.random().toString().also {
            siteQueries.insertSite(it, name, name.lowercase(), Instant.fromEpochMilliseconds(now).toString())
        }
        for (note in notes) {
            sharingQueries.insertNote(note.id, id, "local", note.id, note.title, note.body, note.time)
        }
        if (localJournal(name).notes != (before.notes + notes).sortedBy { it.id }) invalid("transferChanged")
    }
}

@Serializable
internal class NoteBatch(
    @SerialName("account_id") val accountId: String,
    @SerialName("device_id") val deviceId: String,
    @SerialName("site_id") val siteId: String,
    val version: String,
    val notes: List<Entry>,
) {
    @Serializable
    class Entry(
        @SerialName("operation_id") val id: String,
        val title: String, val body: String,
        @SerialName("occurred_at") val time: String,
    )
}

private suspend fun ServerSites.uploadBatch(
    access: JournalAccess, site: String, notes: List<CopyNote>,
): List<String> {
    // The advertised batch size controls the route. Retries reuse the original operation IDs.
    if (access.journalBatchSize == 1) {
        val note = notes.single()
        return listOf(uploadNote(NoteUpload(
            note.id, access.accountId, access.deviceId, site, note.title, note.body,
            Instant.fromEpochMilliseconds(note.time).toString(),
        )).toString())
    }
    val batch = NoteBatch(access.accountId, access.deviceId, site, access.version, notes.map {
        NoteBatch.Entry(it.id, it.title, it.body, Instant.fromEpochMilliseconds(it.time).toString())
    })
    val payload = Json.encodeToString(batch)
    // Size the actual UTF-8 request, including JSON escaping and the envelope.
    if (access.journalBatchBytes != null && payload.encodeToByteArray().size > access.journalBatchBytes) {
        if (notes.size == 1) invalid("transferUnsupported")
        val middle = notes.size / 2
        return uploadBatch(access, site, notes.take(middle)) + uploadBatch(access, site, notes.drop(middle))
    }
    val ids = mobile<List<String>>(client.preparePost("$mobileUrl/journal-notes/batch") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(payload)
    })
    if (ids.size != notes.size || ids.distinct().size != ids.size || ids.any { Uuid.parseOrNull(it) == null }) {
        invalid("transferVerify")
    }
    return ids
}

private suspend fun PairedSync.exportNotes(
    access: JournalAccess, site: String, original: List<CopyNote>, notes: List<CopyNote>,
) {
    val receipts = notes.chunked(access.journalBatchSize).flatMap { batch ->
        server.uploadBatch(access, site, batch).zip(batch)
    }
    val fresh = access()
    if (fresh.version != access.version || site !in fresh.journalSiteIds) throw SyncFailure(403)
    val saved = remoteJournal(fresh, site).associateBy { it.id }
    if (original.any { saved[it.id] != it } || receipts.any { (id, note) -> saved[id]?.matches(note) != true }) {
        invalid("transferVerify")
    }
}

private class CopyPlan(val notes: List<CopyNote>, val duplicates: Int, val conflicts: Int)

private fun planCopy(source: List<CopyNote>, target: List<CopyNote>, usedIds: Set<String>): CopyPlan {
    val copies = mutableListOf<CopyNote>()
    var duplicates = 0
    var conflicts = 0
    val keys = source.groupingBy { it.key }.eachCount()
    val byKey = target.groupBy { it.key }
    val byId = target.associateBy { it.id }
    for (note in source) {
        val candidates = byKey[note.key].orEmpty()
        val sameId = byId[note.id]
        when {
            keys[note.key] != 1 || (sameId != null && !sameId.matches(note)) -> conflicts++
            candidates.singleOrNull()?.matches(note) == true -> duplicates++
            candidates.isNotEmpty() -> conflicts++
            note.id in usedIds -> conflicts++
            else -> copies.add(note)
        }
    }
    if (target.size + copies.size > MAX_TRANSFER_NOTES) invalid("transferLimit")
    return CopyPlan(copies, duplicates, conflicts)
}

private suspend fun PairedSync.initializeSite(directory: JournalAccess, name: String, notes: List<CopyNote>): String {
    val created = try {
        server.createFirstSite(directory, name)
    } catch (failure: SyncFailure) {
        if (failure.status == 409) invalid("transferChanged")
        throw failure
    }
    val fresh = access()
    if (created.name != name || created !in fresh.sites || created.id !in fresh.journalSiteIds ||
        remoteJournal(fresh, created.id).isNotEmpty()
    ) invalid("transferChanged")
    exportNotes(fresh, created.id, emptyList(), notes)
    return created.id
}

/** A preview grants no rights. Every confirmation recomputes both sides using the live device session. */
internal suspend fun PairedSync.transferJournal(
    action: JournalAction, root: String, open: (ProfileKey) -> SqlDriver,
): JournalTransfer {
    if (pendingCount() != 0) invalid("syncFirst")
    val download = action.kind == "copyToLocal"
    val initialize = action.kind == "copyToNewSite"
    if (!download && !initialize && action.kind != "copyToServer") invalid()
    val access = access()
    val profile = TransferProfile(root, open)
    val site = if (initialize) {
        if (!access.canCreateFirstSite) invalid("transferChanged")
        profile.readWrite { db ->
            db.sharingQueries.sharedSite(action.siteId.orEmpty(), ::RemoteSite).executeAsOneOrNull()
        }
    } else {
        access.sites.singleOrNull { it.id == action.siteId && it.id in access.journalSiteIds }
    } ?: invalid("siteUnavailable")
    if (site.name.validName() != site.name) invalid("transferUnsupported")
    val remote = if (initialize) emptyList() else remoteJournal(access, site.id)
    fun inspect() = profile.readWrite { db ->
        val ids = if (download && remote.isNotEmpty()) {
            db.sharingQueries.existingNotes(remote.map { it.id }).executeAsList().toSet()
        } else emptySet()
        db.localJournal(site.name) to ids
    }
    val (before, usedIds) = inspect()
    if (initialize && before.site != site.id) invalid("transferChanged")
    if (!download && before.site == null) invalid("transferNoSite")
    val source = if (download) remote else before.notes
    val target = if (download) before.notes else remote
    val plan = planCopy(source, target, usedIds)
    val proof = if (plan.conflicts != 0 || (!initialize && plan.notes.isEmpty())) null else digest(Json.encodeToString(listOf(
        scope, access.version, action.kind, site.id, site.name, Json.encodeToString(before), Json.encodeToString(remote),
    )))
    val confirm = action.proof != null
    var resultId = site.id
    if (confirm) {
        if (proof == null || action.proof != proof) invalid("transferChanged")
        profile.withBackup(action.backupPassword.orEmpty()) { publish ->
            val fresh = access()
            if (initialize) {
                if (!fresh.canCreateFirstSite || fresh.version != access.version) invalid("transferChanged")
            } else {
                if (fresh.version != access.version || site.id !in fresh.journalSiteIds || site !in fresh.sites) {
                    throw SyncFailure(403)
                }
                if (remoteJournal(fresh, site.id) != remote) invalid("transferChanged")
            }
            if (inspect() != (before to usedIds)) invalid("transferChanged")
            if (pendingCount() != 0) invalid("syncFirst")
            currentCoroutineContext().ensureActive()
            if (server.session?.expired(server.clock) != false) throw SyncFailure(401)
            publish()
            if (initialize) {
                resultId = initializeSite(fresh, site.name, plan.notes)
            } else if (download) {
                profile.readWrite { it.importNotes(site.name, before, plan.notes, now()) }
            } else {
                exportNotes(fresh, site.id, remote, plan.notes)
            }
        }
    }
    return JournalTransfer(
        action.kind, resultId, site.name, plan.notes.size, plan.duplicates, plan.conflicts, initialize || before.site == null,
        proof.takeUnless { confirm }, confirm,
    )
}
