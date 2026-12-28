package app.canabicultarr.engine

import app.canabicultarr.db.RecordsQueries
import kotlin.uuid.Uuid
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.buffered
import kotlinx.io.readByteArray

const val MAX_MEDIA_BYTES = 10 * 1024 * 1024

private fun ByteArray.matchesAt(offset: Int, vararg signature: Int): Boolean =
    offset >= 0 && size >= offset + signature.size &&
        signature.indices.all { this[offset + it] == signature[it].toByte() }

internal fun ByteArray.mediaType(error: String = "invalidMedia"): String {
    if (size !in 1..MAX_MEDIA_BYTES) invalid(error)
    return when {
        matchesAt(0, 0xff, 0xd8, 0xff) && matchesAt(size - 2, 0xff, 0xd9) -> "image/jpeg"
        matchesAt(0, 137, 80, 78, 71, 13, 10, 26, 10) && matchesAt(12, 73, 72, 68, 82) &&
            matchesAt(size - 8, 73, 69, 78, 68) -> "image/png"
        matchesAt(0, 82, 73, 70, 70) && matchesAt(8, 87, 69, 66, 80) -> "image/webp"
        matchesAt(0, 37, 80, 68, 70, 45) -> "application/pdf"
        else -> invalid(error)
    }
}

internal fun ByteArray.isTransferableImage(): Boolean = try {
    size in 1..TRANSFER_LIMIT && mediaType().startsWith("image/")
} catch (_: LocalFailure) {
    false
}

internal data class PendingDocument(val document: Document, val bytes: ByteArray)

internal class CardPhoto(val owner: String, val document: String, val size: Long)

internal class MediaStore(private val directory: Path, private val queries: RecordsQueries) {
    private val files = SystemFileSystem

    private val media by lazy { directory.profileDirectory("media") }

    private fun path(id: String) = Path(media, Uuid.parse(id).toString())

    // Several cards can inherit one photo. Check each local file once per requested page.
    fun coverPaths(photos: List<CardPhoto>): Map<String, String?> {
        val paths = photos.distinctBy { it.document }.associate { it.document to checkedPath(it.document, it.size) }
        return photos.associate { it.owner to paths[it.document] }
    }

    fun checkedPath(id: String, size: Long): String? {
        val file = path(id)
        val info = files.metadataOrNull(file) ?: return null
        if (!info.isRegularFile || info.size != size) return null
        val resolved = files.resolve(file)
        if (resolved.parent != media || resolved.name != id) return null
        return resolved.toString()
    }

    fun open(id: String): Document {
        val doc = queries.localDocument(id).executeAsOneOrNull()?.record() ?: missing()
        val path = checkedPath(doc.id, doc.byteCount) ?: throw LocalFailure(404, "missingFile")
        return doc.copy(path = path)
    }

    // A committed reservation survives a process exit between writing bytes and committing their links.
    fun recover() {
        while (true) {
            val pending = queries.pending().executeAsList()
            if (pending.isEmpty()) return
            queries.transaction {
                for (id in pending) {
                    if (queries.releaseFile(id).value == 1L) {
                        check(queries.findDocument(id).executeAsOneOrNull() == null)
                        files.delete(path(id), mustExist = false)
                    }
                }
            }
        }
    }

    fun bytes(document: Document): ByteArray {
        val target = checkedPath(document.id, document.byteCount) ?: throw LocalFailure(404, "missingFile")
        return files.source(Path(target)).buffered().use { source ->
            val bytes = source.readByteArray(document.byteCount.toInt())
            archiveCheck(source.exhausted() && bytes.mediaType() == document.mimeType)
            bytes
        }
    }

    fun reserve(id: String) {
        check(!files.exists(path(id)))
        queries.reserveFile(id)
    }

    // The reservation must be committed separately before the transaction that calls this.
    fun writeReserved(bytes: ByteArray, document: Document) {
        val file = path(document.id)
        check(queries.releaseFile(document.id).value == 1L)
        files.sink(file).buffered().use { it.write(bytes) }
        check(files.metadataOrNull(file)?.size == document.byteCount)
        with(document) { queries.insertDocument(id, name, mimeType, byteCount, createdAt) }
    }

    fun <T> save(documents: List<PendingDocument>, checkCancelled: () -> Unit, commit: () -> T): T {
        queries.transaction { documents.forEach { reserve(it.document.id) } }
        try {
            return queries.transactionWithResult {
                for ((document, bytes) in documents) {
                    checkCancelled()
                    writeReserved(bytes, document)
                }
                val result = commit()
                checkCancelled()
                result
            }
        } catch (failure: Exception) {
            // If the disk is still full, the reservation is retried when the profile reopens.
            try {
                recover()
            } catch (cleanup: Exception) {
                failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }
}
