package app.canabicultarr.engine

import app.canabicultarr.db.PendingPhotos
import app.canabicultarr.db.SnapshotInfo
import io.ktor.client.plugins.timeout
import io.ktor.client.request.accept
import io.ktor.client.request.forms.FormBuilder
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

@Serializable
private class Target(
    val id: String, val version: Long, val canPhotograph: Boolean,
    val canMaintain: Boolean = false, val canWater: Boolean = false,
    val waterLiters: String? = null, val wateringRecipe: WateringRecipe? = null,
    val canCopy: Boolean = false,
    val name: String = "", val location: List<String> = emptyList(),
    val strain: String = "", val phase: String = "", val phaseName: String? = null,
    val summary: PlantSummary? = null, val wateringDue: Boolean = false, val nextWithProducts: Boolean? = null,
    val strainId: String? = null, val locationId: String? = null,
)

@Serializable private class Catalog(
    val plants: List<Target>, val truncated: Boolean = false, val creation: PlantDestinations? = null,
    val nextPage: Int? = null, val directory: DirectoryPage? = null,
)
@Serializable private class PhotoReceipt(val id: String, val gallery: Boolean)

@Serializable internal class Gallery(
    val plants: List<PhotoTarget>, val truncated: Boolean, val creation: PlantDestinations? = null,
    val strains: List<DirectoryEntry> = emptyList(), val locations: List<DirectoryEntry> = emptyList(),
)

internal data class PhotoPermission(val scope: String, val expiresAt: Long, val plant: Uuid, val version: Long)

private suspend fun PairedSync.catalog(directory: JournalAccess): Gallery {
    val targets = mutableMapOf<String, Target>()
    val locations = mutableListOf<PlantChoice>()
    val strains = mutableListOf<PlantChoice>()
    val catalogStrains = mutableMapOf<String, CatalogStrain>()
    val catalogLocations = mutableMapOf<String, CatalogLocation>()
    var number = 1
    var catalog: Catalog
    do {
        catalog = server.catalogPage("offline-plants", number, directory.version)
        if (catalog.plants.size > 100) throw SyncFailure(502)
        for (target in catalog.plants) {
            if (targets.put(target.id, target) != null) throw SyncFailure(502)
        }
        catalog.directory?.let { page ->
            if (page.strains.size > 100 || page.locations.size > 100) throw SyncFailure(502)
            for (row in page.strains) if (catalogStrains.put(row.id, row) != null) throw SyncFailure(502)
            for (row in page.locations) if (catalogLocations.put(row.id, row) != null) throw SyncFailure(502)
        }
        catalog.creation?.validated()?.let {
            locations.addAll(it.locations)
            strains.addAll(it.strains)
        }
        number = nextCatalogPage(number, catalog.nextPage) ?: break
    } while (true)
    if (locations.distinctBy { it.id }.size != locations.size || strains.distinctBy { it.id }.size != strains.size) {
        throw SyncFailure(502)
    }
    val choices = if (catalog.creation != null) PlantDestinations(locations, strains) else null
    val names = targets.values.groupingBy { it.name }.eachCount()
    val plants = mutableListOf<PhotoTarget>()
    for (target in targets.values) {
        if (Uuid.parseOrNull(target.id)?.toString() != target.id || target.version < 1 || target.name.length > 512 ||
            target.location.size > 3 || target.location.any { it.length > 240 }
        ) throw SyncFailure(502)
        val name = when {
            target.name.isBlank() -> target.id
            names.getValue(target.name) > 1 -> "${target.name} #${target.id.takeLast(8)}"
            else -> target.name
        }
        val label = (listOf(name) + target.location).joinToString(" · ")
        val wateringDue = target.canWater && target.wateringDue
        val facts = target.summary?.facts(
            target.id, name, target.strain, target.location, target.phase, target.phaseName,
            target.nextWithProducts.takeIf { wateringDue },
        ).orEmpty()
        if (facts.isNotEmpty() || target.canPhotograph || target.canWater || target.canMaintain || target.canCopy) {
            val recipe = target.wateringRecipe?.takeIf { target.canWater && directory.stockEnabled }?.validated()
            plants += PhotoTarget(
                target.id, target.version, label, target.canPhotograph, target.canMaintain, target.canWater,
                target.waterLiters?.takeIf { target.canWater }?.checkedVolume(),
                recipe?.products.orEmpty(), recipe?.validUntil, target.canCopy, facts,
                wateringDue = wateringDue,
                // Only expose links present in this profile's fully downloaded directory.
                strainId = target.strainId?.takeIf { it in catalogStrains },
                locationId = target.locationId?.takeIf { it in catalogLocations },
                category = when (target.phase) {
                    "planned", "maturation" -> target.phase
                    "", "archived" -> "other"
                    else -> "active"
                },
            )
        }
    }
    return Gallery(plants, catalog.truncated, choices,
        catalogStrains.values.map { it.entry() },
        catalogLocations.values.map { it.entry() },
    )
}

