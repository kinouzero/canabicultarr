package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.cash.sqldelight.db.SqlDriver
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.io.IOException
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val PAGE_SIZE = 64L
private const val MAX_RECORDS = 1_000_000L
private const val MAX_DOCUMENTS = 10_000L
internal const val MAX_ARCHIVE_BYTES = 8L * 1024 * 1024 * 1024

@Serializable
internal class BackupRequest(val operation: String, val password: String = "")

@Serializable
data class BackupTotals(
    val sites: Long, val strains: Long, val plants: Long, val stages: Long, val entries: Long,
    val reminders: Long, val items: Long, val movements: Long, val notes: Long, val documents: Long, val bytes: Long,
    val links: Long = 0, val rooms: Long = 0, val zones: Long = 0, val placements: Long = 0,
    val presets: Long = 0, val itemSettings: Long = 0, val seedStocks: Long = 0, val origins: Long = 0,
    val rules: Long = 0, val assets: Long = 0, val channels: Long = 0, val readings: Long = 0, val windows: Long = 0,
    val strainRules: Long = 0, val destinations: Long = 0, val assetPlaces: Long = 0, val acknowledgments: Long = 0,
    val strainPhotos: Long = 0, val folders: Long = 0, val fileLocations: Long = 0, val archivedFiles: Long = 0,
    val fileVersions: Long = 0, val fileInfo: Long = 0, val locationPhotos: Long = 0,
    val allocations: Long = 0, val relocations: Long = 0, val stagePaths: Long = 0, val customStages: Long = 0,
    val stageFertilizers: Long = 0, val fertilizerPeriods: Long = 0,
    val stageSubstrates: Long = 0, val repots: Long = 0, val substrateUses: Long = 0, val corrections: Long = 0,
    val archivedStrains: Long = 0, val alertPolicies: Long = 0,
) {
    internal fun count(): Long {
        val counts = listOf(sites, strains, plants, stages, entries, reminders, items, movements, notes, documents, links,
            rooms, zones, placements, presets, itemSettings, seedStocks, origins, rules, assets, channels, readings, windows,
            strainRules, destinations, assetPlaces, acknowledgments, strainPhotos, folders, fileLocations, archivedFiles,
            fileVersions, fileInfo, locationPhotos, allocations, relocations, stagePaths, customStages, stageFertilizers, fertilizerPeriods,
            stageSubstrates, repots, substrateUses, corrections, archivedStrains, alertPolicies)
        archiveCheck(archivedStrains <= strains && alertPolicies <= channels)
        archiveCheck(stageSubstrates <= MAX_STAGES * MAX_SUBSTRATES && repots <= entries && substrateUses <= movements)
        archiveCheck(fertilizerPeriods <= (MAX_STAGES * MAX_PERIODS).toLong())
        archiveCheck(stageFertilizers <= (MAX_STAGES + fertilizerPeriods) * MAX_STAGE_PRODUCTS)
        archiveCheck(customStages + PlantSummary.stages.size <= MAX_STAGES)
        archiveCheck(counts.all { it in 0..MAX_RECORDS } && counts.sum() <= MAX_RECORDS)
        archiveCheck(fileLocations <= documents && archivedFiles <= documents && fileVersions <= documents && fileInfo <= documents)
        archiveCheck(documents <= MAX_DOCUMENTS && bytes in 0..MAX_ARCHIVE_BYTES)
        return counts.sum()
    }
}

@Serializable private class Manifest(
    val createdAt: String, val totals: BackupTotals, val splitStock: Boolean = false, val wateringMode: String = "alternate",
)
@Serializable private class SavedAllocation(val sequence: Long, val item: String, val place: String, val units: Long)
@Serializable private class SavedRelocation(
    val sequence: Long, val item: String, val source: String?, val target: String?, val units: Long, val at: Long,
)
@Serializable private class SavedSite(val id: String, val name: String, val createdAt: String, val overviewLayout: String? = null)
@Serializable private class SavedPlant(
    val id: String, val siteId: String, val strainId: String, val name: String?, val createdAt: Long,
)
@Serializable private class SavedLocation(val id: String, val parent: String, val name: String)
@Serializable private class SavedPlacement(
    val sequence: Long, val plant: String, val room: String?, val zone: String?, val changedAt: Long,
)
@Serializable private class SavedFileInfo(
    val documentId: String, val title: String, val description: String?, val metadataVersion: Long,
) {
    fun validate() {
        documentId.uuid()
        archiveCheck(title.fileTitle() == title && description?.fileDescription() == description)
        archiveCheck(metadataVersion in 1 until Long.MAX_VALUE)
    }
}
@Serializable private class SavedFileVersion(val documentId: String, val seriesId: String, val revision: Long)
@Serializable private class SavedFileLocation(val documentId: String, val folderId: String)
@Serializable private class SavedLocationPhoto(
    val sequence: Long, val siteId: String?, val roomId: String?, val zoneId: String?, val documentId: String,
)
@Serializable private class SavedStrainPhoto(val sequence: Long, val strainId: String, val documentId: String)
@Serializable private class SavedCorrection(
    val sequence: Long, val entry: String, val note: String, val reason: String, val correctedAt: Long,
)
@Serializable private class SavedLink(val sequence: Long, val plantId: String, val documentId: String, val eventId: String?)
@Serializable private class SavedReminder(
    val id: String, val plantId: String, val label: String, val dueAt: Long,
    val createdAt: Long, val completedAt: Long?,
)
@Serializable private class SavedNote(
    val sequence: Long, val id: String, val siteId: String, val title: String, val body: String, val occurredAt: Long,
)

