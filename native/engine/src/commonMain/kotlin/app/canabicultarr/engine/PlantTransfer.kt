package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.request.accept
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.http.ContentType
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal const val MAX_EVENTS = 500
private val amount = Regex("[0-9]{1,12}(\\.[0-9]{1,6})?")

@Serializable
data class PlantAction(
    val kind: String, val phase: String, val changedStage: Boolean,
    val name: String? = null, val maintenance: String? = null, val liters: String? = null,
    val withFertilizer: Boolean? = null, val weightGrams: String? = null,
) {
    internal fun valid() = listOfNotNull(kind, phase, name, maintenance).all { it.validName() == it } &&
        listOfNotNull(liters, weightGrams).all { amount.matches(it) }
}

internal fun validComment(text: String) = text.isEmpty() || text.validName(2000) == text

internal fun journalEntry(
    id: String, plant: String, note: String, document: String?, date: Long, created: Long, action: String?,
) = JournalEntry(id, plant, note, document, date, created, action = action?.let { Json.decodeFromString<PlantAction>(it) })

@Serializable
class PlantTransfer(
    val id: String, val version: Long, val site: String, val strain: String, val incoming: Int, val duplicates: Int,
    val stages: Int, val createSite: Boolean, val createPlant: Boolean, val conflict: Boolean,
    val proof: String?, val completed: Boolean,
    val locationId: String? = null, val strainId: String? = null, val attachments: Int = 0,
    val excluded: Int = 0, val fileBytes: Int = 0,
)

@Serializable
internal data class RemotePlant(
    val id: String, val version: Long, val name: String?, val strain: String, val createdAt: Long,
    val phase: String, val siteId: String, val site: String,
)

@Serializable
internal data class PlantEvent(
    val id: String, val version: Long, val occurredAt: Long, val recordedAt: Long,
    val comment: String, val action: PlantAction,
)

@Serializable
internal class HistoryPage(
    val plant: RemotePlant, val events: List<PlantEvent>, val hasMore: Boolean,
    val files: List<PlantFile> = emptyList(), val excluded: Int = 0,
)

@Serializable
private data class Destination(
    val site: String?, val strain: String?, val exists: Boolean, val copied: Int, val conflict: Boolean,
    val files: FileChanges = FileChanges(),
)

@Serializable
private data class PlantHistory(
    val plant: RemotePlant, val events: List<PlantEvent>, val files: List<PlantFile>, val excluded: Int,
) {
    fun entries() = events.map {
        JournalEntry(it.id, plant.id, it.comment, null, it.occurredAt, it.recordedAt, action = it.action)
    }

    fun stages() = events.filter { it.action.changedStage }.map {
        Stage(it.id, plant.id, it.action.phase, it.occurredAt, it.recordedAt)
    }

    fun inspect(db: ProfileDatabase, media: MediaStore): Destination {
        val records = db.recordsQueries
        val site = db.siteQueries.siteByKey(plant.site.lowercase()).executeAsOneOrNull()
        val strain = records.strainByKey(plant.strain.lowercase()).executeAsOneOrNull()?.id
        val existing = records.plantIdentity(plant.id).executeAsOneOrNull()
        val ids = events.map { it.id }
        val imported = records.importedEntries(plant.id, ::journalEntry).executeAsList().associateBy { it.id }
        // Only append to an unchanged imported prefix. Independent notes and reminders stay on this device.
        val expected = entries().take(imported.size).associateBy { it.id }
        val localStages = records.stages(plant.id, MAX_EVENTS + 1L, 0, ::Stage).executeAsList().asReversed()
        val conflict = when {
            existing == null && strain != null && db.strainArchiveQueries.isArchived(strain).executeAsOne() -> true
            existing == null -> site != null && plant.name != null && records.nameInUse(site, plant.name).executeAsOne()
            else -> existing.site_id != site || existing.strain_id != strain || existing.name != plant.name ||
                existing.created_at != plant.createdAt || imported.isEmpty() || imported != expected ||
                localStages != stages().filter { it.id in expected }
        }
        val collision = records.entryCollision(ids, plant.id).executeAsOne() ||
            records.stageCollision(ids, plant.id).executeAsOne()
        val changes = db.inspectFiles(media, plant.id, files)
        return Destination(site, strain, existing != null, imported.size, conflict || collision || changes.conflict, changes)
    }

    fun apply(db: ProfileDatabase, media: MediaStore, before: Destination, now: Long, content: Map<String, ByteArray>) =
        db.withPlantFiles(media, before.files, files, content) {
            if (inspect(db, media) != before) invalid("plantTransferChanged")
            append(db, before, now)
            val after = inspect(db, media)
            if (after.conflict || !after.exists || after.copied != events.size) invalid("plantTransferChanged")
        }

    private fun append(db: ProfileDatabase, before: Destination, now: Long) {
        val records = db.recordsQueries
        val site = before.site ?: Uuid.random().toString().also {
            db.siteQueries.insertSite(it, plant.site, plant.site.lowercase(), Instant.fromEpochMilliseconds(now).toString())
        }
        val strain = before.strain ?: Uuid.random().toString().also {
            records.insertStrain(it, plant.strain, plant.strain.lowercase(), now)
        }
        if (!before.exists) records.insertPlant(plant.id, site, strain, plant.name, plant.createdAt)
        for (event in events.drop(before.copied)) {
            if (event.action.changedStage) {
                records.insertStage(event.id, plant.id, event.action.phase, event.occurredAt, event.recordedAt)
                event.action.weightGrams?.let {
                    records.setHarvestWeight(it.canonicalGrams() ?: invalid("plantTransferUnsupported"), event.id)
                }
            }
            records.insertEntry(event.id, plant.id, event.comment, null, event.occurredAt, event.recordedAt, event.action)
        }
    }
}

