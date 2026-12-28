package app.canabicultarr.engine

import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.util.sha256
import io.ktor.utils.io.readBuffer
import kotlin.uuid.Uuid
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable

private val media = setOf(
    "image/jpeg", "image/png", "image/webp", "application/pdf", "text/plain", "text/csv", "application/csv",
)

@Serializable
internal data class RemoteFile(
    val id: String,
    val name: String,
    val title: String,
    val size: Int,
    val version: Long,
    val mediaType: String,
    val sha256: String,
)

@Serializable internal class Selection(
    val files: List<RemoteFile>, val ticket: String, val expiresAt: String, val complete: Boolean = false,
)
@Serializable private data class Validated(val valid: Boolean)

private suspend inline fun <reified T, reified R> ServerSites.selection(input: T): R = mobile(
    client.preparePost("$mobileUrl/offline-files/selection") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(json.encodeToString(input))
    }
)

internal fun List<RemoteFile>.validateFiles(max: Int) {
    if (size > max || distinctBy { it.id }.size != size || any {
        Uuid.parseOrNull(it.id)?.toString() != it.id || it.size !in 1..TRANSFER_LIMIT ||
            it.version < 1 || it.mediaType !in media || !digestPattern.matches(it.sha256) ||
            it.name.isBlank() || it.name.length > 255 || it.title.length > 512
    }) throw SyncFailure(502)
}

internal suspend fun ServerSites.searchFiles(search: String): List<RemoteFile> {
    if (search.length > 120) invalid("invalidRequest")
    return mobile<List<RemoteFile>>(client.prepareGet("$mobileUrl/offline-files") {
        accept(ContentType.Application.Json)
        if (search.isNotBlank()) parameter("search", search.trim())
    }).also { it.validateFiles(30) }
}

internal suspend fun ServerSites.checkFiles(batch: Selection) {
    val checked: Validated = selection(mapOf("ticket" to batch.ticket))
    if (!checked.valid) throw SyncFailure(409)
}

internal val fileRevision = Regex("$revision:[0-9a-f]{64}")

// A one-off copy must not replace the user's offline selection or trust a server-supplied path.
internal suspend fun ServerSites.exportWorkspaceFile(request: RecordRequest.Workspace): RecordResult {
    if (request.exportFormat != "file" || request.reportLocale !in setOf("en", "fr") ||
        !fileRevision.matches(request.reportAsOf) || request.save || request.page != 1 || request.search.isNotEmpty()
    ) return RecordResult(422, error = "invalidWorkspace")

    val batch: Selection = selection(mapOf("ids" to listOf(request.id)))
    batch.files.validateFiles(1)
    val file = batch.files.singleOrNull()
    if (file == null || file.id != request.id || batch.ticket.length !in 1..2048 || batch.complete) {
        throw SyncFailure(502)
    }
    if ("${file.version}:${file.sha256}" != request.reportAsOf) return RecordResult(409, error = "fileUnavailable")
    val bytes = receiveFile(file)
    try {
        checkFiles(batch)
        return RecordResult(200, listOf(ExportedDocument(
            idForRecord(), clock.now().toEpochMilliseconds(), fileCopy(file.id, file.mediaType, bytes),
        )))
    } finally {
        bytes.fill(0)
    }
}

internal suspend fun PairedCache.downloadFiles(
    ids: List<Uuid>, directory: JournalAccess? = null, resume: Selection? = null,
) {
    if (ids.size !in 1..4 || ids.distinct().size != ids.size) throw SyncFailure(422)
    val requested = ids.map { it.toString() }
    refresh("files", directory) {
        // Resuming must not silently switch to a different revision or renew an expired ticket.
        val batch: Selection = if (resume != null) {
            server.checkFiles(resume)
            resume
        } else {
            server.selection(mapOf("ids" to requested))
        }
        batch.files.validateFiles(4)
        if (batch.files.map { it.id } != requested || batch.ticket.length !in 1..2048 || batch.complete) {
            throw SyncFailure(502)
        }
        update {
            // Remember what to resume, but never expose incomplete or unverified bytes.
            publish(server.json.encodeToString(batch).encodeToByteArray(), batch.expiresAt)
            for (stored in db.storedFiles(scope).executeAsList()) {
                val file = batch.files.find { it.id == stored.file_id }
                if (file == null || file.version != stored.version || file.sha256 != stored.digest) {
                    db.removeFile(scope, stored.file_id)
                }
            }
        }
        for (file in batch.files) download(file, this)
        server.checkFiles(batch)
        val ready = Selection(batch.files, batch.ticket, batch.expiresAt, complete = true)
        publish(server.json.encodeToString(ready).encodeToByteArray(), batch.expiresAt)
    }
}

