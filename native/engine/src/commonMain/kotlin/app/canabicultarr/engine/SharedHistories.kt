package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.db.StandaloneNotes
import io.ktor.util.sha256
import kotlin.uuid.Uuid

// Plant summaries do not grant access to journal text or attachments.
internal class SharedHistories(private val db: ProfileDatabase, private val media: MediaStore?) {
    private val grants = db.sharingQueries
    private val records = db.recordsQueries

    fun manage(device: String, site: String, page: Int, size: Int, grant: String?, remove: String?): ResourcePage {
        val options = grants.sharedPlants(device, site, "", 1L, size + 1L, (page - 1L) * size).executeAsList()
        val rows = options.take(size)
        val change = grant ?: remove
        if (change != null) {
            if (rows.none { it.id == change }) invalid("transferChanged")
            val result = if (grant != null) grants.grantHistory(device, change) else grants.removeHistory(device, change)
            if (result.value != 1L) invalid("transferChanged")
            grants.resourceAccessChanged(device)
        }
        return ResourcePage(device, "plants", page, options.size > size, rows.map {
            val shared = if (it.id == change) grant != null else it.revision > 0
            ResourcePage.Entry(it.id, "${it.name ?: it.strain} · #${it.id.take(8)}", shared)
        })
    }

    private fun authorized(device: String, site: String, id: String) =
        grants.sharedPlants(device, site, id, 1L, 1L, 0L).executeAsOneOrNull()
            ?.takeIf { it.id == id && it.revision in 1..MAX_EVENTS.toLong() } ?: missing()

    private fun attachments(notes: List<StandaloneNotes>): Map<Document, List<String>> {
        val photos = linkedMapOf<Document, MutableList<String>>()
        for (row in notes) {
            val file = row.document_id ?: continue
            val size = row.byte_count ?: missing()
            val type = row.mime_type ?: missing()
            if (size !in 1..TRANSFER_LIMIT.toLong() || type !in setOf("image/jpeg", "image/png", "image/webp")) continue
            val document = Document(file, row.file_name ?: missing(), type, size, row.file_created ?: missing())
            if (photos.size < PLANT_FILE_LIMIT || document in photos) photos.getOrPut(document) { mutableListOf() }.add(row.id)
        }
        return photos
    }

    fun photo(device: String, site: String, file: String): Document {
        val plant = grants.sharedPhotoPlant(device, file).executeAsOneOrNull() ?: missing()
        authorized(device, site, plant)
        return attachments(records.standaloneNotes(plant).executeAsList()).keys.singleOrNull { it.id == file } ?: missing()
    }

    fun page(device: String, site: RemoteSite, id: String, revision: Long, cursor: String): SharingReply {
        if (Uuid.parseOrNull(id)?.toString() != id) invalid()
        val plant = authorized(device, site.id, id)
        if (revision != plant.revision) return SharingReply(409)
        val start = cursor.ifEmpty { "0" }.toIntOrNull()?.takeIf { it in 0 until revision && it % TRANSFER_PAGE == 0 }
            ?: invalid()
        val stages = records.stagesWithDeadlines(id, MAX_EVENTS + 1L, 0L, ::Stage).executeAsList().asReversed()
        val notes = records.standaloneNotes(id).executeAsList()
        val catalog = StageCatalog(db)
        val events = stages.map {
            StandaloneEvent(it.id, it.startedAt, it.createdAt, stage = catalog.snapshot(it.stage), weightGrams = it.harvestWeightGrams)
        } +
            notes.map { StandaloneEvent(it.id, it.occurred_at, it.created_at, comment = it.note) }
        var phase = catalog.snapshot(stages.first().stage)
        val entries = events.sortedBy { it.occurredAt }.take(start + TRANSFER_PAGE).mapIndexed { index, event ->
            phase = event.stage ?: phase
            PlantEvent(event.id, index + 1L, event.occurredAt, event.recordedAt, event.comment.orEmpty(),
                PlantAction("imported", phase, event.stage != null, weightGrams = event.weightGrams))
        }
        val files = if (start != 0) emptyList() else attachments(notes).map { (document, links) ->
            val bytes = (media ?: invalid("storageUnavailable")).bytes(document)
            PlantFile(RemoteFile(document.id, document.name, "", bytes.size, 1, document.mimeType,
                sha256(bytes).toHexString()), document.createdAt, false, links)
        }
        val excluded = if (start != 0) 0 else notes.mapNotNull { it.document_id }.distinct().size - files.size
        return reply(HistoryPage(RemotePlant(id, revision, plant.name, plant.strain, plant.created_at, catalog.snapshot(plant.stage),
            site.id, site.name), entries.drop(start), entries.size < events.size, files, excluded))
    }
}
