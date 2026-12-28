package app.canabicultarr.engine

import app.canabicultarr.db.Care_upload
import io.ktor.client.request.accept
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put

@Serializable
private class CareReceipt(val id: String)

private suspend fun PairedCache.attach(row: Care_upload, access: JournalAccess): Boolean {
    if (row.byte_count == 0L || row.document_id != null) return true
    val queue = sync.care
    val blocks = queue.blocks(scope, row.operation_id, row.version, ::SealedBlock).executeAsList()
    val context = row.context(scope)
    val content = vault.restoreUpload(row.byte_count, blocks) { "$context/$it" }
    if (content == null) {
        // A concurrent acknowledgment can also remove the blocks. Never pause a confirmed file.
        queue.pauseAttachment("careDamaged", scope, row.operation_id, row.attempts, row.version)
        return false
    }
    val document = server.uploadAttachment(
        row.operation_id, row.plant_id, row.version, access, content, gallery = false,
    )
    return queue.transactionWithResult {
        val accepted = queue.attached(document, scope, row.operation_id).value == 1L
        if (accepted) {
            queue.removeBlocks(row.operation_id)
        } else {
            // A concurrent success already set document_id, so only an unconfirmed file can be paused.
            queue.pauseAttachment("receiptConflict", scope, row.operation_id, row.attempts, row.version)
        }
        accepted
    }
}

private suspend fun ServerSites.sendCare(row: Care_upload, care: PlantCare, access: JournalAccess) {
    val endpoint = when (care.kind) {
        "watering" -> "offline-watering"
        "maintenance" -> "offline-maintenance"
        else -> throw SyncFailure(422)
    }
    val body = buildJsonObject {
        put("account_id", access.accountId)
        put("device_id", access.deviceId)
        put("request_id", row.operation_id)
        put("version", row.version)
        put("occurred_at", Instant.fromEpochMilliseconds(row.created_at).toString())
        // The API resolves the device's upload UUID, never a document ID supplied by the client.
        if (row.byte_count > 0) put("attachment_id", row.operation_id)
        care.comment?.let { put("comment", it) }
        if (care.kind == "maintenance") {
            put("type", care.type)
        } else {
            put("with_products", care.products.isNotEmpty())
            care.liters?.let { put("water_liters", it) }
            if (care.products.isNotEmpty()) put("fertilizers", json.encodeToJsonElement(care.products))
        }
    }
    val receipt = mobile<CareReceipt>(client.preparePost("$mobileUrl/$endpoint/${Uuid.parse(row.plant_id)}") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(body.toString())
    })
    if (receipt.id != row.plant_id) throw SyncFailure(502)
}

internal suspend fun PairedCache.flushCare(directory: JournalAccess) {
    val batch = sync.care.pending(scope).executeAsList().filter { it.retry_at != null && it.retry_at <= sync.now() }
    if (batch.isEmpty()) return
    val targets = gallery()?.plants.orEmpty().associateBy { it.id }
    val queue = sync.care
    var changed = false
    var reloadStock = false
    sync.dispatch(batch, { row, failure ->
        val (error, retry) = sync.failureState(failure, row.attempts, "careUnavailable")
        queue.failed(if (failure.status == 409) "careChanged" else error, retry, scope, row.operation_id, row.attempts, row.version)
    }, directory) { row, access ->
        val draft = readCare(row) ?: throw SyncFailure(422)
        val plant = targets[row.plant_id] ?: throw SyncFailure(422)
        if (!draft.allowed(plant, row.byte_count > 0, access.version)) throw SyncFailure(422)
        if (!attach(row, access)) return@dispatch
        // Keep the original revision on automatic replay. The server checks its receipt first.
        server.sendCare(row, draft, access)
        db.transaction {
            queue.acknowledge(sync.now(), scope, row.operation_id)
            db.remove(scope, "gallery")
            changed = true
            if (draft.products.isNotEmpty() && current("stock") != null) {
                db.remove(scope, "stock")
                reloadStock = true
            }
        }
    }
    if (changed) refreshGallery(directory)
    if (reloadStock) syncStock(directory, load = true)
}
