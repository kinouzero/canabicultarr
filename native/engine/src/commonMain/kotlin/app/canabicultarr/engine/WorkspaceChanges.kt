package app.canabicultarr.engine

import app.canabicultarr.db.Workspace_change
import app.canabicultarr.engine.RecordRequest.Workspace
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json

// Match an editor to the same record on the latest detail page. Never rebase an
// irreversible action, a quantity movement, or a batch onto another revision.
private val recordEditors = mapOf(
    "serverEditPlant" to "serverPlant", "serverEditStrain" to "serverStrain",
    "serverEditItem" to "serverItem", "serverEditFile" to "serverFile", "serverEditReminder" to "serverReminder",
)

internal class WorkspaceChanges(private val replica: WorkspaceReplica) {
    private val db = replica.db
    private val scope = replica.scope
    private val revision = replica.revision
    private val prefix = replica.prefix
    private val vault = replica.cache.vault
    private val sync = replica.sync

    private fun context(id: String, key: String) = "$scope/change/$revision/$id/$key"

    private fun decode(row: Workspace_change): Submission? {
        if (row.revision != revision) return null
        return try {
            val bytes = vault.open(context(row.operation_id, row.page_key), row.content)
            Json.decodeFromString<Submission>(bytes.decodeToString(throwOnInvalidSequence = true))
                .takeIf { it.request.pageKey() == row.page_key }
        } catch (_: SyncFailure) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun find(id: String) = db.change(scope, id).executeAsOneOrNull() ?: throw SyncFailure(409)

    suspend fun submit(query: Workspace, page: OfflinePage, replacing: Workspace_change? = null): RecordResult {
        val fields = page.panel.fields
        if (fields.isEmpty() || query.readOnly() != page.query || fields.size != query.values.size ||
            fields.any { field ->
                val value = query.values[field.key] ?: return@any true
                value.length > 12000 || (field.required && value.isBlank()) ||
                    (field.key == "confirm" && value != "true") ||
                    (field.kind == "toggle" && value.toBooleanStrictOrNull() == null) ||
                    (field.kind == "choice" && value.isNotEmpty() && field.options.none { it.value == value })
            }
        ) return invalidForm()
        val key = query.pageKey()
        val draft = Submission(query, page.panel.title, page.panel.subject, fields, page.panel.guestRevision())
        val data = Json.encodeToString(draft).encodeToByteArray()
        if (data.size > 512 * 1024) return RecordResult(413, error = "catalogTooLarge")
        val id = Uuid.random().toString()
        val payload = vault.seal(context(id, key), data)
        // Persist before the first network call. A lost response must retry the exact same UUID.
        val next = db.transactionWithResult<Workspace_change?> {
            if (replacing == null && sync.pendingCount() >= 20) return@transactionWithResult null
            val pending = db.pending(scope).executeAsList().firstOrNull {
                it.operation_id != replacing?.operation_id && it.page_key == key &&
                    it.revision == revision && decode(it)?.request == query
            }
            if (pending != null) return@transactionWithResult pending
            if (replacing != null && !remove(replacing)) throw SyncFailure(409)
            db.queue(id, scope, key, revision, sync.now(), payload)
            find(id)
        } ?: return RecordResult(409, error = "queueFull")
        if (next.operation_id != id) return RecordResult(409, error = "offlineAlreadyQueued")
        if (db.pending(scope).executeAsList().any { it.operation_id != id && it.revision == revision && it.retry_at != null }) {
            return RecordResult(200)
        }
        return try {
            dispatch(next, draft, initial = replacing == null)
        } catch (failure: SyncFailure) {
            if (failure.unavailable || failure.status == 429) RecordResult(200) else throw failure
        }
    }

    private fun remove(row: Workspace_change) =
        db.remove(scope, row.operation_id, row.attempts).value == 1L

    private suspend fun dispatch(row: Workspace_change, draft: Submission, initial: Boolean): RecordResult {
        val reply = try {
            replica.remote(draft.request, operation = row.operation_id, original = draft.baseline,
                occurredAt = row.created_at)
        } catch (failure: SyncFailure) {
            val transient = failure.unavailable || failure.status == 429
            val delay = maxOf(failure.retryAfterMillis, if (row.attempts == 0L) 0L
                else 1000L shl row.attempts.coerceAtMost(9).toInt())
            val key = when (failure.status) {
                404, 410 -> "notFound"
                409 -> "serverChanged"
                422 -> "invalidWorkspace"
                else -> failure.messageKey()
            }
            if (initial && failure.status in setOf(401, 403, 404, 410, 419, 422)) remove(row)
            else db.failed(if (transient) sync.now() + delay else null, key, scope, row.operation_id, row.attempts)
            throw failure
        }
        if (reply.status != 200 || reply.error != null) {
            if (initial) remove(row)
            else db.failed(null, "invalidWorkspace", scope, row.operation_id, row.attempts)
            return reply
        }
        db.transaction {
            remove(row)
            db.deletePage(scope, row.page_key)
        }
        return reply
    }

    suspend fun flush(): Boolean {
        var blocked = false
        for (row in db.pending(scope).executeAsList()) {
            if (row.retry_at == null || row.revision != revision) {
                blocked = true
                continue
            }
            if (checkNotNull(row.retry_at) > sync.now()) break
            val draft = decode(row)
            if (draft == null) {
                db.failed(null, "draftDamaged", scope, row.operation_id, row.attempts)
                blocked = true
                continue
            }
            try {
                if (dispatch(row, draft, initial = false).status != 200) blocked = true
            } catch (failure: SyncFailure) {
                if (failure.denied || failure.unavailable || failure.status == 429) throw failure
                blocked = true
            }
        }
        return blocked
    }

    private fun summary(row: Workspace_change, draft: Submission?): Row {
        val issue = when {
            row.revision != revision -> "accessDenied"
            draft == null -> "draftDamaged"
            else -> row.error ?: "offlineWaiting"
        }
        return Row(
            label = draft?.title ?: "offlineChange", name = draft?.subject.orEmpty(), at = row.created_at,
            badge = issue, warning = row.retry_at == null || draft == null,
        )
    }

    private fun changes(draft: Submission) = draft.original.filter { field ->
        field.key != "confirm" && draft.request.values[field.key] != field.value
    }

    private fun Field.describe(raw: String, heading: String = label, detail: String = subject): Row {
        val option = options.firstOrNull { it.value == raw }
        val badge = when {
            kind == "toggle" && raw == "true" -> "yes"
            kind == "toggle" && raw == "false" -> "no"
            option != null && option.name.isBlank() -> option.label
            else -> ""
        }
        val name = if (badge.isNotEmpty()) "" else option?.name?.takeIf { it.isNotBlank() } ?: raw
        return Row(heading, name, detail, badge = badge)
    }

    suspend fun manage(query: Workspace): RecordResult {
        if (query.screen == prefix + "Prepare" && digestPattern.matches(query.id) && query.page in 1..15 &&
            query == Workspace(query.screen, query.id, query.page)
        ) return replica.prepare(query.id, query.page)
        if (query != Workspace(query.screen, query.id, save = query.save, values = query.values) ||
            (!query.save && query.values.isNotEmpty())
        ) return invalidForm()
        val id = query.id
        val action = query.screen.removePrefix(prefix)
        if (action == "Queue" && !query.save && id.isEmpty()) {
            val rows = db.pending(scope).executeAsList().map { row ->
                summary(row, decode(row)).copy(screen = prefix + "Change", id = row.operation_id)
            }
            return RecordResult(200, panel = Panel("offlineQueue", rows = rows.ifEmpty { listOf(Row("offlineEmpty")) }))
        }
        if (Uuid.parseOrNull(id) == null) return invalidForm()
        val row = find(id)
        val draft = decode(row)
        if (action == "Change" && !query.save) {
            val rows = buildList {
                add(summary(row, draft))
                if (draft != null) {
                    for (field in changes(draft)) {
                        add(field.describe(draft.request.values.getValue(field.key)))
                    }
                    if (row.error == "serverChanged" && canMerge(draft)) {
                        add(link("offlineMerge", prefix + "Merge", id))
                    }
                    add(link("offlineRetry", prefix + "Retry", id))
                }
                add(link("offlineDiscard", prefix + "Discard", id))
            }
            return RecordResult(200, panel = Panel("offlineChange", rows = rows))
        }
        if (action == "Merge" && row.error == "serverChanged" && draft != null && canMerge(draft)) {
            return merge(query, row, draft)
        }
        if (action != "Discard" && (action != "Retry" || draft == null)) return invalidForm()
        val title = "offline$action"
        if (!query.save) return RecordResult(200, panel = Panel(title, draft?.subject.orEmpty(),
            listOf(summary(row, draft), Row(title + "Hint", warning = true)),
            listOf(Field("confirm", "serverConfirm", "toggle", "false")), action = title))
        if (query.values != mapOf("confirm" to "true")) return invalidForm()
        if (action == "Retry") return dispatch(row, checkNotNull(draft), initial = false)
        if (!remove(row)) throw SyncFailure(409)
        return RecordResult(200)
    }

    private fun canMerge(draft: Submission) = (draft.request.screen in recordEditors ||
        replica.guest && draft.request.screen.startsWith("guestEdit")) && changes(draft).isNotEmpty()

    private suspend fun merge(query: Workspace, row: Workspace_change, draft: Submission): RecordResult {
        val old = draft.request.readOnly()
        val target = if (old.screen == "guestEditStrain") {
            val current = replica.fresh(Workspace("guestContributions", search = old.id.substringBefore(':')))
            val editor = current.panel?.rows?.singleOrNull {
                it.screen == old.screen && it.id.substringBefore(':') == old.id.substringBefore(':')
            } ?: throw SyncFailure(409)
            old.copy(id = editor.id)
        } else if (replica.guest) old else {
            val parent = recordEditors.getValue(old.screen)
            val record = old.id.substringBefore(':')
            val detail = replica.fresh(Workspace(parent, if (parent == "serverReminder") old.id else record))
            val current = detail.panel?.rows?.singleOrNull {
                it.screen == old.screen && it.id.substringBefore(':') == record
            } ?: throw SyncFailure(409)
            old.copy(id = current.id)
        }
        val panel = replica.fresh(target).panel ?: throw SyncFailure(409)
        val fields = panel.fields.associateBy { it.key }
        val selections = changes(draft)
        if (selections.any { fields[it.key]?.kind != it.kind }) throw SyncFailure(409)
        // Bind the confirmation to exactly what was compared, including current remote values.
        val confirm = "review_" + digest(target.id + panel.guestRevision()).take(32)
        val options = selections.map { previous ->
            val current = fields.getValue(previous.key)
            Field(previous.key, previous.label, "choice", options = labels("offlineRemote", "offlineLocal"),
                value = if (previous.value == current.value) "offlineLocal" else "offlineRemote", required = true)
        } + Field(confirm, "serverConfirm", "toggle", "false")
        if (!query.save) {
            val rows = selections.flatMap { field ->
                val current = fields.getValue(field.key)
                listOf(Row(field.label, field.subject), current.describe(current.value, "offlineRemote", ""),
                    field.describe(draft.request.values.getValue(field.key), "offlineLocal", ""))
            }
            return RecordResult(200, panel = Panel("offlineMerge", panel.subject, rows, options, action = "offlineMerge"))
        }
        if (confirm !in query.values) throw SyncFailure(409)
        if (query.values[confirm] != "true" || query.values.keys != options.map { it.key }.toSet() ||
            selections.any { query.values[it.key] !in setOf("offlineLocal", "offlineRemote") }
        ) return invalidForm()
        val values = fields.mapValues { (key, field) ->
            if (query.values[key] == "offlineLocal") draft.request.values.getValue(key) else field.value
        }
        if (values.all { (key, value) -> fields.getValue(key).value == value }) {
            if (!remove(row)) throw SyncFailure(409)
            return RecordResult(200)
        }
        return submit(target.copy(save = true, values = values), OfflinePage(target, panel), row)
    }
}
