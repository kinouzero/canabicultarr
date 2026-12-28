package app.canabicultarr.engine

import kotlin.io.encoding.Base64
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

@Serializable
class MediaAction(
    val kind: String,
    val id: String? = null,
    val version: Long? = null,
    val attempts: Long? = null,
    val search: String? = null,
    val ids: List<String> = emptyList(),
    val maintenanceType: String? = null,
    val liters: String? = null,
    val products: List<CareDose> = emptyList(),
    val comment: String? = null,
    val proof: String? = null, val backupPassword: String? = null,
    val locationId: String? = null, val strainId: String? = null,
)

internal fun MediaAction?.accepts(file: ByteArray?) = when (this?.kind) {
    "addPhoto" -> file != null
    "watering", "maintenance" -> true
    else -> file == null
}

@Serializable
class PhotoDraft(
    val id: String, val label: String?, val version: Long?, val attempts: Long,
    val createdAt: Long, val paused: Boolean, val error: String?, val retryAt: Long?,
)

@Serializable
class LibraryFile(val id: String, val label: String)

@Serializable
class FileCopy(val name: String, val content: String)

@Serializable
data class ConnectedMedia(
    val plants: List<PhotoTarget>?,
    val truncated: Boolean,
    val uploads: List<PhotoDraft>,
    val careDrafts: List<CareDraft>,
    val files: List<LibraryFile>,
    val partial: Boolean,
    val results: List<LibraryFile>?,
    val export: FileCopy?,
    val transfer: PlantTransfer? = null,
    val imports: PlantImports? = null,
    val strains: List<DirectoryEntry> = emptyList(), val locations: List<DirectoryEntry> = emptyList(),
    val catalogSyncedAt: Long? = null, val catalogExpiresAt: Long? = null,
    val overview: ConnectedOverview? = null,
)

private fun RemoteFile.choice(): LibraryFile {
    val label = listOf(title, name).filter { it.isNotBlank() }.distinct().joinToString(" · ")
    return LibraryFile(id, label + " · " + ((size + 1023) / 1024) + " KiB")
}

private fun PairedCache.exportFile(id: String?, selection: Selection?): FileCopy {
    val entry = selection?.files?.singleOrNull { it.id == id } ?: invalid("fileUnavailable")
    val bytes = try {
        file(Uuid.parse(entry.id))
    } catch (failure: SyncFailure) {
        if (failure.status != 409) throw failure
        null
    } ?: invalid("fileUnavailable")
    return fileCopy(entry.id, entry.mediaType, bytes)
}

internal fun fileCopy(id: String, mediaType: String, bytes: ByteArray): FileCopy {
    // Never use a server-supplied path, filename or executable extension in the save dialog.
    val extension = when (mediaType) {
        "image/jpeg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "application/pdf" -> "pdf"
        "text/plain" -> "txt"
        "application/csv", "text/csv" -> "csv"
        else -> invalid("fileUnavailable")
    }
    return FileCopy("Canabicultarr-" + Uuid.parse(id) + "." + extension, Base64.encode(bytes))
}

internal fun PairedCache.media(
    action: MediaAction?, results: List<LibraryFile>?, onDamage: () -> Unit,
    allowCopy: Boolean = false, standalone: (() -> List<PlantChoice>)? = null,
): ConnectedMedia {
    val snapshot = current("gallery")
    val gallery = optionalSnapshot(onDamage) { gallery(snapshot) }
    val now = sync.now()
    val targets = gallery?.plants.orEmpty().asSequence().map { it.visible(now, allowCopy) }.filter {
        it.facts.isNotEmpty() || it.canWater || it.canMaintain || it.canAttach || it.canCopy
    }.associateByTo(linkedMapOf()) { it.id }
    // Count only drafts the current grant still lets us associate with a plant.
    fun recordPending(target: PhotoTarget, paused: Boolean, kind: String) {
        targets[target.id] = target.copy(
            pendingCount = target.pendingCount + 1, pausedCount = target.pausedCount + if (paused) 1 else 0,
            // A queued watering takes precedence over the last server snapshot.
            wateringDue = target.wateringDue && kind != "watering",
            facts = if (kind == "watering") target.facts.filterNot { it.label == "plannedWatering" } else target.facts,
        )
    }
    val uploads = sync.pendingPhotos().map { row ->
        val target = targets[row.plant_id]?.takeIf { it.canAttach }
        if (target != null) recordPending(target, row.retry_at == null, "photo")
        PhotoDraft(
            row.upload_id, target?.label, target?.version?.takeUnless { row.error == "photoDamaged" },
            row.attempts, row.created_at,
            row.retry_at == null, row.error, row.retry_at?.takeIf { it > 0 },
        )
    }
    val care = careDrafts(targets, snapshot?.directory_version, ::recordPending)
    val selection = optionalSnapshot(onDamage) { selection() }
    val choices = gallery?.creation?.takeIf { allowCopy && it.locations.isNotEmpty() && it.strains.isNotEmpty() }
    val sources = if (choices != null) standalone?.invoke().orEmpty() else emptyList()
    return ConnectedMedia(
        gallery?.let { targets.values.toList() }, gallery?.truncated ?: false, uploads, care,
        selection?.files.orEmpty().map { it.choice() }, selection?.complete == false, results,
        if (action?.kind == "export") exportFile(action.id, selection) else null,
        strains = gallery?.strains.orEmpty().withTotals(targets.values) { it.strainId },
        locations = gallery?.locations.orEmpty().withTotals(targets.values) { it.locationId },
        overview = targets.values.overview(),
        catalogSyncedAt = snapshot?.saved_at?.takeIf { gallery != null },
        catalogExpiresAt = if (gallery == null) null else listOfNotNull(
            snapshot?.expires_at, current("journal")?.expires_at,
            server.session?.let { Instant.parse(it.expiresAt).toEpochMilliseconds() },
        ).minOrNull(),
        imports = if (choices == null || sources.isEmpty()) null else
            PlantImports(sources.take(100), choices.locations, choices.strains, sources.size > 100),
    )
}

