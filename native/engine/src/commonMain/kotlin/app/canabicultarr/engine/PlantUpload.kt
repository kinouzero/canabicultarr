package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.util.sha256
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class PlantChoice(override val id: String, override val name: String, val type: String? = null) : NamedChoice

@Serializable
internal class PlantDestinations(val locations: List<PlantChoice>, val strains: List<PlantChoice>) {
    fun validated(): PlantDestinations {
        for (options in listOf(locations, strains)) {
            if (options.size > 100 || options.distinctBy { it.id }.size != options.size ||
                options.any { Uuid.parseOrNull(it.id)?.toString() != it.id || it.name.validName(512) != it.name }
            ) throw SyncFailure(502)
        }
        if (locations.any { it.type !in setOf("site", "room", "zone") } ||
            strains.any { it.type != null || it.name.validName() != it.name }
        ) throw SyncFailure(502)
        return this
    }
}

@Serializable
class PlantImports(
    val plants: List<PlantChoice>, val locations: List<PlantChoice>, val strains: List<PlantChoice>, val truncated: Boolean,
) {
    internal fun includes(plan: PlantTransfer) = plants.any { it.id == plan.id } &&
        locations.any { it.id == plan.locationId && it.name == plan.site } &&
        strains.any { it.id == plan.strainId && it.name == plan.strain }
}

internal fun ProfileDatabase.standalonePlants() = recordsQueries.standalonePlants { id, name, strain, site ->
    PlantChoice(id, listOfNotNull(name, strain, site, "#" + id.take(8)).joinToString(" · "))
}.executeAsList()

@Serializable
internal data class StandaloneEvent(
    val id: String, val occurredAt: Long, val recordedAt: Long, val stage: String? = null, val comment: String? = null,
    val weightGrams: String? = null,
)

@Serializable
internal data class NotePhoto(val eventId: String, val size: Int, val mediaType: String, val sha256: String)

@Serializable
internal data class StandalonePlant(
    val id: String, val name: String?, val createdAt: Long, val events: List<StandaloneEvent>,
    val photos: List<NotePhoto>, val excluded: Int,
)

private fun ProfileDatabase.source(id: String, media: MediaStore, bytes: MutableMap<String, ByteArray>? = null): StandalonePlant {
    if (standalonePlants().take(100).none { it.id == id }) invalid("plantTransferChanged")
    val plant = recordsQueries.plantIdentity(id).executeAsOneOrNull() ?: invalid("plantTransferChanged")
    val stages = recordsQueries.stagesWithDeadlines(id, MAX_EVENTS + 1L, 0, ::Stage).executeAsList().asReversed()
    if (stages.any { it.stage.startsWith(LOCAL_STAGE_PREFIX) }) invalid("customStageTransfer")
    val photos = mutableListOf<NotePhoto>()
    var excluded = journalReviewQueries.additionalFileCount(id).executeAsOne().toInt()
    val rows = recordsQueries.standaloneNotes(id).executeAsList()
    if (stages.size + rows.size > MAX_EVENTS) invalid("plantTransferLimit")
    val notes = rows.map { row ->
        row.document_id?.let { documentId ->
            val size = row.byte_count ?: missing()
            if (size !in 1..TRANSFER_LIMIT.toLong() || photos.size >= PLANT_FILE_LIMIT) {
                excluded++
            } else {
                val document = Document(documentId, row.file_name ?: missing(), row.mime_type ?: missing(),
                    size, row.file_created ?: missing())
                if (!document.mimeType.startsWith("image/")) invalid("invalidMedia")
                val data = media.bytes(document)
                photos.add(NotePhoto(row.id, data.size, document.mimeType, sha256(data).toHexString()))
                bytes?.put(row.id, data)
            }
        }
        StandaloneEvent(row.id, row.occurred_at, row.created_at, comment = row.note)
    }
    // Stable sort keeps the local stage order and places stage changes before notes at the same instant.
    val changes = stages.map {
        StandaloneEvent(it.id, it.startedAt, it.createdAt, stage = it.stage, weightGrams = it.harvestWeightGrams)
    }
    val events = (changes + notes).sortedBy { it.occurredAt }
    if (events.firstOrNull()?.stage != "planned" || events.first().recordedAt != plant.created_at ||
        stages.drop(1).any { it.stage == "planned" || it.stage == "archived" } ||
        stages.zipWithNext().any { (a, b) -> a.stage == b.stage } ||
        events.any { it.occurredAt !in 946684800000L..it.recordedAt || it.comment?.let(::validComment) == false } ||
        events.distinctBy { it.id }.size != events.size
    ) invalid("plantTransferUnsupported")
    return StandalonePlant(id, plant.name, plant.created_at, events, photos, excluded)
}

