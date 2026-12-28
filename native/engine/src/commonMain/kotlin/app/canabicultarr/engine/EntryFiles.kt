package app.canabicultarr.engine

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.SHA256
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json

// The native bridge carries one binary buffer. Each file occupies exactly its declared slice, in order.
internal fun RecordRequest.AddEntry.documents(bytes: ByteArray?, now: Long): List<PendingDocument> {
    if (files.size > 10 || (bytes?.size ?: 0) > MAX_MEDIA_BYTES) invalid("entryFilesLimit")
    if (files.isEmpty()) {
        if (bytes == null) return emptyList()
        val type = bytes.mediaType()
        if (!type.startsWith("image/")) invalid("invalidMedia")
        return listOf(pending("photo." + type.substringAfter('/'), bytes, type, now))
    }
    if (bytes == null || files.any { it.size <= 0 } || files.sumOf { it.size.toLong() } != bytes.size.toLong()) {
        invalid("entryFilesInvalid")
    }
    var start = 0
    return files.map { file ->
        val name = file.name.fileLabel(160) ?: invalid("entryFilesInvalid")
        val data = if (files.size == 1) bytes else bytes.copyOfRange(start, start + file.size)
        start += file.size
        pending(name, data, data.mediaType("entryFilesInvalid"), now)
    }
}

private fun pending(name: String, bytes: ByteArray, type: String, now: Long) =
    PendingDocument(Document(Uuid.random().toString(), name, type, bytes.size.toLong(), now), bytes)

// Later library links must not change the identity of the original care submission.
internal fun List<PendingDocument>.entryDigest(): String =
    CryptographyProvider.Default.get(SHA256).hasher().createHashFunction().use { hash ->
        val manifest = map { EntryFile(it.document.name, it.bytes.size) }
        hash.update(Json.encodeToString(manifest).encodeToByteArray())
        for (file in this) hash.update(file.bytes)
        hash.hashToByteArray().toHexString()
    }