private suspend fun ServerSites.history(directory: JournalAccess, id: String, version: Long): PlantHistory {
    val events = mutableListOf<PlantEvent>()
    val ids = mutableSetOf<String>()
    var header: RemotePlant? = null
    var files = emptyList<PlantFile>()
    var excluded = 0
    do {
        val page = try {
            mobile<HistoryPage>(client.prepareGet("$mobileUrl/offline-plants/$id/history") {
                accept(ContentType.Application.Json)
                parameter("version", directory.version)
                parameter("plant_version", version)
                events.lastOrNull()?.let { parameter("after", it.version) }
            }, maxBytes = 2L * 1024 * 1024)
        } catch (e: SyncFailure) {
            if (e.status in listOf(404, 409)) invalid("plantTransferChanged")
            throw e
        }
        val plant = page.plant
        if (plant.id != id || plant.version != version || (header != null && header != plant) ||
            directory.sites.none { it.id == plant.siteId && it.name == plant.site }
        ) invalid("plantTransferChanged")
        if (plant.createdAt !in 1..253402300799999L ||
            listOfNotNull(plant.name, plant.site, plant.strain).any { it.validName() != it }
        ) invalid("plantTransferUnsupported")
        if (header == null) {
            files = page.files
            excluded = page.excluded
            if (excluded < 0 || files.size > PLANT_FILE_LIMIT) throw SyncFailure(502)
        } else if (page.files.isNotEmpty() || page.excluded != 0) throw SyncFailure(502)
        header = plant
        if (page.events.size > TRANSFER_PAGE || (page.hasMore && page.events.size != TRANSFER_PAGE)) throw SyncFailure(502)
        for (event in page.events) {
            if (Uuid.parseOrNull(event.id)?.toString() != event.id || !ids.add(event.id) ||
                event.version <= (events.lastOrNull()?.version ?: 0L) || event.version > version
            ) throw SyncFailure(502)
            if (event.occurredAt !in 1..253402300799999L || event.recordedAt !in 1..253402300799999L ||
                (event.action.changedStage && event.action.weightGrams?.let { it.canonicalGrams() == null } == true) ||
                !event.action.valid() || event.action.phase.startsWith(LOCAL_STAGE_PREFIX) || !validComment(event.comment)
            ) invalid("plantTransferUnsupported")
            events.add(event)
        }
        if (events.size > MAX_EVENTS || (page.hasMore && events.size == MAX_EVENTS)) invalid("plantTransferLimit")
    } while (page.hasMore)
    files.validatePlantFiles(ids)
    val result = PlantHistory(checkNotNull(header), events, files, excluded)
    val stages = result.stages()
    if (stages.lastOrNull()?.stage != result.plant.phase || stages.zipWithNext().any { (a, b) -> a.startedAt > b.startedAt }) {
        invalid("plantTransferUnsupported")
    }
    return result
}