@Serializable
private data class PlantBatch(
    @SerialName("account_id") val account: String,
    @SerialName("device_id") val device: String,
    val version: String,
    @SerialName("source_id") val source: String,
    val name: String?, val location: PlantChoice, val strain: PlantChoice, val phases: List<String>,
    val preview: Boolean, val events: List<StandaloneEvent>, val stamp: String? = null,
    val files: List<NotePhoto> = emptyList(),
)

@Serializable
private class PlantPreview(val stamp: String, val conflict: Boolean, val version: Long? = null, val files: Int = 0)

@Serializable
private class PlantReceipt(val id: String, val version: Long)

private suspend inline fun <reified T> ServerSites.sendPlant(
    payload: PlantBatch, photos: Map<String, ByteArray> = emptyMap(),
): T = try {
    mobile<T>(client.preparePost("$mobileUrl/offline-plants/import") {
        accept(ContentType.Application.Json)
        val encoded = json.encodeToString(payload)
        if (photos.isEmpty()) {
            contentType(ContentType.Application.Json)
            setBody(encoded)
        } else {
            timeout { requestTimeoutMillis = 60_000 }
            setBody(MultiPartFormDataContent(formData {
                append("payload", encoded)
                for (file in payload.files) {
                    val name = "photo-${file.eventId}.${file.mediaType.substringAfter('/')}"
                    append("photos[${file.eventId}]", photos.getValue(file.eventId), Headers.build {
                        append(HttpHeaders.ContentType, file.mediaType)
                        append(HttpHeaders.ContentDisposition, "filename=\"$name\"")
                    })
                }
            }))
        }
    })
} catch (failure: SyncFailure) {
    when (failure.status) {
        404, 409 -> invalid("plantTransferChanged")
        422 -> invalid("plantUploadUnavailable")
        else -> throw failure
    }
}

internal suspend fun PairedSync.uploadPlant(action: MediaAction, profile: TransferProfile): PlantTransfer {
    val choices = journalCache?.gallery()?.creation ?: invalid("plantTransferChanged")
    val location = choices.locations.singleOrNull { it.id == action.locationId } ?: invalid("plantTransferChanged")
    val strain = choices.strains.singleOrNull { it.id == action.strainId } ?: invalid("plantTransferChanged")
    val id = action.id?.takeIf { Uuid.parseOrNull(it)?.toString() == it } ?: invalid("plantTransferChanged")
    val source = profile.readWrite { it.source(id, profile.media(it)) }
    val directory = access()
    val phases = source.events.mapNotNull { it.stage }
    val payload = PlantBatch(directory.accountId, directory.deviceId, directory.version, id, source.name,
        location, strain, phases, preview = true, events = emptyList(), files = source.photos)
    val preview = server.sendPlant<PlantPreview>(payload)
    if (preview.stamp.length != 64) throw SyncFailure(502)
    if (preview.files != source.photos.size) invalid("plantTransferChanged")
    val existing = preview.version
    val conflict = preview.conflict || (existing != null && !server.matchesUpload(directory, source, strain.name, existing))
    val count = source.events.size
    val proof = if (conflict || existing != null) null else digest(Json.encodeToString(listOf(
        scope, Json.encodeToString(payload), preview.stamp, Json.encodeToString(source),
    )))
    val confirm = action.proof != null
    if (confirm) {
        if (proof == null || action.proof != proof) invalid("plantTransferChanged")
        profile.withBackup(action.backupPassword.orEmpty()) { publish ->
            val fresh = access()
            val photos = mutableMapOf<String, ByteArray>()
            if (fresh.version != directory.version || pendingCount() != 0 ||
                profile.readWrite { it.source(id, profile.media(it), photos) } != source
            ) {
                invalid("plantTransferChanged")
            }
            currentCoroutineContext().ensureActive()
            if (server.session?.expired(server.clock) != false) throw SyncFailure(401)
            publish()
            val receipt = server.sendPlant<PlantReceipt>(payload.copy(preview = false, stamp = preview.stamp, events = source.events), photos)
            if (receipt.id != id || !server.matchesUpload(fresh, source, strain.name, receipt.version)) {
                invalid("plantTransferChanged")
            }
        }
    }
    return PlantTransfer(id, count.toLong(), location.name, strain.name, if (proof != null) count else 0,
        if (!conflict && existing != null) count else 0, phases.size, false, proof != null, conflict,
        proof.takeUnless { confirm }, confirm, location.id, strain.id,
        source.photos.size, source.excluded, source.photos.sumOf { it.size })
}
