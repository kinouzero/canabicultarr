package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import io.ktor.util.sha256
import kotlinx.serialization.Serializable

internal const val PLANT_FILE_LIMIT = 4

@Serializable
internal data class PlantFile(
    val file: RemoteFile, val createdAt: Long, val gallery: Boolean, val eventIds: List<String>,
) {
    fun document(): Document {
        val name = file.name.validName(160)?.takeUnless { '/' in it || '\\' in it }
            ?: "${file.id}.${file.mediaType.substringAfter('/')}"
        return Document(file.id, name, file.mediaType, file.size.toLong(), createdAt)
    }

    fun links(plantId: String) = buildList {
        if (gallery) add(PlantLink(plantId, file.id, null))
        for (event in eventIds) add(PlantLink(plantId, file.id, event))
    }
}

@Serializable
internal data class PlantLink(val plantId: String, val documentId: String, val eventId: String?)

@Serializable
internal data class FileChanges(
    val missing: List<String> = emptyList(), val links: List<PlantLink> = emptyList(), val conflict: Boolean = false,
)

internal fun List<PlantFile>.validatePlantFiles(events: Set<String>) {
    map { it.file }.validateFiles(PLANT_FILE_LIMIT)
    for (item in this) {
        if (item.createdAt !in 1..253402300799999L || item.eventIds.size > events.size ||
            item.eventIds.toSet().size != item.eventIds.size || !events.containsAll(item.eventIds) ||
            (!item.gallery && item.eventIds.isEmpty()) ||
            (!item.file.mediaType.startsWith("image/") && (item.gallery || item.file.mediaType != "application/pdf"))
        ) throw SyncFailure(502)
    }
}

internal fun ProfileDatabase.inspectFiles(
    media: MediaStore, plantId: String, files: List<PlantFile>,
): FileChanges {
    if (files.isEmpty()) return FileChanges()
    val missing = mutableListOf<String>()
    for (attachment in files) {
        val file = attachment.file
        val existing = recordsQueries.findDocument(file.id, ::Document).executeAsOneOrNull()
        if (existing == null) {
            missing.add(file.id)
        } else if (fileVersionsQueries.isHistorical(file.id).executeAsOne() ||
            existing != attachment.document() || sha256(media.bytes(existing)).toHexString() != file.sha256
        ) {
            return FileChanges(conflict = true)
        }
    }
    val current = recordsQueries.plantFiles(plantId, files.map { it.file.id }, ::PlantLink).executeAsList().toSet()
    return FileChanges(missing, files.flatMap { it.links(plantId) }.filterNot { it in current })
}

internal suspend fun ServerSites.readPlantFile(file: RemoteFile): ByteArray {
    val bytes = receiveFile(file)
    if (bytes.mediaType() != file.mediaType) throw SyncFailure(409)
    return bytes
}

// The disk reservations must survive a rollback, but the file links and imported events must commit together.
internal fun ProfileDatabase.withPlantFiles(
    media: MediaStore, changes: FileChanges, files: List<PlantFile>, content: Map<String, ByteArray>, save: () -> Unit,
) {
    val downloads = files.filter { it.file.id in changes.missing }
    if (downloads.isNotEmpty()) {
        media.recover()
        transaction { downloads.forEach { media.reserve(it.file.id) } }
    }
    try {
        transaction {
            save()
            for (item in downloads) media.writeReserved(content.getValue(item.file.id), item.document())
            for (link in changes.links) {
                if (fileVersionsQueries.isHistorical(link.documentId).executeAsOne()) throw SyncFailure(409)
                recordsQueries.linkPlantFile(link.plantId, link.documentId, link.eventId)
            }
            for (item in downloads) {
                if (sha256(media.bytes(item.document())).toHexString() != item.file.sha256) invalid("storageUnavailable")
            }
        }
    } catch (failure: Exception) {
        if (downloads.isNotEmpty()) media.recover()
        throw failure
    }
}