private val presetKinds = setOf("templates", "places", "eventTypes", "careTypes", "careAlias", "measureTypes")

@Serializable private class SavedPreset(val id: String, val kind: String, val name: String, val body: String) {
    init {
        id.uuid()
        name.text()
        archiveCheck(kind in presetKinds)
        when (kind) {
            "templates" -> body.text(1600)
            "measureTypes" -> archiveCheck(validMeasurementType(body))
            "careAlias" -> { name.text(80); body.uuid() }
            else -> archiveCheck(body.isEmpty())
        }
    }
}

@Serializable private class SavedItemSettings(
    val item: String, val kind: String, val location: String?, val minimum: Long, val capacity: Long? = null,
) {
    init {
        item.uuid()
        location?.uuid()
        archiveCheck(kind in stockKinds)
        archiveCheck(capacity == null || kind == "stockPot" && capacity in 1..1_000_000_000L)
        archiveCheck(minimum >= 0)
    }
}

@Serializable private class SavedSeedStock(val strain: String, val item: String) {
    init {
        strain.uuid()
        item.uuid()
    }
}

@Serializable private class SavedOrigin(
    val plant: String, val parent: String?, val movement: String?, val mother: Long,
) {
    init {
        plant.uuid()
        parent?.uuid()
        movement?.uuid()
        archiveCheck(mother in 0..1 && (parent == null || (parent != plant && movement == null)))
    }
}

@Serializable private class SavedCustomStage(val id: String, val name: String, val position: Long) {
    init {
        archiveCheck(id.startsWith(LOCAL_STAGE_PREFIX))
        id.removePrefix(LOCAL_STAGE_PREFIX).uuid()
        name.text(80)
        archiveCheck(!name.startsWith(LOCAL_STAGE_PREFIX) && name.lowercase() !in PlantSummary.stages)
    }
}

@Serializable private class SavedStagePath(
    val id: String, val source: String, val target: String, val name: String, val position: Long,
    val requiresHarvestWeight: Long = 0,
) {
    init {
        id.uuid()
        name.text()
        archiveCheck(source != target && position in 1..9999 && requiresHarvestWeight in 0..1)
    }
}

@Serializable private class SavedSubstrate(val sequence: Long, val stage: String, val item: String, val units: Long)

@Serializable private class SavedRepot(
    val sequence: Long, val entry: String, val plant: String, val issue: String?, val capacity: Long?,
    val place: String?, val disposition: String?, val receipt: String?,
)

@Serializable private class SavedUse(val movement: String, val entry: String)

@Serializable private class SavedPeriod(
    val sequence: Long, val id: String, val stage: String, val name: String, val unit: String,
    val start: Long, val end: Long?,
)

@Serializable private class SavedFertilizer(
    val sequence: Long, val stage: String, val item: String, val doseMilli: Long, val period: String? = null,
)

@Serializable private class SavedRule(
    val stage: String, val days: Long, val next: String?, val reminder: String,
    val icon: String? = null, val watering: Long? = null, val maintenance: Long? = null,
    val waterMl: Long? = null, val flushDays: Long? = null,
) {
    init {
        archiveCheck(days in 0..9999)
        archiveCheck(icon == null || icon in stageSymbols)
        archiveCheck(listOfNotNull(watering, maintenance).all { it == 0L || it == 1L })
        archiveCheck(waterMl == null || waterMl in 1..1_000_000_000L)
        archiveCheck(flushDays == null || flushDays in 0..3650)
        if (!canConfigureWatering(stage)) archiveCheck(watering != 1L && maintenance != 1L && waterMl == null && flushDays == null)
        if (reminder.isNotEmpty()) reminder.text()
    }
}

@Serializable private class SavedStrainRule(
    val sequence: Long, val strain: String, val stage: String, val days: Long?, val reminder: String?,
    val flushDays: Long? = null,
) {
    init {
        strain.uuid()
        archiveCheck(flushDays == null || (canConfigureWatering(stage) && flushDays in 0..3650))
        archiveCheck(days != null || flushDays != null)
        archiveCheck((days == null) == (reminder == null))
        archiveCheck(days == null || days in 0..9999)
        if (reminder != null && ((days ?: 0) > 0 || reminder.isNotEmpty())) reminder.text()
    }
}

@Serializable private class SavedDestination(
    val sequence: Long, val site: String, val stage: String, val room: String, val zone: String?,
) {
    init {
        site.uuid()
        room.uuid()
        zone?.uuid()
    }
}

@Serializable private class SavedAssetPlace(val asset: String, val room: String, val zone: String?) {
    init {
        asset.uuid()
        room.uuid()
        zone?.uuid()
    }
}

@Serializable private class SavedAcknowledgment(val reading: String, val at: Long) {
    init {
        reading.uuid()
        at.timestamp()
    }
}