internal fun PairedCache.selection(): Selection? = current("files")?.let {
    server.json.decodeFromString<Selection>(read(it).decodeToString())
}

internal fun PairedCache.clearFiles() = db.transaction {
    db.remove(scope, "files")
    db.removeParts(scope)
}

internal fun PairedCache.files() = selection()?.takeIf { it.complete }?.files.orEmpty()

internal fun PairedCache.file(id: Uuid): ByteArray? = db.transactionWithResult {
    val file = files().find { it.id == id.toString() } ?: return@transactionWithResult null
    val content = ByteArray(file.size)
    if (restore(file, content) != file.size || sha256(content).toHexString() != file.sha256) {
        throw SyncFailure(409)
    }
    content
}

private fun PairedCache.context(file: RemoteFile, offset: Int) =
    "$scope/part/${file.id}/${file.version}/${file.sha256}/$offset"

private fun PairedCache.restore(file: RemoteFile, content: ByteArray): Int {
    val blocks = db.parts(scope, file.id, file.version, file.sha256, ::SealedBlock).executeAsList()
    return vault.restore(content, blocks) { context(file, it) }
}

private suspend fun PairedCache.download(file: RemoteFile, refresh: PairedCache.Refresh) {
    val content = ByteArray(file.size)
    fun restart() = refresh.update { db.removeFile(scope, file.id) }
    val start = try {
        restore(file, content)
    } catch (failure: SyncFailure) {
        if (failure.status != 409) throw failure
        // The selection was authorized again. Repair only the file with unreadable local blocks.
        restart()
        0
    }
    server.receiveFile(file, content, start,
        restart = ::restart,
        store = { offset, block ->
            val encrypted = vault.seal(context(file, offset), block)
            refresh.update {
                db.addPart(scope, file.id, file.version, file.sha256, offset.toLong(), encrypted)
            }
        },
    )
}

internal suspend fun ServerSites.receiveFile(
    file: RemoteFile, content: ByteArray = ByteArray(file.size), start: Int = 0,
    restart: () -> Unit = {}, store: (Int, ByteArray) -> Unit = { _, _ -> },
): ByteArray {
    var offset = start
    if (offset < file.size) {
        val etag = "\"${file.sha256}\""
        val request = client.prepareGet("$mobileUrl/offline-files/${file.id}") {
            accept(ContentType.Application.Json)
            timeout { requestTimeoutMillis = 60_000 }
            header(HttpHeaders.AcceptEncoding, "identity")
            if (offset > 0) {
                header(HttpHeaders.Range, "bytes=$offset-")
                header(HttpHeaders.IfRange, etag)
            }
        }
        fetch(request) { response ->
            val headers = response.headers
            when (val status = response.status.value) {
                200 -> if (offset > 0) {
                    // A server can ignore Range. Never append a full response to a prefix.
                    restart()
                    offset = 0
                }
                206 -> {
                    val range = "bytes $offset-${file.size - 1}/${file.size}"
                    if (offset == 0 || headers[HttpHeaders.ContentRange] != range || headers[HttpHeaders.ETag] != etag) {
                        throw SyncFailure(409)
                    }
                }
                else -> throw SyncFailure(status)
            }
            headers[HttpHeaders.ETag]?.let { if (it != etag) throw SyncFailure(409) }
            headers[HttpHeaders.ContentLength]?.let { if (it.toIntOrNull() != file.size - offset) throw SyncFailure(409) }
            val channel = response.bodyAsChannel()
            while (offset < file.size) {
                val length = minOf(TRANSFER_BLOCK, file.size - offset)
                val block = channel.readBuffer(length.toLong()).readByteArray()
                if (block.size != length) throw SyncFailure(503)
                store(offset, block)
                block.copyInto(content, offset)
                offset += length
            }
            if (!channel.readBuffer(1L).exhausted()) throw SyncFailure(409)
        }
    }
    if (sha256(content).toHexString() != file.sha256) throw SyncFailure(409)
    return content
}