internal suspend fun PairedCache.refreshGallery(directory: JournalAccess) = refresh("gallery", directory) {
    val gallery = sync.catalog(access)
    val data = server.json.encodeToString(gallery).encodeToByteArray()
    update {
        publish(data)
        pauseDeniedUploads(gallery, access.version)
    }
}

// Check the entire queue before the first network write, including operations still in backoff.
private fun PairedCache.pauseDeniedUploads(gallery: Gallery, version: String) {
    val photos = sync.pendingPhotos()
    val care = sync.care.pending(scope).executeAsList()
    if (photos.isEmpty() && care.isEmpty()) return
    val targets = gallery.plants.associateBy { it.id }
    for (row in photos) {
        if (row.retry_at != null && targets[row.plant_id]?.canAttach != true) {
            sync.photos.failed("photoUnavailable", null, scope, row.upload_id, row.attempts, row.version)
        }
    }
    for (row in care) {
        if (row.retry_at == null) continue
        val plant = targets[row.plant_id]
        if (plant == null || readCare(row)?.allowed(plant, row.byte_count > 0, version) != true) {
            sync.care.failed("careUnavailable", null, scope, row.operation_id, row.attempts, row.version)
        }
    }
}

internal fun PairedCache.gallery(snapshot: SnapshotInfo? = current("gallery")): Gallery? = snapshot?.let {
    server.json.decodeFromString<Gallery>(read(it).decodeToString())
}

internal fun PairedCache.permission(id: String?, version: Long?): PhotoPermission {
    val snapshot = current("gallery") ?: invalid("syncFirst")
    val gallery = server.json.decodeFromString<Gallery>(read(snapshot).decodeToString())
    val target = gallery.plants.singleOrNull { it.canAttach && it.id == id && it.version == version } ?: invalid("photoUnavailable")
    return PhotoPermission(scope, checkNotNull(snapshot.expires_at), Uuid.parse(target.id), target.version)
}

private fun PairedCache.photoContext(id: String, plant: String, size: Long, offset: Int) =
    "$scope/gallery/$id/$plant/$size/$offset"

internal fun PairedCache.enqueuePhoto(permission: PhotoPermission, content: ByteArray): String {
    if (permission.scope != scope || permission.expiresAt <= sync.now()) throw SyncFailure(403)
    if (!content.isTransferableImage()) invalid("invalidMedia")
    val id = Uuid.random().toString()
    val plant = permission.plant.toString()
    val size = content.size.toLong()
    sync.photos.transaction {
        sync.checkTransferLimit(size)
        sync.photos.enqueue(id, scope, plant, permission.version, sync.now(), size)
        vault.storeBlocks(content, { photoContext(id, plant, size, it) }) { offset, part ->
            sync.photos.addBlock(id, offset, part)
        }
    }
    return id
}