@Serializable private class SavedAsset(
    val id: String, val site: String, val plant: String?, val name: String, val kind: String, val enabled: Long,
) {
    init {
        id.uuid()
        site.uuid()
        plant?.uuid()
        name.text()
        archiveCheck(kind in equipmentKinds && enabled in 0..1)
    }
}

@Serializable private class SavedChannel(
    val id: String, val asset: String, val name: String, val kind: String, val unit: String,
    val low: Double?, val high: Double?, val enabled: Long, val favoriteRank: Long? = null,
    val tileScope: String? = null, val tilePosition: Long? = null,
) {
    init {
        id.uuid()
        asset.uuid()
        name.text()
        unit.text(24)
        if (kind !in measurementKinds) kind.uuid()
        archiveCheck(enabled in 0..1)
        archiveCheck(low?.validReading() != false && high?.validReading() != false)
        archiveCheck(low == null || high == null || low < high)
        archiveCheck(favoriteRank == null || favoriteRank in 1..9999)
        archiveCheck((tileScope == null) == (tilePosition == null))
        if (tileScope != null) {
            archiveCheck(tileScope.substringBefore(':') in setOf("site", "room", "zone", "plant"))
            tileScope.substringAfter(':', "").uuid()
            archiveCheck(tilePosition != null && tilePosition in 0..100)
        }
    }
}

@Serializable private class SavedAlertPolicy(
    val channel: String, val enabled: Long, val severity: String, val missingMinutes: Long?, val startedAt: Long,
) {
    init {
        channel.uuid()
        archiveCheck(enabled in 0..1 && severity in setOf("info", "warning", "critical"))
        archiveCheck(missingMinutes == null || missingMinutes in 1..525_600)
        startedAt.timestamp()
    }
}

@Serializable private class SavedWindow(val asset: String, val start: Long, val end: Long) {
    init {
        asset.uuid()
        archiveCheck(start in 0..1439 && end in 0..1439 && start != end)
    }
}

@Serializable private class SavedReading(
    val id: String, val channel: String, val plant: String?, val measuredAt: Long, val receivedAt: Long,
    val value: Double, val source: String, val quality: String, val formerPlant: String? = null,
) {
    init {
        id.uuid()
        channel.uuid()
        plant?.uuid()
        formerPlant?.uuid()
        archiveCheck(formerPlant == null || plant == null)
        measuredAt.timestamp()
        archiveCheck(measuredAt == receivedAt && source == "manual" && quality == "good" && value.validReading())
    }
}

private fun String.uuid() = archiveCheck(Uuid.parseOrNull(this)?.toString() == this)
private fun String.text(limit: Int = 120) = archiveCheck(validName(limit) == this)
private fun Long.timestamp() = archiveCheck(this in 1..253402300799999L)

internal fun copyBackup(directory: Path, archive: Path, file: Path, check: () -> Unit) {
    val files = SystemFileSystem
    if (files.exists(file)) throw LocalFailure(409, "backupFileExists")
    val info = files.metadataOrNull(archive) ?: invalid(if (archive.name == PREVIOUS_ARCHIVE) "transferNoBackup" else "backupScheduleMissing")
    val resolved = files.resolve(archive)
    archiveCheck(info.isRegularFile && info.size in 1..MAX_ARCHIVE_BYTES &&
        resolved.parent == files.resolve(directory) && resolved.name == archive.name)
    try {
        files.source(archive).buffered().use { input ->
            files.sink(file).buffered().use { output ->
                var remaining = info.size
                while (remaining > 0) {
                    check()
                    val chunk = input.readByteArray(minOf(remaining, 64L * 1024).toInt())
                    output.write(chunk)
                    remaining -= chunk.size
                }
            }
        }
    } catch (failure: Exception) {
        files.delete(file, mustExist = false)
        throw failure
    }
}

/** Verification requires an isolated, in-memory driver and never receives a live media directory. */
internal fun BackupRequest.execute(
    directory: Path?, file: Path, open: () -> SqlDriver, cancelled: () -> Boolean,
): LocalResult<BackupTotals> {
    val verifying = operation == "verify"
    if (!file.isAbsolute || verifying != (directory == null) ||
        operation !in setOf("export", "restore", "previous", "verify")) {
        return LocalResult(400, error = "invalidRequest")
    }
    if (password.isNotEmpty() && (password.isBlank() || password.length !in 12..256)) {
        return LocalResult(422, error = "backupPasswordLength")
    }
    return localCall(cancelled, open) { db, check ->
        val backup = ProfileBackup(db, directory, check)
        val files = SystemFileSystem
        if (operation == "previous" && directory != null) {
            copyBackup(directory, Path(directory, PREVIOUS_ARCHIVE), file, check)
            return@localCall LocalResult(200)
        }
        val totals = if (operation == "export") {
            if (files.exists(file)) throw LocalFailure(409, "backupFileExists")
            try {
                val result = files.sink(file).buffered().use { backup.export(BackupWriter(it, password)) }
                if (checkNotNull(files.metadataOrNull(file)).size > MAX_ARCHIVE_BYTES) invalid("backupTooLarge")
                result
            } catch (failure: Exception) {
                files.delete(file, mustExist = false)
                throw failure
            }
        } else {
            val info = files.metadataOrNull(file) ?: missing()
            archiveCheck(info.isRegularFile && info.size in 1..MAX_ARCHIVE_BYTES)
            try {
                files.source(file).buffered().use { backup.restore(BackupReader(it, password, verifying)) }
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: LocalFailure) {
                throw failure
            } catch (_: kotlinx.io.EOFException) {
                invalid("backupInvalid")
            } catch (failure: IOException) {
                throw failure
            } catch (_: Exception) {
                // Includes malformed values, duplicate keys and broken references.
                invalid("backupInvalid")
            }
        }
        LocalResult(200, listOf(totals))
    }
}

