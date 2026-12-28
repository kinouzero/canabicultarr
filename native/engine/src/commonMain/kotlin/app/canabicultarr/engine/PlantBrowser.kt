package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.db.Selected
import app.canabicultarr.engine.RecordRequest.*
import app.cash.sqldelight.db.QueryResult
import kotlin.uuid.Uuid

private const val GALLERY_LOCATIONS = 5
private const val GALLERY_PLANTS = 10

// The caller wraps each command in one transaction, including all plants in a batch.
internal class PlantBrowser(private val db: ProfileDatabase, private val checkCancelled: () -> Unit) {
    private val queries = db.dashboardQueries
    private val records = db.recordsQueries

    private fun plant(
        id: String, site: String, strainId: String, strain: String, name: String?, createdAt: Long, stage: String,
        room: String?, zone: String?, start: Long, reminder: String?, dueAt: Long?,
        reminderStage: String?, traits: String?,
    ) = Plant(id, site, strainId, strain, name, createdAt, stage, room, zone, start, reminder, dueAt,
        decodeTraits(checkNotNull(traits)), reminderStage)

    fun get(id: String) = queries.getPlant(id, ::plant).executeAsOneOrNull() ?: missing()

    fun detail(id: String, now: Long) = RecordResult(200, withSuggestions(listOf(get(id)), now))

    private fun withSuggestions(plants: List<Plant>, now: Long): List<Plant> {
        if (plants.isEmpty()) return plants
        val readings = db.suggestionsQueries.plantHighlights(now - READING_FRESHNESS_MS, now, plants.map { it.id })
            .executeAsList()
        val types = db.customMeasurements(readings.map { it.kind })
        val highlights = readings.associate { it.plant_id to it.suggestion(types[it.kind]) }
        return plants.map { plant ->
            highlights[plant.id]?.let { plant.copy(readingSuggestion = it) } ?: plant
        }
    }

    fun list(request: Plants, now: Long): RecordResult = with(request) {
        if (page < 1) invalid("locations.validation.pageInvalid")
        if (filter !in filters || sort !in sorts || search.length > 240 || '\u0000' in search) invalid()
        if (gallery && (!groupByLocation || location != null)) invalid("invalidLocation")
        if (location != null) {
            if (location.room == null && location.zone != null) invalid("invalidLocation")
            for (name in listOfNotNull(location.room, location.zone)) {
                if (name.validName(120) != name) invalid("invalidLocation")
            }
        }
        if (strainId != null && (strainId.isBlank() || strainId.length > 120 || '\u0000' in strainId)) invalid()
        val totals = queries.counts(now, siteId, strainId.orEmpty(), ::PlantCounts).executeAsOne()
        checkCancelled()
        val query = queries.browse(
            siteId, strainId.orEmpty(), filter, now, if (location == null) 0L else 1L,
            location?.room.orEmpty(), location?.zone.orEmpty(), search.trim().removePrefix("#"),
            if (groupByLocation) 1L else 0L, sort,
            if (gallery) -1L else RECORD_PAGE_SIZE + 1,
            if (gallery) 0L else (page - 1L) * RECORD_PAGE_SIZE,
        )
        val preview = PlantPageKeys(if (gallery) (page - 1L) * GALLERY_LOCATIONS else null)
        query.execute { cursor ->
            while (cursor.next().value) {
                checkCancelled()
                val row = query.mapper(cursor)
                if (!preview.include(row.id, row.room, row.zone)) break
            }
            QueryResult.Value(Unit)
        }
        // Only fetch traits, reminders and readings for the cards we actually display.
        val visible = if (preview.ids.isEmpty()) emptyList() else {
            val byId = queries.created(preview.ids, ::plant).executeAsList().associateBy { it.id }
            preview.ids.map { id ->
                val row = byId.getValue(id)
                if (gallery) row.copy(locationTotal = preview.totals.getValue(PlantLocation(row.room, row.zone))) else row
            }
        }
        RecordResult(200, withSuggestions(visible, now), hasNext = preview.hasNext, plantCounts = totals)
    }