internal suspend fun ServerSites.matchesUpload(
    access: JournalAccess, source: StandalonePlant, strain: String, version: Long,
): Boolean {
    if (version != source.events.size.toLong()) return false
    val history = history(access, source.id, version)
    val plant = history.plant
    if (plant.createdAt != source.createdAt || plant.strain != strain || plant.name != source.name ||
        history.events.size != source.events.size
    ) return false
    if (history.files.size != source.photos.size || history.excluded != 0) return false
    for (photo in source.photos) {
        val link = history.files.singleOrNull { it.eventIds == listOf(photo.eventId) } ?: return false
        if (link.file.size != photo.size || link.file.mediaType != photo.mediaType || link.file.sha256 != photo.sha256) return false
    }
    val same = history.events.indices.all { i ->
        val remote = history.events[i]
        val local = source.events[i]
        remote.id == local.id && remote.version == i + 1L && remote.action.kind == "imported" &&
            remote.occurredAt == local.occurredAt && remote.recordedAt == local.recordedAt &&
            remote.comment == local.comment.orEmpty() && remote.action.changedStage == (local.stage != null) &&
            remote.action.weightGrams == local.weightGrams && (local.stage == null || local.stage == remote.action.phase)
    }
    if (same) for (item in history.files) readPlantFile(item.file)
    return same
}

internal suspend fun PairedSync.transferPlant(
    action: MediaAction, root: String, open: (ProfileKey) -> SqlDriver,
): PlantTransfer {
    if (pendingCount() != 0) invalid("syncFirst")
    if (action.kind == "copyNewPlant") return uploadPlant(action, TransferProfile(root, open))
    val target = journalCache?.gallery()?.plants?.singleOrNull {
        it.canCopy && it.id == action.id && it.version == action.version
    } ?: invalid("plantTransferChanged")
    val directory = access()
    val history = server.history(directory, target.id, target.version)
    val profile = TransferProfile(root, open)
    fun inspect() = profile.readWrite { history.inspect(it, profile.media(it)) }
    val before = inspect()
    val incoming = if (before.conflict) 0 else history.events.size - before.copied
    val changed = !before.conflict && (incoming > 0 || before.files.links.isNotEmpty() || before.files.missing.isNotEmpty())
    val proof = if (changed) digest(Json.encodeToString(listOf(
        scope, directory.version, action.kind, Json.encodeToString(history), Json.encodeToString(before),
    ))) else null
    val confirm = action.proof != null
    if (confirm) {
        if (proof == null || action.proof != proof) invalid("plantTransferChanged")
        profile.withBackup(action.backupPassword.orEmpty()) { publish ->
            val content = history.files.filter { it.file.id in before.files.missing }
                .associate { it.file.id to server.readPlantFile(it.file) }
            val fresh = access()
            if (fresh.version != directory.version || server.history(fresh, target.id, target.version) != history ||
                inspect() != before || pendingCount() != 0
            ) invalid("plantTransferChanged")
            currentCoroutineContext().ensureActive()
            if (server.session?.expired(server.clock) != false) throw SyncFailure(401)
            publish()
            profile.readWrite { history.apply(it, profile.media(it), before, now(), content) }
        }
    }
    return PlantTransfer(target.id, target.version, history.plant.site, history.plant.strain, incoming, before.copied,
        history.stages().size, before.site == null, !before.exists, before.conflict, proof.takeUnless { confirm }, confirm,
        attachments = history.files.size, excluded = history.excluded, fileBytes = history.files.sumOf { it.file.size })
}