private class ProfileBackup(
    private val db: ProfileDatabase, directory: Path?, private val checkCancelled: () -> Unit,
) {
    private val rows = db.backupQueries
    private val records = db.recordsQueries
    private val locations = db.dashboardQueries
    private val media = directory?.let { MediaStore(it, records) }

    private fun totals() = rows.totals(::BackupTotals).executeAsOne()

    private fun verify(totals: BackupTotals) {
        archiveCheck(rows.reachableFolders(MAX_FOLDER_DEPTH).executeAsOne() == totals.folders)
        archiveCheck(!rows.invalidPlacements().executeAsOne() && !rows.invalidPlans().executeAsOne())
        archiveCheck(!rows.invalidStockSettings().executeAsOne() && !rows.invalidOrigins().executeAsOne())
        checkCancelled()
        archiveCheck(!rows.invalidRepots().executeAsOne())
        archiveCheck(!rows.invalidAllocations().executeAsOne())
        archiveCheck(!rows.invalidEquipment().executeAsOne())
        archiveCheck(db.validMeasurementTypes(checkCancelled))
        archiveCheck(!db.careTypesQueries.invalidAliases().executeAsOne())
        archiveCheck(!rows.invalidCorrections().executeAsOne())
        archiveCheck(!rows.invalidFileVersions().executeAsOne())
        archiveCheck(!rows.invalidBalances().executeAsOne() && !rows.invalidPhotos().executeAsOne())
        checkCancelled()
    }

    private inline fun <reified T, Key> BackupWriter.pages(
        count: Long, first: Key, key: (T) -> Key, query: (Key, Long) -> List<T>,
    ) {
        var after = first
        var left = count
        while (left > 0) {
            checkCancelled()
            val size = minOf(left, PAGE_SIZE)
            val batch = query(after, size)
            archiveCheck(batch.size.toLong() == size)
            page(batch)
            after = key(batch.last())
            left -= size
        }
    }

    fun export(output: BackupWriter): BackupTotals = db.transactionWithResult {
        val counts = totals()
        counts.count()
        verify(counts)
        output.page(Manifest(Clock.System.now().toString(), counts, splitStock = true,
            wateringMode = db.wateringQueries.mode().executeAsOne()))
        val documents = mutableListOf<Document>()
        output.pages(counts.documents, "", Document::id) { id, n ->
            rows.documents(id, n, ::Document).executeAsList().also { documents.addAll(it) }
        }
        for (doc in documents) {
            checkCancelled()
            archiveCheck(doc.byteCount in 1..MAX_MEDIA_BYTES.toLong())
            output.write(checkNotNull(media).bytes(doc))
        }
        if (counts.customStages > 0) output.page(db.customStagesQueries.allStages(::SavedCustomStage).executeAsList())
        output.pages(counts.sites, "", SavedSite::id) { id, n -> rows.sites(id, n, ::SavedSite).executeAsList() }
        output.pages(counts.strains, "", Strain::id) { id, n -> rows.strains(id, n, ::localStrain).executeAsList() }
        output.pages(counts.plants, "", SavedPlant::id) { id, n -> rows.plants(id, n, ::SavedPlant).executeAsList() }
        output.pages(counts.stages, "", Stage::id) { id, n ->
            rows.stages(id, n) { entry, plant, stage, started, created, action, weight ->
                Stage(entry, plant, stage, started, created, actionName = action, harvestWeightGrams = weight)
            }.executeAsList()
        }
        output.pages(counts.entries, "", JournalEntry::id) { id, n ->
            rows.entries(id, n, ::localEntry).executeAsList()
        }
        output.pages(counts.reminders, "", SavedReminder::id) { id, n ->
            rows.reminders(id, n, ::SavedReminder).executeAsList()
        }
        output.pages(counts.items, "", StockItem::id) { id, n -> rows.items(id, n, ::StockItem).executeAsList() }
        output.pages(counts.movements, "", Movement::id) { id, n -> rows.movements(id, n, ::Movement).executeAsList() }
        output.pages(counts.notes, 0L, SavedNote::sequence) { seq, n -> rows.notes(seq, n, ::SavedNote).executeAsList() }
        output.pages(counts.links, 0L, SavedLink::sequence) { seq, n -> rows.links(seq, n, ::SavedLink).executeAsList() }
        output.pages(counts.strainPhotos, 0L, SavedStrainPhoto::sequence) { seq, n ->
            rows.strainPhotos(seq, n, ::SavedStrainPhoto).executeAsList()
        }
        output.pages(counts.rooms, "", SavedLocation::id) { id, n -> rows.rooms(id, n, ::SavedLocation).executeAsList() }
        output.pages(counts.zones, "", SavedLocation::id) { id, n -> rows.zones(id, n, ::SavedLocation).executeAsList() }
        output.pages(counts.locationPhotos, 0L, SavedLocationPhoto::sequence) { seq, n ->
            rows.locationPhotos(seq, n, ::SavedLocationPhoto).executeAsList()
        }
        output.pages(counts.placements, 0L, SavedPlacement::sequence) { seq, n ->
            rows.placements(seq, n, ::SavedPlacement).executeAsList()
        }
        output.pages(counts.presets, "", SavedPreset::id) { key, n ->
            rows.presets(key, n, ::SavedPreset).executeAsList()
        }
        output.pages(counts.itemSettings, "", SavedItemSettings::item) { key, n ->
            rows.itemSettings(key, n, ::SavedItemSettings).executeAsList()
        }
        output.pages(counts.seedStocks, "", SavedSeedStock::strain) { key, n ->
            rows.seedStocks(key, n, ::SavedSeedStock).executeAsList()
        }
        output.pages(counts.origins, "", SavedOrigin::plant) { key, n ->
            rows.origins(key, n, ::SavedOrigin).executeAsList()
        }
        output.pages(counts.rules, "", SavedRule::stage) { key, n ->
            rows.rules(key, n, ::SavedRule).executeAsList()
        }
        output.pages(counts.assets, "", SavedAsset::id) { key, n ->
            rows.assets(key, n, ::SavedAsset).executeAsList()
        }
        output.pages(counts.channels, "", SavedChannel::id) { key, n ->
            rows.channels(key, n, ::SavedChannel).executeAsList()
        }
        output.pages(counts.readings, "", SavedReading::id) { key, n ->
            rows.readings(key, n, ::SavedReading).executeAsList()
        }
        output.pages(counts.windows, "", SavedWindow::asset) { key, n ->
            rows.windows(key, n, ::SavedWindow).executeAsList()
        }
        output.pages(counts.strainRules, 0L, SavedStrainRule::sequence) { key, n ->
            rows.strainRules(key, n, ::SavedStrainRule).executeAsList()
        }
        output.pages(counts.destinations, 0L, SavedDestination::sequence) { key, n ->
            rows.destinations(key, n, ::SavedDestination).executeAsList()
        }
        output.pages(counts.assetPlaces, "", SavedAssetPlace::asset) { key, n ->
            rows.assetPlaces(key, n, ::SavedAssetPlace).executeAsList()
        }
        output.pages(counts.acknowledgments, "", SavedAcknowledgment::reading) { key, n ->
            rows.acknowledgments(key, n, ::SavedAcknowledgment).executeAsList()
        }
        output.pages(counts.folders, "", Folder::id) { id, n -> rows.folders(id, n, ::Folder).executeAsList() }
        output.pages(counts.fileLocations, "", SavedFileLocation::documentId) { id, n ->
            rows.fileLocations(id, n, ::SavedFileLocation).executeAsList()
        }
        output.pages<String, String>(counts.archivedFiles, "", { it }) { id, n ->
            rows.archivedFiles(id, n).executeAsList()
        }
        output.pages(counts.fileVersions, "", SavedFileVersion::documentId) { id, n ->
            rows.fileVersions(id, n, ::SavedFileVersion).executeAsList()
        }
        output.pages(counts.fileInfo, "", SavedFileInfo::documentId) { id, n ->
            rows.fileInfo(id, n, ::SavedFileInfo).executeAsList().onEach { it.validate() }
        }
        output.pages(counts.allocations, 0L, SavedAllocation::sequence) { key, n ->
            rows.allocations(key, n, ::SavedAllocation).executeAsList()
        }
        output.pages(counts.relocations, 0L, SavedRelocation::sequence) { key, n ->
            rows.relocations(key, n, ::SavedRelocation).executeAsList()
        }
        output.pages(counts.stagePaths, "", SavedStagePath::id) { key, n ->
            rows.stagePaths(key, n, ::SavedStagePath).executeAsList()
        }
        output.pages(counts.fertilizerPeriods, 0L, SavedPeriod::sequence) { key, n ->
            rows.fertilizerPeriods(key, n, ::SavedPeriod).executeAsList()
        }
        output.pages(counts.stageFertilizers, 0L, SavedFertilizer::sequence) { key, n ->
            rows.stageFertilizers(key, n, ::SavedFertilizer).executeAsList()
        }
        output.pages(counts.stageSubstrates, 0L, SavedSubstrate::sequence) { key, n ->
            rows.stageSubstrates(key, n, ::SavedSubstrate).executeAsList()
        }
        output.pages(counts.repots, 0L, SavedRepot::sequence) { key, n ->
            rows.repots(key, n, ::SavedRepot).executeAsList()
        }
        output.pages(counts.substrateUses, "", SavedUse::movement) { key, n ->
            rows.substrateUses(key, n, ::SavedUse).executeAsList()
        }
        output.pages(counts.corrections, 0L, SavedCorrection::sequence) { key, n ->
            rows.corrections(key, n, ::SavedCorrection).executeAsList()
        }
        output.pages(counts.archivedStrains, "", { it }) { key, n ->
            rows.archivedStrains(key, n).executeAsList()
        }
        output.pages(counts.alertPolicies, "", SavedAlertPolicy::channel) { key, n ->
            rows.alertPolicies(key, n, ::SavedAlertPolicy).executeAsList()
        }
        checkCancelled()
        counts
    }

    private inline fun <reified T> BackupReader.rows(count: Long, insert: T.() -> Unit) {
        var left = count
        while (left > 0) {
            checkCancelled()
            val batch = page<List<T>>()
            archiveCheck(batch.size.toLong() == minOf(left, PAGE_SIZE))
            batch.forEach(insert)
            left -= batch.size
        }
    }

    private fun requireEmpty() {
        if (totals().count() != 0L) throw LocalFailure(409, "backupNotEmpty")
    }

    fun restore(input: BackupReader): BackupTotals {
        val manifest = input.page<Manifest>()
        Instant.parse(manifest.createdAt).toEpochMilliseconds().timestamp()
        archiveCheck(wateringModes.any { it.value == manifest.wateringMode })
        val expected = manifest.totals
        expected.count()
        val documents = mutableListOf<Document>()
        input.rows<Document>(expected.documents) {
            id.uuid()
            name.text(160)
            createdAt.timestamp()
            archiveCheck(path == null && byteCount in 1..MAX_MEDIA_BYTES.toLong())
            archiveCheck(title == null && description == null && version == 1L && metadataVersion == 0L)
            documents.add(this)
        }
        archiveCheck(documents.sumOf { it.byteCount } == expected.bytes)
        requireEmpty()
        if (media != null) {
            media.recover()
            // Reservations survive process termination and are recovered on the next local open.
            db.transaction {
                requireEmpty()
                documents.forEach { media.reserve(it.id) }
            }
        }
        try {
            db.transaction {
                requireEmpty()
                for (doc in documents) {
                    checkCancelled()
                    val data = input.read(doc.byteCount.toInt())
                    archiveCheck(data.size.toLong() == doc.byteCount && data.mediaType() == doc.mimeType)
                    if (media != null) {
                        media.writeReserved(data, doc)
                    } else {
                        // Only the metadata is needed for foreign keys and consistency checks.
                        with(doc) { records.insertDocument(id, name, mimeType, byteCount, createdAt) }
                    }
                }
                db.wateringQueries.saveMode(manifest.wateringMode)
                val catalog = restoreStages(input, expected)
                insertRecords(input, expected, catalog)
                insertWorkspace(input, expected, catalog)
                input.finish()
                archiveCheck(totals() == expected)
                if (!manifest.splitStock) {
                    archiveCheck(expected.allocations == 0L && expected.relocations == 0L)
                    rows.assignOldBalances()
                }
                archiveCheck(!rows.invalidRestoredTiles().executeAsOne())
                verify(expected)
                checkCancelled()
            }
        } catch (failure: Exception) {
            media?.recover()
            throw failure
        }
        return if (manifest.splitStock) expected else totals()
    }

    private fun restoreStages(input: BackupReader, counts: BackupTotals): StageCatalog {
        var previous = 0L
        var size = PlantSummary.stages.size
        input.rows<SavedCustomStage>(counts.customStages) {
            archiveCheck(position > previous && position < size)
            db.customStagesQueries.add(id, name, name.lowercase(), position)
            previous = position
            size++
        }
        return StageCatalog(db)
    }

    private fun insertWorkspace(input: BackupReader, counts: BackupTotals, catalog: StageCatalog) {
        val workspace = db.workspaceQueries
        input.rows<SavedPreset>(counts.presets) {
            workspace.insertPreset(id, kind, name, name.lowercase(), body)
        }
        input.rows<SavedItemSettings>(counts.itemSettings) {
            workspace.saveItem(item, kind, location, minimum)
            capacity?.let { db.repottingQueries.setCapacity(it, item) }
        }
        input.rows<SavedSeedStock>(counts.seedStocks) {
            workspace.linkStock(strain, item)
        }
        input.rows<SavedOrigin>(counts.origins) {
            workspace.originSave(plant, parent, movement, mother)
        }
        input.rows<SavedRule>(counts.rules) {
            archiveCheck(stage in catalog.keys && (next == null || next in catalog.keys))
            workspace.ruleSave(stage, days, next, reminder, icon, watering, maintenance, waterMl, flushDays)
        }
        input.rows<SavedAsset>(counts.assets) {
            workspace.insertAsset(id, site, plant, name, kind, enabled)
        }
        input.rows<SavedChannel>(counts.channels) {
            workspace.insertChannel(id, asset, name, kind, unit, low, high, enabled, favoriteRank)
            if (tileScope != null && tilePosition != null) db.placeChannelsQueries.setPosition(tileScope, id, tilePosition)
        }
        input.rows<SavedReading>(counts.readings) {
            db.backupQueries.restoreReading(id, channel, plant, measuredAt, receivedAt, value, source, quality, formerPlant)
        }
        input.rows<SavedWindow>(counts.windows) {
            workspace.setWindow(asset, start, end)
        }
        input.rows<SavedStrainRule>(counts.strainRules) {
            archiveCheck(stage in catalog.configurable)
            db.stagePlanQueries.insertOverride(strain, stage, days, reminder, flushDays)
        }
        input.rows<SavedDestination>(counts.destinations) {
            archiveCheck(stage in catalog.configurable)
            db.stagePlanQueries.insertDestination(site, stage, room, zone)
        }
        input.rows<SavedAssetPlace>(counts.assetPlaces) {
            workspace.assignPlace(asset, room, zone)
        }
        input.rows<SavedAcknowledgment>(counts.acknowledgments) {
            workspace.acknowledge(reading, at)
        }
        // The parent foreign key is deferred because archives are sorted by ID, not ancestry.
        input.rows<Folder>(counts.folders) {
            id.uuid()
            parentId?.uuid()
            createdAt.timestamp()
            archiveCheck(name.fileLabel(120) == name && version in 1 until Long.MAX_VALUE)
            db.foldersQueries.insertFolder(id, name, parentId, version, createdAt, name.lowercase())
        }
        input.rows<SavedFileLocation>(counts.fileLocations) {
            documentId.uuid()
            folderId.uuid()
            db.foldersQueries.placeFile(documentId, folderId)
        }
        input.rows<String>(counts.archivedFiles) {
            uuid()
            db.foldersQueries.archiveFiles(listOf(this))
        }
        input.rows<SavedFileVersion>(counts.fileVersions) {
            documentId.uuid()
            seriesId.uuid()
            archiveCheck(revision in 1..MAX_DOCUMENTS)
            db.fileVersionsQueries.recordVersion(documentId, seriesId, revision)
        }
        input.rows<SavedFileInfo>(counts.fileInfo) {
            validate()
            db.fileVersionsQueries.insertInfo(documentId, title, description, fileSearchKey(title, description), metadataVersion)
        }
        input.rows<SavedAllocation>(counts.allocations) {
            item.uuid()
            place.uuid()
            archiveCheck(units > 0)
            db.stockPlacesQueries.put(item, place, units)
        }
        input.rows<SavedRelocation>(counts.relocations) {
            item.uuid()
            source?.uuid()
            target?.uuid()
            at.timestamp()
            archiveCheck(units > 0 && source != target)
            db.stockPlacesQueries.relocate(item, source, target, units, at)
        }
        input.rows<SavedStagePath>(counts.stagePaths) {
            archiveCheck(source in catalog.configurable && target in catalog.keys)
            db.stagePathsQueries.insertPath(id, source, target, name, name.lowercase(), position, requiresHarvestWeight)
        }
        val periods = mutableMapOf<String, MutableSet<String>>()
        input.rows<SavedPeriod>(counts.fertilizerPeriods) {
            id.uuid()
            if (name.isNotEmpty()) name.text(80)
            archiveCheck(stage in catalog.configurable && canConfigureWatering(stage) && validPeriod(unit, start, end))
            val keys = periods.getOrPut(stage) { mutableSetOf() }
            archiveCheck(keys.add(id) && keys.size <= MAX_PERIODS)
            db.wateringQueries.addPeriod(id, stage, name, unit, start, end)
        }
        val byStage = mutableMapOf<String, MutableSet<String>>()
        input.rows<SavedFertilizer>(counts.stageFertilizers) {
            item.uuid()
            archiveCheck(stage in catalog.configurable && canConfigureWatering(stage))
            val items = byStage.getOrPut(stage) { mutableSetOf() }
            items.add(item)
            archiveCheck(period == null || period in periods[stage].orEmpty())
            archiveCheck(items.size <= MAX_STAGE_PRODUCTS && doseMilli in 1..1_000_000_000L)
            db.wateringQueries.add(stage, item, doseMilli, period)
        }
        val substrates = mutableMapOf<String, Int>()
        input.rows<SavedSubstrate>(counts.stageSubstrates) {
            item.uuid()
            archiveCheck(stage in catalog.configurable && canRepot(stage) && units > 0)
            val count = substrates.getOrElse(stage) { 0 } + 1
            archiveCheck(count <= MAX_SUBSTRATES)
            substrates[stage] = count
            db.repottingQueries.setSubstrate(stage, item, units)
        }
        var previous = 0L
        input.rows<SavedRepot>(counts.repots) {
            archiveCheck(sequence > previous)
            previous = sequence
            db.repottingQueries.addEvent(entry, plant, issue, capacity, place, disposition, receipt)
        }
        input.rows<SavedUse>(counts.substrateUses) {
            db.repottingQueries.useSubstrate(movement, entry)
        }
        var previousCorrection = 0L
        input.rows<SavedCorrection>(counts.corrections) {
            archiveCheck(sequence > previousCorrection)
            previousCorrection = sequence
            entry.uuid()
            note.text(2000)
            reason.text(500)
            correctedAt.timestamp()
            db.journalReviewQueries.correct(entry, note, reason, correctedAt)
        }
        input.rows<String>(counts.archivedStrains) {
            uuid()
            db.strainArchiveQueries.archive(this)
        }
        var previousChannel = ""
        input.rows<SavedAlertPolicy>(counts.alertPolicies) {
            // A duplicate must not silently overwrite an earlier policy in this archive.
            archiveCheck(channel > previousChannel)
            previousChannel = channel
            db.channelAlertsQueries.setPolicy(channel, enabled, severity, missingMinutes, startedAt)
        }
    }

    private fun insertRecords(input: BackupReader, counts: BackupTotals, catalog: StageCatalog) {
        input.rows<SavedSite>(counts.sites) {
            id.uuid()
            name.text()
            Instant.parse(createdAt).toEpochMilliseconds().timestamp()
            db.siteQueries.insertSite(id, name, name.lowercase(), createdAt)
            overviewLayout?.let {
                archiveCheck(validOverviewLayout(it))
                db.siteQueries.setOverviewLayout(it, id)
            }
        }
        input.rows<Strain>(counts.strains) {
            id.uuid()
            name.text()
            createdAt.timestamp()
            archiveCheck(version in 1 until Long.MAX_VALUE && traits.checked() == traits)
            records.insertStrain(id, name, name.lowercase(), createdAt)
            db.storeStrain(this, 1)
        }
        input.rows<SavedPlant>(counts.plants) {
            id.uuid()
            siteId.uuid()
            strainId.uuid()
            name?.text()
            createdAt.timestamp()
            records.insertPlant(id, siteId, strainId, name, createdAt)
        }
        input.rows<Stage>(counts.stages) {
            id.uuid()
            plantId.uuid()
            stage.text()
            archiveCheck(!stage.startsWith(LOCAL_STAGE_PREFIX) || stage in catalog.names)
            startedAt.timestamp()
            createdAt.timestamp()
            records.insertStage(id, plantId, stage, startedAt, createdAt)
            harvestWeightGrams?.let {
                archiveCheck(it.canonicalGrams() == it)
                records.setHarvestWeight(it, id)
            }
            actionName?.let {
                it.text()
                db.stagePathsQueries.labelEntry(it, id)
            }
        }
        val debits = mutableMapOf<String, Pair<LocalSupply, String>>()
        input.rows<JournalEntry>(counts.entries) {
            id.uuid()
            plantId.uuid()
            if (action == null) note.text(2000)
            else archiveCheck(documentId == null && action.valid() && validComment(note))
            documentId?.uuid()
            archiveCheck(photoPath == null)
            occurredAt.timestamp()
            createdAt.timestamp()
            records.insertEntry(id, plantId, note, documentId, occurredAt, createdAt, action, care)
            if (care != null) {
                archiveCheck(action == null && id == care.requestId && care.validated(restoring = true) == care)
                care.lines.forEachIndexed { index, line ->
                    archiveCheck(debits.put(care.movementId(index), line to care.detail) == null)
                }
            }
        }
        input.rows<SavedReminder>(counts.reminders) {
            id.uuid()
            plantId.uuid()
            label.text()
            dueAt.timestamp()
            createdAt.timestamp()
            records.insertReminder(id, plantId, label, dueAt, createdAt)
            completedAt?.let {
                it.timestamp()
                records.completeReminder(it, id)
            }
        }
        val precisions = mutableMapOf<String, Int>()
        input.rows<StockItem>(counts.items) {
            if (debits.isNotEmpty()) precisions[id] = decimals.toInt()
            id.uuid()
            name.text()
            unit.text(24)
            archiveCheck(decimals in 0..6 && balance >= 0)
            createdAt.timestamp()
            records.insertItem(id, name, unit, decimals, createdAt)
            records.setBalance(balance, id)
        }
        input.rows<Movement>(counts.movements) {
            id.uuid()
            itemId.uuid()
            archiveCheck(delta != 0L)
            createdAt.timestamp()
            debits.remove(id)?.let { (line, detail) ->
                archiveCheck(itemId == line.itemId && delta == -line.units(detail, precisions.getValue(itemId)))
            }
            records.insertMovement(id, itemId, delta, createdAt)
        }
        archiveCheck(debits.isEmpty())
        input.rows<SavedNote>(counts.notes) {
            id.uuid()
            siteId.uuid()
            title.text(160)
            body.text(2000)
            occurredAt.timestamp()
            // Restored notes have no active pairing or retry receipt on this installation.
            db.sharingQueries.insertNote(id, siteId, "local", id, title, body, occurredAt)
        }
        input.rows<SavedLink>(counts.links) {
            plantId.uuid()
            documentId.uuid()
            eventId?.uuid()
            records.linkPlantFile(plantId, documentId, eventId)
        }
        input.rows<SavedStrainPhoto>(counts.strainPhotos) {
            strainId.uuid()
            documentId.uuid()
            records.linkStrainPhoto(strainId, documentId)
        }
        input.rows<SavedLocation>(counts.rooms) {
            id.uuid()
            parent.uuid()
            name.text()
            locations.insertRoom(id, parent, name, name.lowercase())
        }
        input.rows<SavedLocation>(counts.zones) {
            id.uuid()
            parent.uuid()
            name.text()
            locations.insertZone(id, parent, name, name.lowercase())
        }
        input.rows<SavedLocationPhoto>(counts.locationPhotos) {
            val owners = listOfNotNull(siteId, roomId, zoneId)
            archiveCheck(owners.size == 1)
            owners.single().uuid()
            documentId.uuid()
            records.linkLocationPhoto(siteId, roomId, zoneId, documentId)
        }
        input.rows<SavedPlacement>(counts.placements) {
            plant.uuid()
            room?.uuid()
            zone?.uuid()
            changedAt.timestamp()
            locations.place(plant, room, zone, changedAt)
        }
    }
}