    private fun String?.optional() = this?.takeUnless { it.isBlank() }?.label()
    private fun id() = Uuid.random().toString()

    private fun location(siteId: String, room: String?, zone: String?): Pair<String?, String?> {
        val roomName = room.optional()
        val zoneName = zone.optional()
        if (roomName == null && zoneName != null) invalid("invalidLocation")
        val roomId = roomName?.let {
            val key = it.lowercase()
            queries.findRoom(siteId, key).executeAsOneOrNull() ?: id().also { newId ->
                queries.insertRoom(newId, siteId, it, key)
            }
        }
        val zoneId = zoneName?.let {
            val key = it.lowercase()
            queries.findZone(checkNotNull(roomId), key).executeAsOneOrNull() ?: id().also { newId ->
                queries.insertZone(newId, roomId, it, key)
            }
        }
        return roomId to zoneId
    }

    fun create(request: CreatePlant, now: Long): RecordResult = with(request) {
        if (quantity !in 1..50) invalid("invalidBatch")
        if (!db.siteQueries.siteExists(siteId).executeAsOne()) missing()
        val base = name.optional()
        val title = strain.label()
        val key = title.lowercase()
        val existing = records.strainByKey(key).executeAsOneOrNull()?.id
        if (existing != null && db.strainArchiveQueries.isArchived(existing).executeAsOne()) invalid("strainArchived")
        val (roomId, zoneId) = location(siteId, room, zone)
        val strainId = existing ?: id().also { records.insertStrain(it, title, key, now) }
        val plants = List(quantity) { index ->
            checkCancelled()
            val plant = id()
            val label = if (quantity > 1 && base != null) "$base ${index + 1}".label() else base
            records.insertPlant(plant, siteId, strainId, label, now)
            records.insertStage(id(), plant, "planned", now, now)
            if (roomId != null) queries.place(plant, roomId, zoneId, now)
            plant
        }
        RecordResult(201, queries.created(plants, ::plant).executeAsList())
    }

    fun move(request: BatchPlants, rows: List<Selected>, now: Long) = with(request) {
        val (roomId, zoneId) = location(siteId, room, zone)
        for (row in rows) {
            checkCancelled()
            if (!row.room.equals(room.optional(), true) || !row.zone.equals(zone.optional(), true)) {
                queries.place(row.id, roomId, zoneId, now)
            }
        }
    }

    fun update(request: UpdatePlant, now: Long): RecordResult = with(request) {
        val plant = get(plantId)
        val title = name.optional()
        if (plant.name != title) queries.renamePlant(title, plantId)
        if (!plant.room.equals(room.optional(), true) || !plant.zone.equals(zone.optional(), true)) {
            val (roomId, zoneId) = location(plant.siteId, room, zone)
            queries.place(plantId, roomId, zoneId, now)
        }
        detail(plantId, now)
    }

    private companion object {
        val filters = setOf("all", "shared", "active", "planned", "maturation", "archived", "due")
        val sorts = setOf("name", "recent", "due")
    }
}

// Android 8 ships SQLite without window functions. Stream ordered keys and retain at most 50 IDs.
private class PlantPageKeys(private val skipLocations: Long?) {
    val ids = mutableListOf<String>()
    val totals = mutableMapOf<PlantLocation, Long>()
    var hasNext = false
        private set
    private var previous: PlantLocation? = null
    private var locationIndex = -1L

    fun include(id: String, room: String?, zone: String?): Boolean {
        if (skipLocations == null) {
            hasNext = ids.size >= RECORD_PAGE_SIZE
            if (!hasNext) ids.add(id)
            return !hasNext
        }
        val key = PlantLocation(room, zone)
        if (key != previous) {
            previous = key
            locationIndex++
        }
        if (locationIndex < skipLocations) return true
        if (locationIndex >= skipLocations + GALLERY_LOCATIONS) {
            hasNext = true
            return false
        }
        val count = totals.getOrElse(key) { 0L }
        if (count < GALLERY_PLANTS) ids.add(id)
        totals[key] = count + 1
        return true
    }
}