private fun PairedCache.photoBytes(row: PendingPhotos): ByteArray? {
    val blocks = sync.photos.blocks(scope, row.upload_id, row.version, ::SealedBlock).executeAsList()
    val content = vault.restoreUpload(row.byte_count, blocks) {
        photoContext(row.upload_id, row.plant_id, row.byte_count, it)
    }
    if (content == null) {
        // A concurrent sender may already have removed the blocks. Only pause the same unsent attempt.
        sync.photos.failed("photoDamaged", null, scope, row.upload_id, row.attempts, row.version)
    }
    return content
}

internal suspend inline fun <reified T> ServerSites.sendFile(
    endpoint: String, content: ByteArray, stem: String, fields: FormBuilder.() -> Unit,
): T {
    val mediaType = content.mediaType()
    val name = "$stem." + mediaType.substringAfter('/')
    val body = MultiPartFormDataContent(formData {
        fields()
        append("file", content, Headers.build {
            append(HttpHeaders.ContentType, mediaType)
            append(HttpHeaders.ContentDisposition, "filename=\"$name\"")
        })
    })
    return mobile(client.preparePost("$mobileUrl/$endpoint") {
        timeout { requestTimeoutMillis = 60_000 }
        accept(ContentType.Application.Json)
        setBody(body)
    })
}

internal suspend fun ServerSites.uploadAttachment(
    id: String, plant: String, version: Long, access: JournalAccess, content: ByteArray, gallery: Boolean,
): String {
    val receipt = sendFile<PhotoReceipt>(
        "offline-attachments/${Uuid.parse(plant)}", content, (if (gallery) "photo-" else "attachment-") + Uuid.parse(id),
    ) {
        append("account_id", access.accountId)
        append("device_id", access.deviceId)
        append("upload_id", id)
        append("version", version.toString())
        append("gallery", if (gallery) "1" else "0")
    }
    if (receipt.gallery != gallery) throw SyncFailure(502)
    return Uuid.parseOrNull(receipt.id)?.toString() ?: throw SyncFailure(502)
}

internal suspend fun PairedCache.flushPhotos(directory: JournalAccess? = null) {
    val batch = sync.pendingPhotos().filter { it.retry_at != null && it.retry_at <= sync.now() }
    if (batch.isEmpty()) return
    val allowed = directory?.let { gallery()?.plants.orEmpty().filter { it.canAttach }.map { it.id }.toSet() }
    sync.dispatch(batch, { row, failure ->
        val (error, retry) = sync.failureState(failure, row.attempts, "photoUnavailable")
        sync.photos.failed(error, retry, scope, row.upload_id, row.attempts, row.version)
    }, directory) { row, access ->
        if (allowed != null && row.plant_id !in allowed) throw SyncFailure(422)
        val bytes = photoBytes(row) ?: return@dispatch
        // Replay the original version. The server checks its receipt before testing the plant version.
        val receipt = server.uploadAttachment(
            row.upload_id, row.plant_id, row.version, access, bytes, gallery = true,
        )
        sync.photos.transaction {
            if (sync.photos.acknowledge(receipt, sync.now(), scope, row.upload_id).value == 1L) {
                sync.photos.removeBlocks(row.upload_id)
            } else {
                sync.photos.failed("receiptConflict", null, scope, row.upload_id, row.attempts, row.version)
            }
        }
    }
}

internal fun PairedSync.retryPhoto(row: PendingPhotos, confirmed: PhotoPermission): Boolean {
    if (confirmed.scope != scope || confirmed.expiresAt <= now()) throw SyncFailure(403)
    return photos.resume(confirmed.version, scope, row.upload_id, confirmed.plant.toString(), row.attempts).value == 1L
}

internal fun PairedSync.discardPausedPhoto(row: PendingPhotos) = photos.transactionWithResult {
    val removed = photos.discardPaused(scope, row.upload_id, row.attempts).value == 1L
    if (removed) photos.removeBlocks(row.upload_id)
    removed
}
