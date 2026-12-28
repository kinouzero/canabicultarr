package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import io.ktor.http.Url
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class StrainTraits(
    val classification: String? = null,
    val seedType: String? = null,
    val isTriploid: Boolean = false,
    val isF1: Boolean = false,
    val thc: String? = null,
    val cbd: String? = null,
    val theoreticalYield: String? = null,
    val lineage: String? = null,
    val aroma: String? = null,
    val reportedEffects: String? = null,
    val notes: String? = null,
    val sourceUrl: String? = null,
) {
    internal fun checked(): StrainTraits {
        fun String?.field(limit: Int = 2000): String? {
            if (isNullOrBlank()) return null
            return validName(limit) ?: invalid("invalidStrain")
        }
        val link = sourceUrl.field()
        if (link != null) {
            if (!webLink.matches(link)) invalid("invalidStrain")
            val url = try { Url(link) } catch (_: IllegalArgumentException) { invalid("invalidStrain") }
            if (url.host.isBlank() || url.user != null || url.password != null) invalid("invalidStrain")
        }
        val yield = theoreticalYield.field(11)?.replace(',', '.')
        val genetics = classification.field(12)
        val seed = seedType.field(12)
        if (yield != null && !decimal.matches(yield) || genetics != null && genetics !in classifications ||
            seed != null && seed !in seedTypes
        ) invalid("invalidStrain")
        return copy(
            classification = genetics, seedType = seed, thc = thc.field(120), cbd = cbd.field(120),
            theoreticalYield = yield, lineage = lineage.field(), aroma = aroma.field(),
            reportedEffects = reportedEffects.field(), notes = notes.field(), sourceUrl = link,
        )
    }
}

@Serializable
data class StrainTraitChanges(
    val classification: String? = null,
    val seedType: String? = null,
    val isTriploid: Boolean? = null,
    val isF1: Boolean? = null,
    val thc: String? = null,
    val cbd: String? = null,
    val theoreticalYield: String? = null,
    val lineage: String? = null,
    val aroma: String? = null,
    val reportedEffects: String? = null,
    val sourceUrl: String? = null,
) {
    internal fun isEmpty() = classification == null && seedType == null && isTriploid == null && isF1 == null &&
        listOf(thc, cbd, theoreticalYield, lineage, aroma, reportedEffects, sourceUrl).all { it.isNullOrBlank() }

    internal fun applyTo(current: StrainTraits): StrainTraits {
        // Only the two pickers offer an explicit clear. Blank text leaves each strain's value intact.
        fun String?.orKeep(old: String?) = if (isNullOrBlank()) old else this
        return current.copy(
            classification = classification ?: current.classification,
            seedType = seedType ?: current.seedType,
            isTriploid = isTriploid ?: current.isTriploid,
            isF1 = isF1 ?: current.isF1,
            thc = thc.orKeep(current.thc),
            cbd = cbd.orKeep(current.cbd),
            theoreticalYield = theoreticalYield.orKeep(current.theoreticalYield),
            lineage = lineage.orKeep(current.lineage),
            aroma = aroma.orKeep(current.aroma),
            reportedEffects = reportedEffects.orKeep(current.reportedEffects),
            sourceUrl = sourceUrl.orKeep(current.sourceUrl),
        ).checked()
    }
}

private val decimal = Regex("""[0-9]{1,8}(?:\.[0-9]{1,2})?""")
private val webLink = Regex("""https?://[^/\s?#\\]+[^\s\\]*""", RegexOption.IGNORE_CASE)
private val classifications = setOf("indica", "sativa", "hybrid")
private val seedTypes = setOf("feminized", "regular", "auto")

internal fun decodeTraits(text: String): StrainTraits = Json.decodeFromString(text)

internal fun localStrain(id: String, name: String, created: Long, version: Long, traits: String) =
    Strain(id, name, created, version, decodeTraits(traits))

internal fun ProfileDatabase.localStrainById(id: String) =
    recordsQueries.strainById(id, ::localStrain).executeAsOneOrNull() ?: missing()

internal fun ProfileDatabase.storeStrain(strain: Strain, expected: Long) {
    // All 64 rows in an archive page must fit inside the backup reader's 1 MiB limit.
    if (Json.encodeToString(strain).encodeToByteArray().size > 16_000) invalid("invalidStrain")
    val rows = recordsQueries.setStrain(strain.name, strain.name.lowercase(), strain.version,
        Json.encodeToString(strain.traits), strain.id, expected)
    if (rows.value != 1L) throw LocalFailure(409, "strainConflict")
}

internal fun ProfileDatabase.saveStrain(request: RecordRequest.SaveStrain, now: Long): RecordResult {
    val name = request.name.validName() ?: invalid("invalidStrain")
    val traits = request.traits.checked()
    val key = name.lowercase()
    val current = request.id?.let { localStrainById(it) }
    if (request.version != (current?.version ?: 0L) || request.version >= Long.MAX_VALUE - 1) {
        throw LocalFailure(409, "strainConflict")
    }
    val existing = recordsQueries.strainByKey(key).executeAsOneOrNull()
    if (existing != null && existing.id != request.id) throw LocalFailure(409, "duplicateStrain")
    val id = current?.id ?: Uuid.random().toString().also { recordsQueries.insertStrain(it, name, key, now) }
    val saved = Strain(id, name, current?.createdAt ?: now, request.version + 1, traits)
    storeStrain(saved, current?.version ?: 1L)
    return RecordResult(if (current == null) 201 else 200, listOf(saved))
}

internal fun ProfileDatabase.batchStrains(
    request: RecordRequest.BatchStrains, checkCancelled: () -> Unit,
): RecordResult = with(request) {
    if (versions.size !in 1..RECORD_PAGE_SIZE.toInt() || changes.isEmpty()) invalid("invalidStrainBatch")
    val rows = recordsQueries.selectedStrains(versions.keys, ::localStrain).executeAsList()
    if (rows.size != versions.size || rows.any { it.version != versions[it.id] || it.version >= Long.MAX_VALUE - 1 }) {
        throw LocalFailure(409, "strainBatchConflict")
    }
    for (row in rows) {
        checkCancelled()
        val updated = changes.applyTo(row.traits)
        if (updated != row.traits) storeStrain(row.copy(traits = updated, version = row.version + 1), row.version)
    }
    RecordResult(200)
}
