package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import kotlin.uuid.Uuid

internal typealias Panel = WorkspacePanel
internal typealias Row = WorkspaceRow
internal typealias Field = WorkspaceField
internal typealias Option = WorkspaceOption

internal fun link(label: String, screen: String, id: String = "") = Row(label, screen = screen, id = id)
internal fun choice(key: String, label: String, options: List<Option>, selected: String? = null, required: Boolean = false) =
    Field(key, label, "choice", selected.orEmpty(), options, required)
internal fun labels(vararg keys: String) = keys.map { Option(it, it) }
internal fun idForRecord() = Uuid.random().toString()

internal class WorkspaceController(
    val db: ProfileDatabase, val request: Workspace, val now: Long, val plants: PlantBrowser,
    val store: RecordStore, val checkCancelled: () -> Unit, val deviceSchedules: Boolean = false,
) {
    val id = request.id
    val term = request.search.trim().lowercase()
    val offset = (request.page - 1L) * RECORD_PAGE_SIZE
    val limit = RECORD_PAGE_SIZE + 1
    val records = db.recordsQueries
    val catalog by lazy { StageCatalog(db, now) }
    val q = db.workspaceQueries
    private var hasNext = false
    private var saved = false

    fun validateRequest(exporting: Boolean = false) {
        if (request.exportFormat.isNotEmpty() || request.reportAsOf.isNotEmpty() || request.reportLocale.isNotEmpty()) invalid()
        val maxFields = if (request.screen in equipmentSelectionScreens)
            EQUIPMENT_LIMIT + RECORD_PAGE_SIZE.toInt() + 1 else 24
        val maxIdLength = if (request.screen == "changePot") POT_CHANGE_ID_LENGTH else 120
        if (request.page < 1 || request.search.length > 240 || '\u0000' in term || id.length > maxIdLength ||
            request.values.size > maxFields || (!request.save && request.values.isNotEmpty())
        ) invalid()
        if (request.plantIds.isNotEmpty() && request.screen !in batchCareKinds) invalid()
        val allowsDates = request.screen == "dailyActivity" || (exporting && request.screen == "overview")
        if (!allowsDates && (request.firstDay.isNotEmpty() || request.dayStarts.isNotEmpty())) invalid()
    }

    fun execute(stockSnapshot: StockSnapshot? = null): RecordResult {
        validateRequest()
        val panel = when (request.screen) {
            in batchCareKinds -> batchCare()
            "home" -> Panel("workspace", rows = listOf(
                link("inventory", "stock"), link("lowStock", "stockLow"), link("storagePlaces", "places"), link("stockReport", "stockPeriods"),
                link("stockStrains", "stockStrains"), link("templates", "templates"), link("stageSettings", "rules"),
                link("strainDurations", "strainDurations"), link("strainArchive", "strainArchive"),
                link("eventTypes", "eventTypes"), link("careTypes", "careTypes"), link("measureTypes", "measureTypes"),
            ))
            "site" -> Panel("workspace", siteName(), listOfNotNull(
                link("siteOverview", "overview", id), link("locations", "locations", id),
                link("stageMoves", "stageMoves", id),
                link("devices", "devices", id),
                if (deviceSchedules) link("equipmentSchedule", "schedules", id) else null,
                if (deviceSchedules) link("guestPermissions", "sharedDevices", id) else null,
                link("measurements", "measurements", id), link("favoriteChannels", "favoriteChannels", id),
                link("comparisons", "comparisons", id),
                link("staleMeasurements", "staleMeasurements", id),
                link("readingSuggestions", "readingSuggestions", id),
                link("localAlerts", "siteNotifications", id),
                link("serverData", "localRetention", id),
                link("alerts", "alerts", id), link("siteJournal", "journalPeriods", id),
            ))
            "plant" -> {
                val plant = plants.get(id)
                Panel("workspace", plant.title(), buildList {
                    add(link("plantStage", "lifecycle", id))
                    records.latestHarvestWeight(id).executeAsOneOrNull()?.let { add(Row("harvestWeightGrams", detail = it)) }
                    addAll(repotRows(plant))
                    add(link("strainDurations", "strainPlan", plant.strainId))
                    add(link("plantSettings", "plantSettings", id))
                    if (plant.stage == "growth") add(link("newCutting", "cutting", id))
                    add(link("plantFamily", "family", id))
                    add(link("useTemplate", "useTemplate", id))
                    add(link("plantHistory", "plantHistoryPeriods", id))
                    add(link("readingSuggestions", "plantSuggestions", id))
                    add(link("measurements", "plantMeasurements", id))
                    add(link("devices", "plantDevices", id))
                    add(plantRemovalLink(plant))
                })
            }
            "removeLocalPlant" -> removeLocalPlant()
            "eventTypes", "eventType", "newEventType" -> presets("eventTypes", "eventType", "newEventType", "newType")
            "careTypes", "careType", "newCareType" -> presets("careTypes", "careType", "newCareType", "newType")
            "mergeCareType", "retireCareType" -> retireCareType()
            "deleteEventType" -> deletePreset("eventTypes")
            "deleteTemplate" -> deletePreset("templates")
            "measureTypes", "measureType", "newMeasureType", "deleteMeasureType" -> measurementTypes()
            "strainArchive", "archivedStrains", "archiveStrain", "restoreStrain" -> strainArchive()
            "locationCovers", "locationCover" -> locationCover()
            "overview", "overviewLayout" -> overview()
            "activeStrains", "strainPlants" -> strainReport()
            "stageReport", "stagePlants" -> stageReport()
            "stageDeadlines" -> stageDeadlines()
            "locationReport", "locationPlants", "locationDue" -> locationReport()
            "harvestPeriods", "harvestDates", "harvestReport", "harvestPlants" -> harvestReport()
            "sitePeriods", "siteDates", "siteActivity", "activityDay" -> siteReport()
            "dailyActivity" -> dailyActivity()
            "schedules", "window" -> if (deviceSchedules) equipmentSchedule() else missing()
            "locations", "room", "roomPlants", "zone", "newRoom", "newZone", "editRoom", "editZone", "sitePlants" -> locations()
            "entryReview", "entryRevisions", "entryCorrect", "entryLibrary", "entryAttach" -> reviewEntry()
            "journal", "plantHistory", "journalPeriods", "plantHistoryPeriods" -> history()
            "templates", "template", "newTemplate", "useTemplate", "templatePreviews" -> templates()
            "stockMovements" -> stockMovements(stockSnapshot?.item ?: records.item(id, ::StockItem).executeAsOneOrNull() ?: missing())
            "stockCount", "stockIdentity", "stockLow",
            "stockPlaces", "stockMove", "stockAt", "stockTransfers",
            "stock", "stockPeriods", "stockDates", "stockReport", "stockWithdrawals", "item", "stockStrains", "seedLink", "places", "place", "newPlace" -> inventory()
            "strainDurations", "strainPlan", "strainRule" -> strainPlan()
            "stageMoves", "moveTargets", "moveTarget" -> stageMoves()
            "stagePaths", "newStagePath", "stagePath", "deleteStagePath", "applyStagePath" -> stagePaths()
            "repot", "returnPot" -> repot()
            "plantPots", "changePot" -> plantPots()
            "potCapacity" -> potCapacity()
            "stageSubstrates", "stageSubstrate" -> stageSubstrates()
            "wateringSettings" -> wateringSettings()
            "rule", "newStage", "deleteStage" -> stageEditor()
            "newFertilizerPeriod", "fertilizerPeriod", "wateringProducts", "newWateringProduct", "findWateringProduct", "wateringProduct" -> wateringProducts()
            "rules", "lifecycle", "cutting", "family", "plantSettings" -> lifecycle()
            "readingSuggestions", "plantSuggestions" -> readingSuggestions()
            in equipmentSelectionScreens -> assignEquipment()
            "localRetention", "purgeLocalReadings" -> localRetention()
            "siteNotifications" -> siteNotifications()
            "sharedDevices", "sharedDeviceAccess" -> if (deviceSchedules) sharedDeviceAccess() else missing()
            "devices", "plantDevices", "device", "editDevice", "newDevice", "channelTypes", "channel", "newChannel", "readings", "reading",
            "readingPeriods", "readingDates", "readingReport",
            "assetTargets", "assetTarget", "acknowledge", "measurements", "favoriteChannels", "plantMeasurements",
            "siteChannels", "roomChannels", "zoneChannels",
            "channelLayout", "editChannelTile", "resetChannelLayout",
            "channelAlertPolicy", "alerts", "alertEpisodes", "alertEpisode", "comparisons", "compare", "staleMeasurements" -> monitoring()
            else -> invalid()
        }
        return result(panel, stockSnapshot)
    }

    internal fun result(panel: Panel, stockSnapshot: StockSnapshot? = null): RecordResult {
        checkCancelled()
        if (request.save != saved) invalid()
        return RecordResult(200, hasNext = hasNext, stockSnapshot = stockSnapshot, panel = if (saved) null else panel.copy(
            stageNames = catalog.names, stageIcons = catalog.icons,
        ))
    }

    fun siteName(site: String = id) = q.siteName(site).executeAsOneOrNull() ?: missing()

    fun paged(title: String, subject: String, rows: List<Row>, links: List<Row> = emptyList(), search: Boolean = true): Panel {
        return Panel(title, subject, links + visiblePage(rows), searchable = search,
            canExport = rows.isNotEmpty() && exportAvailable())
    }

    fun <T> visiblePage(items: List<T>): List<T> {
        hasNext = items.size > RECORD_PAGE_SIZE
        return items.take(RECORD_PAGE_SIZE.toInt())
    }

    fun form(
        title: String, fields: List<Field>, subject: String = "", rows: List<Row> = emptyList(),
        action: String = "save", submit: (Map<String, String>) -> Unit,
    ): Panel {
        if (request.save) {
            if (request.values.keys != fields.map { it.key }.toSet()) invalid()
            val values = fields.associate { field ->
                val value = request.values.getValue(field.key).trim()
                if (field.required && value.isBlank()) invalid("invalidWorkspace")
                if (field.kind == "choice" && value.isNotEmpty() && field.options.none { it.value == value }) invalid()
                if (field.kind == "toggle" && value != "true" && value != "false") invalid()
                field.key to value
            }
            submit(values)
            saved = true
        }
        return Panel(title, subject, rows, fields, action)
    }
}

internal fun Plant.title() = (name ?: strain) + " #" + id.take(8)