// Commit local decisions before touching the network. A lost response must not recreate the draft.
internal fun PairedCache.changeMedia(action: MediaAction, photo: ByteArray?): Boolean {
    when (action.kind) {
        "maintenance", "watering", "retryCare", "discardCare" -> changeCare(action, photo)
        "addPhoto" -> {
            val target = permission(action.id, action.version)
            try {
                enqueuePhoto(target, photo ?: invalid("photoHint"))
            } catch (failure: LocalFailure) {
                if (failure.code == "invalidMedia") invalid("photoHint")
                throw failure
            }
        }
        "retryPhoto", "discardPhoto" -> {
            val row = sync.pendingPhotos().singleOrNull {
                it.upload_id == action.id && it.attempts == action.attempts && it.retry_at == null
            } ?: invalid("draftChanged")
            val updated = if (action.kind == "retryPhoto") {
                if (row.error == "photoDamaged") invalid("photoDamaged")
                sync.retryPhoto(row, permission(row.plant_id, action.version))
            } else {
                sync.discardPausedPhoto(row)
            }
            if (!updated) invalid("draftChanged")
        }
        "clearFiles" -> clearFiles()
        "gallery", "findFiles", "download", "resume", "export" -> return false
        else -> invalid()
    }
    return true
}

internal suspend fun PairedCache.syncPlants(directory: JournalAccess, load: Boolean) {
    if (!load && sync.pendingPhotos().isEmpty() && sync.care.pending(scope).executeAsList().isEmpty()) return
    refreshGallery(directory)
    flushPhotos(directory)
    flushCare(directory)
}

internal suspend fun PairedCache.syncFiles(
    directory: JournalAccess, action: MediaAction?, onIssue: (String) -> Unit,
): List<LibraryFile>? {
    suspend fun <T> attempt(operation: suspend () -> T): T? = try {
        operation()
    } catch (failure: LocalFailure) {
        onIssue(failure.code)
        null
    } catch (failure: SyncFailure) {
        if (!failure.invalidatesSnapshot) throw failure
        onIssue("fileUnavailable")
        null
    }

    // Removing an outdated selection must not cancel the search for its replacement.
    attempt { syncSelection(directory, action) { onIssue("fileUnavailable") } }
    if (action?.kind != "findFiles") return null
    return attempt { server.searchFiles(action.search.orEmpty()).map { it.choice() } }
}

private suspend fun PairedCache.syncSelection(
    directory: JournalAccess, action: MediaAction?, onDamage: () -> Unit,
) {
    val stored = if (action?.kind == "download") null else optionalSnapshot(onDamage) { selection() }
    when (action?.kind) {
        "download" -> downloadFiles(action.ids.map { Uuid.parseOrNull(it) ?: invalid() }, directory)
        "resume" -> {
            if (stored == null || stored.complete) invalid("fileUnavailable")
            downloadFiles(stored.files.map { Uuid.parse(it.id) }, directory, resume = stored)
        }
        else -> if (stored != null) {
            refresh("files", directory) { server.checkFiles(stored) }
        }
    }
}
