package app.canabicultarr.engine

import io.ktor.client.request.accept
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable

private val cycleScreens = setOf(
    "serverStagePeriods", "serverPeriodProducts", "serverPeriodPicker", "serverNewPeriod",
    "serverEditPeriod", "serverRemovePeriod", "serverPeriodDose", "serverRemoveDose",
    "serverStageSummary", "serverStageOptions", "serverStagePlaces", "serverStageDestination",
    "serverTransitionTargets", "serverEditTransition", "serverRemoveTransition", "serverInsertStage", "serverRemoveStage",
)
private val themeEditors = setOf(
    "serverThemePreset", "serverThemeLight", "serverThemeLightActions", "serverThemeDark", "serverThemeDarkActions",
)
private val themeColors = listOf(
    "canvas", "surface", "subtle", "border", "text", "muted", "accent", "accentText", "focus",
    "success", "warning", "danger", "info",
)
private val themeActions = listOf(
    "overlay", "actionWater", "actionPlant", "actionHarvest", "actionMaintenance", "actionEdit",
    "actionMedia", "actionLink", "shadow", "photoOverlay", "photoText",
)
private val hexColor = Regex("#[a-fA-F0-9]{6}")

// Only these routes can leave the connected navigation stack. Local record commands never cross it.
private val serverScreens = themeEditors + deviceScreens + cycleScreens + setOf(
    "serverPlantReminders", "serverReminders", "serverReminder", "serverAddReminder", "serverEditReminder",
    "serverCompleteReminder", "serverRemoveReminder",
    "serverBackups", "serverInstanceStatus", "serverRetention", "serverPreviewRetention", "serverMqttSettings", "serverCheckConnection", "serverCollectionSettings",
    "serverThemes", "serverDeleteLocation",
    "serverHome", "serverAccount", "serverSecurity", "serverEditAccount", "serverDisplayPreferences", "serverRights", "serverDevices", "serverRemoveDevice",
    "serverPasskeys", "serverProfileUsers",
    "serverPreferences", "serverDeliveries", "serverNotifications", "serverAlerts", "serverRules",
    "serverHardware", "serverChannels", "serverReadings", "serverMonitoring", "serverAutomation",
    "serverUsers", "serverProfiles", "serverSettings", "serverConnections", "serverConnection",
    "serverSources", "serverStorage", "serverTemplates", "serverMeasurementTypes", "serverCareTypes",
    "serverEventTypes", "serverEditCare", "serverAddCare", "serverEditTemplate", "serverAddTemplate",
    "serverEditStorage", "serverAddStorage", "serverCatalogs", "serverUser", "serverProfile",
    "serverInstance", "serverLifecycle", "serverData", "serverInbox", "serverAlert", "serverRule",
    "serverDevice", "serverChannel", "serverSchedule", "serverSource", "serverAcknowledge",
    "serverDashboard", "serverDashboardGroup", "serverDashboardPlants",
    "serverPlanningUpcoming", "serverPlanningDay", "serverPlanningWeek",
    "serverPlanningMonth", "serverOverviewWeek", "serverOverviewMonth",
    "serverJournal", "serverJournalFilters", "serverJournalEvent",
    "serverChooseDevicePlace", "serverAddDevice", "serverEditDevice",
    "serverChooseControl", "serverPowerSettings", "serverPumpSettings",
    "serverDisconnectControl", "serverInventory", "serverItem",
    "serverAddItem", "serverEditItem", "serverStockMovement",
    "serverItems", "serverLowStock", "serverChooseStockLocation",
    "serverInventoryAnalysis", "serverStockBalances", "serverStockMovements",
    "serverReceiveStock", "serverIssueStock", "serverTransferStock",
    "serverCountStock",
    "serverPlantPots", "serverChangePot",
    "serverAbout", "serverTemplatePicker", "serverPlantActions", "serverRecordStage", "serverPlantHistory",
    "serverCorrectEvent", "serverEventFiles", "serverAttachEventFile",
    "serverWeighPlant", "serverWaterPlant", "serverFertilizePlant",
    "serverChooseBatchAction", "serverActionBatch", "serverWaterBatch",
    "serverCuttings", "serverTakeCuttings", "serverMarkMother",
    "serverEndMother", "serverDeletePlant",
    "serverPlantDevices", "serverChoosePlantDevice", "serverAttachPlantDevice", "serverDetachPlantDevice",
    "serverDevicePlants", "serverLocationDevices", "serverDeviceLocations", "serverChooseDeviceLocation",
    "serverAttachLocation", "serverDetachLocation", "serverPlantChannels", "serverChoosePlantChannel",
    "serverEditPlantChannel", "serverHidePlantChannels", "serverResetPlantChannels",
    "serverLocationChannels", "serverChooseLocationChannel", "serverEditLocationChannel",
    "serverHideLocationChannels", "serverResetLocationChannels",
    "serverCleanCare", "serverRemoveCare",
    "serverStage", "serverMarkRead", "serverDue", "serverSnooze", "serverAddMeasurement",
    "serverEditMeasurement", "serverAddEvent", "serverEditEvent", "serverDiagnostics",
    "serverEditThreshold", "serverEditMissing", "serverChooseRuleChannel", "serverNewRule",
    "serverAddThreshold", "serverAddMissing", "serverTrendDay", "serverTrendWeek", "serverTrendMonth",
    "serverFavorites", "serverPinChannel", "serverUnpinChannel", "serverCompareChannels",
    "serverCompareDay", "serverCompareWeek", "serverCompareMonth",
    "serverPreviousDay", "serverPreviousWeek", "serverPreviousMonth",
    "serverPlants", "serverChooseStrain",
    "serverChoosePlace", "serverPlantBatch", "serverMovePlace", "serverMoveBatch", "serverCareBatch",
    "serverPlantList", "serverPlant", "serverEditPlant", "serverPlantDurations", "serverPlantDuration",
    "serverPlantStrains", "serverChangeStrain", "serverPlantPlaces", "serverMovePlant", "serverMaintainPlant",
    "serverStrains", "serverStrainBatch", "serverStrain", "serverAddStrain", "serverEditStrain", "serverStrainDurations",
    "serverStrainDuration", "serverArchiveStrain", "serverRestoreStrain",
    "serverSeedStocks", "serverLinkSeedStock", "serverUnlinkSeedStock",
    "serverStrainPhotos", "serverStrainImages", "serverLinkStrainImage", "serverUploadImage",
    "serverChooseCover", "serverSetCover",
    "serverPlantPhotos", "serverLocationPhotos", "serverRecordImages", "serverLinkRecordImage",
    "serverFiles", "serverArchivedFiles", "serverFolders", "serverFile", "serverFileDestinations",
    "serverRenameFolder", "serverFolderPicker", "serverMoveFolder", "serverDeleteFolder",
    "serverAddFolder", "serverEditFile", "serverMoveFile", "serverArchiveFile", "serverRestoreFile",
    "serverLocations", "serverLocation", "serverRooms", "serverZones", "serverAddSite", "serverEditSite",
    "serverAddRoom", "serverEditRoom", "serverAddZone", "serverEditZone",
)

private val localCaptions = setOf(
    "exportHint",
    "enabled", "disabled", "minimum", "maximum", "latestReading", "waitingForValue", "outlet",
    "watering", "maintenance", "planned", "sowing", "germination", "cutting", "growth", "flowering",
    "hanging_drying", "rack_drying", "curing", "maturation", "archived", "sensor", "humidifier",
    "dehumidifier", "light", "fan", "pump", "otherDevice", "devicePlace", "measurementKind",
    "aboveThreshold", "belowThreshold",
    "currentStage", "stageSince", "stageDue", "plantMother", "plantLocation",
    "strain", "classification", "seedType", "trait_sativa", "trait_indica",
    "trait_hybrid", "trait_triploid", "trait_f1", "trait_feminized", "trait_regular",
    "trait_auto", "notes", "stageDuration", "harvestWeightGrams", "thc",
    "cbd", "theoreticalYield", "lineage", "aroma", "reportedEffects",
    "sourceUrl", "stockForStrain", "inheritedDays", "flushDays", "yes",
    "plantEvent_created", "plantEvent_updated", "plantEvent_commented", "plantEvent_imported",
    "plantEvent_maintained", "plantEvent_watered",
    "no", "plantEvent_sow", "plantEvent_plant", "plantEvent_repot_growth", "plantEvent_repot_flowering",
    "plantEvent_harvest", "plantEvent_transfer_to_rack", "plantEvent_transfer_to_containers",
    "plantEvent_start_maturation", "plantEvent_archive", "plantEvent_start_growth",
)

private val safeIdentifier = Regex("[a-zA-Z0-9._:-]{0,165}")
private val serverCaption = Regex("server[A-Z][a-zA-Z0-9]{0,47}")
private fun String.isCaption() = isEmpty() || this in localCaptions || serverCaption.matches(this)

@Serializable
private data class ServerQuery(
    val screen: String, val id: String, val page: Int, val search: String,
    val save: Boolean, val values: Map<String, String>, val operationId: String? = null, val occurredAt: Long? = null,
)

private val cardActions = setOf(
    "serverLocation", "serverStrain", "serverPlantActions", "serverMaintainPlant", "serverEditPlant", "serverPlantChannels",
    "serverDeletePlant", "serverWaterPlant", "serverFertilizePlant", "serverChoosePlace",
    "serverEditStrain", "serverArchiveStrain", "serverRestoreStrain",
)

private fun WorkspaceCard.validate() {
    if (traits.size > 4 || traits.any { !it.startsWith("trait_") || !it.isCaption() } ||
        links.size > 8 || links.distinctBy { it.screen }.size != links.size ||
        links.any { it.screen !in cardActions || !safeIdentifier.matches(it.id) || it.id.isEmpty() ||
            !validWorkspaceTarget(it.screen, it.id) } ||
        listOfNotNull(strain, location, stageName).any { it.length > 1024 } ||
        listOfNotNull(since, due, lastWatering).any { it !in -62135596800000L..253402300799999L } ||
        (day != null && day !in 1..3650000) ||
        listOfNotNull(plantCount, roomCount, zoneCount).any { it < 0 } ||
        listOfNotNull(seedStock, yield, thc, cbd).any { it.length > 128 }
    ) throw SyncFailure(502)
}

@Serializable
private data class ServerRow(
    val label: String = "", val name: String = "", val detail: String = "", val at: Long? = null,
    val badge: String = "", val screen: String = "", val id: String = "", val warning: Boolean = false,
    val thumbnail: String? = null, val readingTrend: List<Double?>? = null,
    val card: WorkspaceCard? = null,
) {
    fun display(report: Boolean): WorkspaceRow {
        if (readingTrend != null && (!report || readingTrend.size !in 1..32 ||
            readingTrend.none { it != null } || readingTrend.any { it != null && it !in 0.0..1.0 })
        ) throw SyncFailure(502)
        if ((screen.isNotEmpty() && screen !in serverScreens) || !safeIdentifier.matches(id) ||
            !label.isCaption() || !badge.isCaption() || name.length > 1024 || detail.length > 24000 ||
            (at != null && at !in -62135596800000L..253402300799999L)
        ) throw SyncFailure(502)
        card?.validate()
        return WorkspaceRow(
            label.ifEmpty { screen }, name, detail, at, badge, screen, id, warning,
            thumbnail = thumbnail?.takeIf { it.isSmallJpeg() }, readingTrend = readingTrend, card = card,
        )
    }
}

@Serializable
private data class ServerPage(
    val subject: String = "", val rows: List<ServerRow> = emptyList(),
    val values: Map<String, String> = emptyMap(), val hasNext: Boolean = false,
    val searchable: Boolean = false, val saved: Boolean = false,
    val subjects: Map<String, String> = emptyMap(), val reportAsOf: String = "",
    val fileRevision: String = "", val potPicker: String = "",
)

// Only app-owned paths may be opened in the browser. The browser authenticates independently.
private fun webDestination(screen: String, id: String): String = when (screen) {
    "serverPlant", "serverPlantPots", "serverChangePot", "serverTemplatePicker", "serverPlantActions", in careScreens -> "/plants"
    "serverFiles", "serverArchivedFiles", "serverFolders", "serverEventFiles" -> "/files"
    "serverFile" -> if (recordId.matches(id)) "/files/document/$id" else ""
    "serverPlanningUpcoming", "serverPlanningDay", "serverPlanningWeek", "serverPlanningMonth" -> "/culture/planning"
    "serverOverviewWeek", "serverOverviewMonth" -> "/culture"
    "serverJournal", "serverJournalEvent", "serverJournalFilters" -> "/journal"
    "serverInventory", "serverItems", "serverLowStock", "serverItem" -> "/inventory"
    "serverInventoryAnalysis" -> "/inventory/analysis"
    "serverStorage" -> "/inventory/storage-locations"
    "serverAbout" -> "/settings/about"
    "serverAccount", "serverEditAccount" -> "/account"
    "serverDisplayPreferences" -> "/account/preferences"
    "serverRights" -> "/account/access"
    "serverDevices", "serverSecurity", "serverPasskeys" -> "/account/security"
    "serverPreferences" -> "/account/notifications"
    "serverNotifications" -> "/settings/notifications"
    "serverDeliveries" -> "/journal/notifications"
    "serverHardware" -> "/hardware"
    "serverDevice" -> "/hardware/device/$id"
    "serverChannels", "serverChannel" -> "/hardware/channels"
    "serverAutomation", "serverSchedule" -> "/hardware/schedules"
    "serverFavorites", "serverCompareChannels" -> "/measurements"
    "serverAlerts", "serverAlert" -> "/alerts"
    "serverRules" -> "/alerts/rules"
    "serverProfiles" -> "/access-profiles"
    "serverProfile", "serverProfileUsers" -> "/access-profiles/edit/$id"
    "serverUsers" -> "/users"
    "serverUser" -> "/users/edit/$id"
    "serverSettings", "serverInstance" -> "/settings"
    "serverThemes", in themeEditors -> "/settings/themes"
    "serverConnections" -> "/settings/connections"
    in deviceScreens -> deviceWebPath(screen, id)
    "serverData", "serverBackups", "serverInstanceStatus", "serverRetention", "serverPreviewRetention" -> "/settings/data"
    "serverMqttSettings" -> "/settings/connections/mqtt"
    "serverLocations", "serverLocation", "serverRooms", "serverZones", "serverDeleteLocation" -> "/sites"
    "serverLifecycle", "serverStage", in cycleScreens -> "/settings/lifecycle"
    "serverDiagnostics" -> "/diagnostics"
    "serverSources", "serverSource" -> when (id.substringBefore(':')) {
        "home_assistant" -> "/integrations/home-assistant"
        "homebridge" -> "/integrations/homebridge"
        "mqtt" -> "/integrations/mqtt"
        "http" -> if (screen == "serverSource" && recordId.matches(id.substringAfter(':'))) {
            "/integrations/http/source/${id.substringAfter(':')}"
        } else "/integrations/http"
        else -> ""
    }
    "serverConnection", "serverCheckConnection", "serverCollectionSettings" -> when (id.substringBefore(':')) {
        "storage" -> "/settings/connections"
        "authentication" -> "/settings/connections/authentication"
        "oidc" -> "/settings/connections/oidc"
        "home_assistant" -> "/settings/connections/home-assistant"
        "homebridge" -> "/settings/connections/homebridge"
        "mqtt" -> "/settings/connections/mqtt"
        "mail" -> "/settings/connections/email"
        "webhook" -> "/settings/connections/webhook"
        "push" -> "/settings/connections/push"
        else -> ""
    }
    else -> ""
}

private const val strainBatch = "serverStrainBatch"
internal const val uuidPattern = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}"
internal const val revision = "[1-9][0-9]{0,9}"
private const val versionedId = "${uuidPattern}_$revision"
private val themeRevision = Regex(revision)
private val recordId = Regex(uuidPattern)

private const val placePattern = "(?:site|room|zone):$uuidPattern"
private val placeId = Regex(placePattern)
private val tileRevision = Regex("$placePattern:[0-9a-f]{16}")
private val tileAssignment = Regex("$placePattern:[0-9a-f]{16}:$uuidPattern")
private val locationChange = Regex("$uuidPattern:(?:site|room|zone):$uuidPattern:[0-9a-f]{64}")
private const val stageKey = "[a-z][a-z0-9_]{0,23}"
private const val actionKey = "[a-z][a-z0-9_]{0,31}"
private val stageActionId = Regex("$uuidPattern:$revision:$revision:$actionKey:$uuidPattern(?::$uuidPattern)?")
private val waterActionId = Regex("$uuidPattern:$revision:$revision:watered:$uuidPattern(?::$uuidPattern)?")
private const val batchScope = "(?:$placePattern:)?"
private val batchActionId = Regex("$batchScope$uuidPattern:$revision:$actionKey")
private val batchWaterId = Regex("$batchScope$uuidPattern:$revision")
private val batchMoveId = Regex("$batchScope$placePattern")
private val batchCareId = Regex("$batchScope$uuidPattern")
private val accountRevision = Regex("[0-9a-f]{16}")
private const val eventRevision = "$uuidPattern:$uuidPattern:$revision"
private val editableEvent = Regex(eventRevision)
private val eventAttachment = Regex("$eventRevision:$uuidPattern:$revision")
private val coverRecord = Regex("(?:plant|site|room|zone):$uuidPattern")
private val coverChoice = Regex("(?:plant:$uuidPattern:$revision|$placePattern:[0-9a-f]{64}):$uuidPattern:$revision")
private val plantHistoryId = Regex("$uuidPattern(?::$uuidPattern)?")
private val amountKey = Regex("qty:$uuidPattern:$uuidPattern:(?:piece|g|kg|ml|l|m)")
private val potKey = Regex("pot:$uuidPattern:$uuidPattern:piece")
private val dashboardPlants = Regex("(?:$placePattern:(?:direct:)?)?(?:active|planned|due)")
private val overviewSite = Regex("site:$uuidPattern")
private val planningDate = Regex("(?:$placePattern:)?[0-9]{4}-[0-9]{2}-[0-9]{2}")
private val journalFilter = Regex(
    "(?:all|$placePattern)[.](?:all|observation|maintenance|incident|note|custom)[.](?:all|info|warning|critical)[.](?:all|7|30)"
)
private val stockPicker = Regex("$uuidPattern:$revision:(?:receipt|issue|transfer(?::$uuidPattern)?|count)")
private val stockMove = Regex("$uuidPattern:$revision:$uuidPattern:$uuidPattern")
private val stockTransfer = Regex("$uuidPattern:$revision:$uuidPattern:$uuidPattern:$uuidPattern")
private const val deviceKey = "$uuidPattern:[0-9a-f]{16}"
private const val controlKey = "$deviceKey:(?:home_assistant|homebridge)"
private val deviceRevision = Regex(deviceKey)
private val controlPicker = Regex(controlKey)
private val controlTarget = Regex("$controlKey:[0-9a-f]{32}")
private val plantRevision = Regex("$uuidPattern:$revision")
private val plantAssignment = Regex("$uuidPattern:$revision:$uuidPattern")

private fun validWorkspaceTarget(screen: String, id: String): Boolean = when (screen) {
    "serverReminders" -> id.isEmpty()
    "serverPlantReminders", "serverAddReminder" -> recordId.matches(id)
    "serverReminder", "serverEditReminder", "serverCompleteReminder", "serverRemoveReminder" -> plantRevision.matches(id)
    "serverStage", "serverStageSummary", "serverStageOptions", "serverRemoveStage" -> Regex("$stageKey:$revision").matches(id)
    "serverStagePlaces", "serverStagePeriods" -> Regex(stageKey).matches(id)
    "serverPeriodProducts" -> Regex("$stageKey:$uuidPattern").matches(id)
    "serverPeriodPicker" -> Regex("$stageKey:(?:-|$uuidPattern)").matches(id)
    "serverNewPeriod" -> Regex("$stageKey:$revision:-:$uuidPattern").matches(id)
    "serverEditPeriod", "serverRemovePeriod" -> Regex("$stageKey:$revision:$uuidPattern").matches(id)
    "serverPeriodDose", "serverRemoveDose" -> Regex("$stageKey:$revision:$uuidPattern:$uuidPattern").matches(id)
    "serverStageDestination" -> Regex("$stageKey:$revision:(?:$placePattern|none)").matches(id)
    "serverTransitionTargets" -> Regex("$stageKey:(?:$actionKey|-)").matches(id)
    "serverEditTransition" -> Regex("$stageKey:$revision:(?:$actionKey|-):$stageKey").matches(id)
    "serverRemoveTransition", "serverInsertStage" -> Regex("$stageKey:$revision:$actionKey").matches(id)
    in deviceScreens -> validDeviceScreen(screen, id)
    "serverBackups", "serverInstanceStatus", "serverRetention", "serverSecurity", "serverPasskeys" -> id.isEmpty()
    "serverCheckConnection" -> Regex("(?:storage|oidc|home_assistant|homebridge|mqtt):$revision").matches(id)
    "serverPreviewRetention" -> Regex("[1-9][0-9]{0,4}:$revision").matches(id) && id.substringBefore(':').toInt() <= 36500
    "serverMqttSettings" -> Regex("mqtt:$revision").matches(id)
    "serverCollectionSettings" -> Regex("(?:home_assistant|homebridge):$revision").matches(id)
    "serverDeleteLocation" -> Regex("$placePattern:[0-9a-f]{64}").matches(id)
    "serverThemes" -> id.isEmpty()
    in themeEditors -> themeRevision.matches(id)
    "serverPlantDevices", "serverChoosePlantDevice", "serverDevicePlants", "serverDeviceLocations",
    "serverChooseDeviceLocation", "serverPlantChannels", "serverChoosePlantChannel" -> recordId.matches(id)
    "serverLocationDevices", "serverLocationChannels", "serverChooseLocationChannel" -> placeId.matches(id)
    "serverEditLocationChannel" -> tileAssignment.matches(id)
    "serverHideLocationChannels", "serverResetLocationChannels" -> tileRevision.matches(id)
    "serverAttachLocation", "serverDetachLocation" -> locationChange.matches(id)
    "serverAttachPlantDevice", "serverDetachPlantDevice", "serverEditPlantChannel" -> plantAssignment.matches(id)
    "serverHidePlantChannels", "serverResetPlantChannels" -> plantRevision.matches(id)
    in readingReports, "serverPinChannel", "serverUnpinChannel" -> recordId.matches(id)
    "serverInventory", "serverItems", "serverLowStock", "serverAddItem", "serverDashboard",
    "serverChooseDevicePlace" -> id.isEmpty()
    "serverInventoryAnalysis" -> id in setOf("7", "30", "90")
    "serverItem", "serverStockBalances", "serverStockMovements", "serverStockMovement",
    "serverJournalEvent" -> recordId.matches(id)
    "serverEditItem", "serverPlantPots" -> plantRevision.matches(id)
    "serverChangePot" -> Regex("$uuidPattern:$revision:(?:return|$uuidPattern:$uuidPattern):$uuidPattern").matches(id)
    "serverChooseStockLocation" -> stockPicker.matches(id)
    "serverReceiveStock", "serverIssueStock", "serverCountStock" -> stockMove.matches(id)
    "serverTransferStock" -> stockTransfer.matches(id)
    "serverAddDevice" -> id.isEmpty() || placeId.matches(id)
    "serverEditDevice", "serverDisconnectControl" -> deviceRevision.matches(id)
    "serverChooseControl" -> controlPicker.matches(id)
    "serverPowerSettings", "serverPumpSettings" -> deviceRevision.matches(id) || controlTarget.matches(id)
    "serverAbout" -> id.isEmpty()
    "serverEditAccount", "serverDisplayPreferences" -> accountRevision.matches(id)
    "serverChooseCover" -> coverRecord.matches(id)
    "serverSetCover" -> coverChoice.matches(id)
    "serverCorrectEvent", "serverEventFiles" -> editableEvent.matches(id)
    "serverAttachEventFile" -> eventAttachment.matches(id)
    "serverPlantHistory" -> plantHistoryId.matches(id)
    "serverChooseBatchAction", "serverPlants", "serverChooseStrain", "serverMovePlace" -> id.isEmpty() || placeId.matches(id)
    "serverMoveBatch" -> batchMoveId.matches(id)
    "serverCareBatch" -> batchCareId.matches(id)
    "serverDashboardPlants" -> dashboardPlants.matches(id)
    "serverFile", "serverDevice", "serverUser", "serverProfile", "serverProfileUsers" -> recordId.matches(id)
    "serverRenameFolder", "serverDeleteFolder" -> Regex("$uuidPattern:$revision").matches(id)
    "serverFolderPicker" -> Regex("$uuidPattern:$revision(?::$uuidPattern)?").matches(id)
    "serverMoveFolder" -> Regex("$uuidPattern:$revision:(?:root|$uuidPattern:$revision)").matches(id)
    "serverDashboardGroup" -> placeId.matches(id)
    "serverOverviewWeek", "serverOverviewMonth" -> id.isEmpty() || overviewSite.matches(id)
    "serverPlanningUpcoming" -> id.isEmpty() || placeId.matches(id)
    "serverPlanningDay", "serverPlanningWeek", "serverPlanningMonth" ->
        id.isEmpty() || placeId.matches(id) || planningDate.matches(id)
    "serverJournal", "serverJournalFilters" -> id.isEmpty() || placeId.matches(id) || journalFilter.matches(id)
    "serverCuttings", "serverTemplatePicker" -> recordId.matches(id)
    "serverPlantActions" -> recordId.matches(id) || Regex("$uuidPattern:$uuidPattern").matches(id)
    "serverMaintainPlant" -> Regex("$uuidPattern:$revision:$uuidPattern(?::$uuidPattern)?").matches(id)
    "serverTakeCuttings" -> plantAssignment.matches(id)
    "serverMarkMother", "serverEndMother", "serverDeletePlant" -> plantRevision.matches(id)
    "serverRecordStage", "serverWeighPlant" -> stageActionId.matches(id) && !waterActionId.matches(id)
    "serverWaterPlant", "serverFertilizePlant" -> waterActionId.matches(id)
    "serverWaterBatch" -> batchWaterId.matches(id)
    "serverActionBatch" -> batchActionId.matches(id)
    "serverFavorites" -> id.isEmpty()
    in previousPeriods -> recordId.matches(id.substringBefore(':')) && isReportTime(id.substringAfter(':'))
    in channelComparisons, "serverCompareChannels" -> {
        val ids = id.split(':')
        val sizes = if (screen == "serverCompareChannels") 1..2 else 2..3
        ids.size in sizes && ids.distinct().size == ids.size && ids.all(recordId::matches)
    }
    else -> true
}

private val uploadTarget = Regex("(?:(?:strain|plant):$uuidPattern:$revision|(?:site|room|zone):$uuidPattern:[0-9a-f]{64})")
private val plantKey = Regex("plant_$versionedId")
private val strainKey = Regex("strain_$versionedId")

private fun selectionKey(screen: String) = when (screen) {
    "serverMoveBatch", "serverCareBatch", "serverActionBatch", "serverWaterBatch" -> plantKey
    strainBatch -> strainKey
    else -> null
}

private val careScreens = setOf("serverMaintainPlant", "serverRecordStage", "serverWeighPlant", "serverWaterPlant", "serverFertilizePlant")
private val careTemplate = Regex("tpl:$uuidPattern:[0-9a-f]{64}")
private val careFile = Regex("file:$uuidPattern:[0-9a-f]{64}")

// The server sends names separately from the form. It rechecks access and the
// revision on submission, even if a document or template has since been removed.
private fun careOptions(values: Map<String, String>, subjects: Map<String, String>?): List<WorkspaceField> = buildList {
    fun picker(key: String, label: String, pattern: Regex) {
        if (key !in values) return
        val entries = if (subjects == null) {
            val value = values.getValue(key)
            if (pattern.matches(value)) mapOf(value to "") else emptyMap()
        } else {
            val available = subjects.filterKeys(pattern::matches)
            if ((values[key] != "" && (key != "template" || values[key] !in available)) || available.size !in 1..50 ||
                available.values.any { it.isBlank() || it.length > 512 }
            ) throw SyncFailure(502)
            available
        }
        add(WorkspaceField(key, label, "choice", options = buildList {
            add(WorkspaceOption("", "serverUnspecified"))
            for ((value, name) in entries) add(WorkspaceOption(value, name = name))
        }))
    }
    picker("template", "serverCareTemplate", careTemplate)
    picker("attachment", "serverCareFile", careFile)
}

private fun editorFor(screen: String, values: Map<String, String>, subjects: Map<String, String>? = null): List<WorkspaceField> {
    fun text(key: String, label: String, kind: String = "text", required: Boolean = true) =
        WorkspaceField(key, label, kind, required = required)
    fun toggle(key: String, label: String) = WorkspaceField(key, label, "toggle")
    fun choice(key: String, label: String, vararg choices: Pair<String, String>) =
        WorkspaceField(key, label, "choice", options = choices.map { WorkspaceOption(it.first, it.second) }, required = true)
    fun severity(key: String, label: String) =
        WorkspaceField(key, label, "choice", options = alertSeverities, required = true)
    fun language() = WorkspaceField("locale", "serverLocale", "choice", options = listOf(
        WorkspaceOption("en", "serverEnglish"), WorkspaceOption("fr", "serverFrench"),
    ), required = true)
    fun name() = text("name", "serverName")
    fun icon() = WorkspaceField("icon", "serverIcon", "choice", required = true,
        options = stageSymbols.map { (key, symbol) -> WorkspaceOption(key, "stageIcon_$key", icon = symbol) },
    )
    fun archive() = toggle("is_archived", "serverArchived")
    fun careFields() = listOf(
        text("careType", "serverCareType"), text("comment", "serverComment", "notes", required = false),
    )
    fun strainTraits(): List<WorkspaceField> {
        val batch = screen == strainBatch
        fun trait(key: String, label: String, vararg traits: String) = WorkspaceField(
            key, label, "choice", required = false,
            options = buildList {
                add(WorkspaceOption("", if (batch) "keepValue" else "serverUnspecified"))
                for (value in traits) add(WorkspaceOption(value, "trait_$value"))
                if (batch) add(WorkspaceOption("clear", "clearValue"))
            },
        )
        fun flag(key: String, label: String) = if (batch) {
            choice(key, label, "" to "keepValue", "true" to "yes", "false" to "no").copy(required = false)
        } else toggle(key, label)
        return listOf(
            trait("classification", "classification", "indica", "sativa", "hybrid"),
            flag("is_triploid", "trait_triploid"), flag("is_f1", "trait_f1"),
            trait("seed_type", "seedType", "feminized", "regular", "auto"),
            text("thc", "thc", required = false), text("cbd", "cbd", required = false),
            text("theoretical_yield", "theoreticalYield", required = false),
            text("lineage", "lineage", "notes", required = false), text("aroma", "aroma", "notes", required = false),
            text("reported_effects", "reportedEffects", "notes", required = false),
            text("source_url", "sourceUrl", required = false),
        )
    }
    fun description() = text("description", "serverDescription", "notes", required = false)
    return when (screen) {
        "serverUploadImage" -> listOf(text("photo", "serverChoosePhoto", "photo"))
        "serverMovePlant", "serverArchiveStrain", "serverRestoreStrain",
        "serverLinkSeedStock", "serverUnlinkSeedStock", "serverLinkStrainImage", "serverLinkRecordImage",
        "serverSetCover", "serverAttachEventFile", "serverMoveFile", "serverArchiveFile", "serverRestoreFile",
        "serverAttachPlantDevice", "serverDetachPlantDevice", "serverAttachLocation", "serverDetachLocation",
        "serverHidePlantChannels", "serverResetPlantChannels", "serverHideLocationChannels", "serverResetLocationChannels",
        "serverPinChannel", "serverUnpinChannel",
        "serverDisconnectControl", "serverMarkMother", "serverEndMother", "serverDeletePlant",
        "serverRemoveCare", "serverRemoveDevice", "serverAcknowledge", "serverMarkRead", "serverSnooze" -> listOf(
            toggle("confirm", if (screen == "serverSnooze") "serverSnoozeHour" else "serverConfirm")
        )
        in deviceScreens -> deviceEditor(screen, values)
        "serverNewPeriod", "serverEditPeriod", "serverPeriodDose" -> buildList {
            if (screen != "serverPeriodDose") {
                add(text("name", "fertilizerPeriodName", required = false))
                add(choice("unit", "fertilizerPeriodUnit", "days" to "fertilizerDays",
                    "weeks" to "fertilizerWeeks", "percent" to "fertilizerPercent"))
                add(text("start", "fertilizerPeriodStart", "number"))
                add(text("end", "fertilizerPeriodEnd", "number", required = false))
            }
            if (screen != "serverEditPeriod") add(text("dose", "careDose"))
            add(toggle("confirm", "serverConfirm"))
        }
        "serverRemovePeriod", "serverRemoveDose" -> listOf(toggle("confirm", "serverConfirm"))
        "serverStageOptions" -> listOf(
            name().copy(required = false), icon(), toggle("watering", "watering"),
            text("water_liters", "serverWaterLiters", required = false),
            toggle("maintenance", "maintenance"), toggle("flush", "serverFlush"),
            toggle("confirm", "serverConfirm"),
        )
        "serverInsertStage" -> listOf(
            name(), icon(), text("days", "stageDuration", "number", required = false),
            text("action", "serverNextStageAction"), toggle("confirm", "serverConfirm"),
        )
        "serverEditTransition" -> listOf(
            name().copy(required = false), icon(), toggle("requires_harvest_weight", "serverRequiresWeight"),
            toggle("confirm", "serverConfirm"),
        )
        "serverStageDestination", "serverRemoveTransition", "serverRemoveStage",
        "serverCheckConnection", "serverDeleteLocation" -> listOf(toggle("confirm", "serverConfirm"))
        "serverMqttSettings" -> listOf(toggle("enabled", "serverEnabled"), toggle("confirm", "serverConfirm"))
        "serverCollectionSettings" -> listOf(
            toggle("syncEnabled", "serverCollectionEnabled"),
            text("intervalSeconds", "serverCollectionInterval", "number"),
            toggle("eventsEnabled", "serverCollectionEvents"),
        ).filter { it.key in values }
        "serverAddReminder", "serverEditReminder" -> listOf(name(), text("date", "serverReminderDate"))
        "serverCompleteReminder", "serverRemoveReminder" -> listOf(toggle("confirm", "serverConfirm"))
        "serverEditAccount" -> listOf(name())
        "serverDisplayPreferences" -> listOf(
            choice("status", "serverDefaultStatus", "active" to "serverDashboardActive",
                "planned" to "serverDashboardPlanned", "due" to "serverDashboardDue"),
            toggle("channels", "serverShowChannels"),
        )
        "serverCorrectEvent" -> buildList {
            if ("type" in values) {
                add(text("type", "serverCareType"))
            } else if ("water_liters" in values) {
                add(text("water_liters", "waterLiters", required = false))
                add(choice("with_products", "serverWatering", "false" to "serverWaterPlain", "true" to "serverWaterFertilized"))
            }
            add(text("comment", "serverComment", "notes", required = false))
            add(text("reason", "serverCorrectionReason"))
            add(toggle("confirm", "serverConfirm"))
        }
        "serverPreferences", "serverNotifications" -> buildList {
            add(toggle("email_enabled", "serverEmail"))
            add(toggle("push_enabled", "serverPush"))
            if (screen == "serverNotifications") {
                add(toggle("webhook_enabled", "serverWebhook"))
                add(toggle("include_recovery", "serverRecovery"))
                add(severity("minimum_severity", "serverMinimum"))
            }
            add(language())
        }
        "serverAddCare", "serverEditCare" -> listOf(name())
        "serverAddTemplate", "serverEditTemplate" -> listOf(name(), text("body", "serverBody", "notes"), archive())
        "serverAddStorage", "serverEditStorage" -> listOf(
            name(), description(), archive(),
        )
        "serverAddSite", "serverEditSite", "serverAddRoom", "serverEditRoom", "serverAddZone", "serverEditZone" -> buildList {
            add(name())
            if (screen != "serverAddSite" && screen != "serverEditSite") {
                add(text("code", "serverCode", required = screen.startsWith("serverEdit")))
            }
            add(text("watering_alert_days", "serverLocationDelay", required = false))
            add(description())
        }
        "serverAddFolder", "serverRenameFolder" -> listOf(name())
        "serverMoveFolder", "serverDeleteFolder" -> listOf(toggle("confirm", "serverConfirm"))
        "serverEditFile" -> listOf(text("title", "serverFileTitle"), description())
        "serverEditPlant" -> listOf(
            name().copy(required = false), text("notes", "notes", "notes", required = false),
        )
        "serverEditPlantChannel" -> listOf(
            toggle("visible", "serverChannelVisible"), text("position", "serverChannelPosition", "number"),
        )
        "serverEditLocationChannel" -> listOf(
            toggle("visible", "serverTileVisible"), text("position", "serverTilePosition", "number"),
        )
        "serverPlantDuration" -> listOf(
            text("days", "stageDuration", "number"), toggle("reset", "serverResetDuration"),
        )
        "serverChangePot" -> buildList {
            if ("previous" in values) add(choice("previous", "serverPreviousPot",
                "" to "serverUnspecified", "recover" to "serverRecoverPot", "discard" to "serverDiscardPot",
            ))
            add(toggle("confirm", "potStockConfirm"))
        }
        "serverChangeStrain" -> listOf(text("reason", "serverStrainReason", "notes"))
        "serverMaintainPlant" -> careFields() + careOptions(values, subjects)
        "serverStrainDuration" -> listOf(text("days", "strainDays", required = false))
        "serverAddStrain", "serverEditStrain" -> buildList {
            add(name())
            addAll(strainTraits())
            add(text("notes", "notes", "notes", required = false))
        }
        "serverPlantBatch", "serverTakeCuttings" -> buildList {
            add(text("amount", "serverAmount", "number"))
            add(text("prefix", "serverPrefix", required = false))
            if (screen == "serverTakeCuttings") add(toggle("confirm", "serverConfirm"))
        }
        "serverRecordStage", "serverWeighPlant", "serverWaterPlant", "serverFertilizePlant" -> buildList {
            val water = screen == "serverWaterPlant" || screen == "serverFertilizePlant"
            if (water) add(text("water_liters", "waterLiters", required = false))
            if (screen == "serverWeighPlant") add(text("harvest_weight_grams", "harvestWeightGrams"))
            if (!water && "previous" in values) {
                add(choice("previous", "serverPreviousPot",
                    "keep" to "serverKeepPot", "recover" to "serverRecoverPot", "discard" to "serverDiscardPot",
                ))
            }
            for (key in values.keys) {
                val field = when {
                    !water && potKey.matches(key) -> toggle(key, "serverTakePot")
                    screen != "serverWaterPlant" && amountKey.matches(key) ->
                        text(key, if (water) "serverApplyDose" else "serverUseQuantity", required = false)
                    else -> continue
                }
                add(field.copy(subject = subjects?.get(key).orEmpty()))
            }
            add(text("comment", "serverComment", "notes", required = false))
            addAll(careOptions(values, subjects))
            add(toggle("confirm", "serverConfirm"))
        }
        strainBatch, "serverMoveBatch", "serverCareBatch", "serverActionBatch", "serverWaterBatch" -> buildList {
            val selection = checkNotNull(selectionKey(screen))
            if (screen == strainBatch) addAll(strainTraits())
            if (screen == "serverCareBatch") addAll(careFields())
            if (screen == "serverWaterBatch") {
                add(text("water_liters", "waterLiters", required = false))
                add(choice("with_products", "serverWatering", "false" to "serverWaterPlain", "true" to "serverWaterFertilized"))
            }
            if (screen == "serverWaterBatch" || screen == "serverActionBatch") {
                add(text("comment", "serverComment", "notes", required = false))
                add(toggle("confirm", "serverConfirm"))
            }
            for (key in values.keys) if (selection.matches(key)) {
                add(toggle(key, "serverSelected").copy(subject = subjects?.get(key).orEmpty()))
            }
        }
        "serverAddMeasurement", "serverEditMeasurement" -> listOf(
            name(), text("code", "serverCode"),
            choice("nature", "measurementKind",
                "other" to "serverOther", "temperature" to "temperature", "air_humidity" to "air_humidity",
                "substrate_moisture" to "serverMoisture", "illuminance" to "illuminance",
                "carbon_dioxide" to "serverCarbon", "ph" to "ph", "conductivity" to "conductivity",
                "pressure" to "serverPressure", "power" to "power", "energy" to "serverEnergy",
                "water_level" to "serverLevel", "battery" to "battery", "binary" to "serverBinary",
            ),
            text("unit", "unit", required = false), text("decimal_places", "decimalPlaces", "number"),
            description(),
        )
        "serverAddEvent", "serverEditEvent" -> listOf(
            name(), choice("icon", "serverIcon",
                "journal" to "journal", "eye" to "serverEye", "scissors" to "serverScissors",
                "water" to "serverDrop", "warning" to "warning", "message" to "serverMessage",
                "pot" to "serverPot", "leaf" to "serverLeaf", "info" to "serverInfo",
            ),
            toggle("context_none", "serverNoContext"), toggle("context_site", "serverSite"),
            toggle("context_room", "room"), toggle("context_zone", "zone"),
            toggle("context_asset", "serverHardware"), toggle("context_sensor", "sensor"), archive(),
        )
        "serverEditThreshold", "serverEditMissing", "serverAddThreshold", "serverAddMissing" -> buildList {
            add(name())
            add(severity("severity", "serverSeverity"))
            add(toggle("is_enabled", "enabled"))
            if (screen == "serverEditThreshold" || screen == "serverAddThreshold") {
                add(text("minimum", "minimum", required = false))
                add(text("maximum", "maximum", required = false))
                add(text("max_age_seconds", "serverMaxAgeSeconds", "number"))
            } else add(text("delay_seconds", "serverDelaySeconds", "number"))
        }
        "serverAddDevice", "serverEditDevice" -> listOf(
            name(),
            choice("category", "serverDeviceCategory",
                "sensor" to "sensor", "socket" to "outlet", "humidifier" to "humidifier",
                "dehumidifier" to "dehumidifier", "light" to "light", "fan" to "fan",
                "pump" to "pump", "other" to "otherDevice",
            ),
            choice("status", "serverDeviceStatus",
                "active" to "serverActive", "maintenance" to "maintenance", "retired" to "serverRetired",
            ),
            text("asset_tag", "serverAssetTag", required = false),
            text("manufacturer", "serverManufacturer", required = false),
            text("model", "serverModel", required = false),
            text("serial_number", "serverSerialNumber", required = false),
            description(), toggle("confirm", "serverConfirm"),
        )
        "serverPowerSettings" -> listOf(
            choice("mode", "serverControlMode", "manual" to "serverManualControl", "auto" to "serverTimedControl"),
            text("on_at", "serverOnAt", required = false), text("off_at", "serverOffAt", required = false),
            text("timezone", "serverTimeZone", required = false), toggle("confirm", "serverConfirm"),
        )
        "serverPumpSettings" -> listOf(
            choice("mode", "serverControlMode",
                "auto" to "serverPumpAuto", "timer" to "serverPumpTimer", "manual" to "serverManualControl",
            ),
            text("seconds", "serverPumpSeconds", "number", required = false), toggle("confirm", "serverConfirm"),
        )
        "serverAddItem", "serverEditItem" -> buildList {
            add(name())
            add(text("sku", "serverSku", required = false))
            add(choice("type", "serverItemType",
                "seeds" to "serverTypeSeeds", "fertilizer" to "serverTypeFertilizer",
                "substrate" to "serverTypeSubstrate", "container" to "serverTypeContainer", "other" to "serverTypeOther",
            ))
            add(choice("unit", "serverStockUnit",
                "piece" to "serverUnitPiece", "g" to "serverUnitG", "kg" to "serverUnitKg",
                "ml" to "serverUnitMl", "l" to "serverUnitL", "m" to "serverUnitM",
            ))
            add(text("decimal_places", "serverStockDecimals", "number"))
            add(text("threshold", "serverStockThreshold", required = false))
            add(text("default_dose_per_liter", "serverStockDose", required = false))
            add(text("capacity_liters", "serverStockCapacity", required = false))
            add(description())
            if (screen == "serverEditItem") add(archive())
        }
        "serverReceiveStock", "serverIssueStock", "serverCountStock", "serverTransferStock" -> listOf(
            text("quantity", "serverStockQuantity"), text("reason", "serverStockReason", "notes", required = false),
        )
        "serverThemePreset" -> listOf(
            choice("preset", "serverThemePreset",
                "botanical" to "paletteBotanical", "ocean" to "paletteOcean", "terracotta" to "paletteTerracotta",
                "slate" to "paletteSlate", "custom" to "paletteCustom",
            ),
        )
        in themeEditors -> {
            val colors = if (screen.endsWith("Actions")) themeActions else themeColors
            colors.map { key -> text(key, "serverColor" + key.replaceFirstChar { it.uppercase() }) }
        }
        "serverInstance" -> listOf(
            text("siteTitle", "serverSiteTitle"), text("siteSubtitle", "serverSiteSubtitle", required = false),
            choice("dateFormat", "serverDateFormat",
                "d/m/Y" to "serverDateSlash", "d.m.Y" to "serverDateDot", "d-m-Y" to "serverDateDash",
                "m/d/Y" to "serverDateUs", "Y-m-d" to "serverDateIso",
                "localized-short" to "serverDateShort", "localized" to "serverDateMedium",
                "localized-long" to "serverDateLong", "localized-full" to "serverDateFull",
            ),
            toggle("time24", "serverTime24"),
        )
        "serverLifecycle" -> listOf(
            toggle("automaticRelocation", "serverAutomaticRelocation"),
            text("alertDays", "serverAlertDays", "number"), text("moistureThreshold", "serverMoistureThreshold", "number"),
            text("flushDays", "flushDays", "number"),
        )
        "serverStage" -> listOf(text("days", "stageDuration", "number"))
        else -> emptyList()
    }
}

private fun List<WorkspaceField>.accepts(screen: String, values: Map<String, String>, saving: Boolean): Boolean =
    size == values.size && all { field ->
        val value = values[field.key] ?: return@all false
        if (screen in themeEditors && screen != "serverThemePreset") return@all hexColor.matches(value)
        if (field.kind == "photo") return@all value.isEmpty() // The bytes travel separately.
        if (saving && field.required && value.isBlank()) return@all false
        when (field.kind) {
            "toggle" -> value.toBooleanStrictOrNull() != null && (!saving || field.key != "confirm" || value == "true")
            "choice" -> field.options.any { it.value == value }
            "number" -> if (!field.required && value.isEmpty()) true
                else if (field.key == "moistureThreshold") value.toDoubleOrNull()?.isFinite() == true
                else value.toIntOrNull() != null
            else -> value.length <= 12000
        }
    }

internal suspend fun ServerSites.workspace(
    request: RecordRequest.Workspace, photo: ByteArray? = null, operationId: String? = null, occurredAt: Long? = null,
): RecordResult {
    if (session == null) throw SyncFailure(403)
    val (screen, id, page, search, save, values) = request
    val report = screen in readingReports
    val comparison = screen in readingComparisons
    val upload = screen == "serverUploadImage"
    val selection = selectionKey(screen)
    val maxFields = when (screen) {
        strainBatch -> 111 // Up to 100 strains and 11 traits.
        in careScreens -> 22 // Preserve all stock fields when both pickers are available.
        else -> 20
    }
    if (screen !in serverScreens || !safeIdentifier.matches(id) || page !in 1..10000 || search.length > 120 ||
        request.plantIds.isNotEmpty() || request.firstDay.isNotEmpty() || request.dayStarts.isNotEmpty() ||
        (!save && values.isNotEmpty()) ||
        ((photo != null) != (upload && save)) ||
        (upload && (!uploadTarget.matches(id) || page != 1 || search.isNotEmpty())) ||
        (screen == strainBatch && id.isNotEmpty()) ||
        ((screen == "serverThemes" || screen in themeEditors) && (page != 1 || search.isNotEmpty())) ||
        (save && selection == null && (page != 1 || search.isNotEmpty()))
    ) return RecordResult(422, error = "invalidWorkspace")
    if (screen == "serverCollectionSettings" && save && "intervalSeconds" in values) {
        val seconds = values.getValue("intervalSeconds").toIntOrNull()
        if (seconds == null || seconds !in 60..86400 || seconds % 60 != 0) {
            return RecordResult(422, error = "serverCollectionHint")
        }
    }
    if (((report || comparison) && (save || page != 1 || search.isNotEmpty())) ||
        !validWorkspaceTarget(screen, id) ||
        (save && (screen == "serverEditPlantChannel" || screen == "serverEditLocationChannel") &&
            values["position"]?.toIntOrNull() !in 1..100)
    ) return RecordResult(422, error = "invalidWorkspace")
    if (request.exportFormat.isNotEmpty() || request.reportAsOf.isNotEmpty() || request.reportLocale.isNotEmpty()) {
        if (screen == "serverFile") return exportWorkspaceFile(request)
        return exportReadings(request)
    }
    if (save && (values.isEmpty() || values.size > maxFields || !editorFor(screen, values).accepts(screen, values, saving = true) ||
            (selection != null && values.none { (key, value) -> selection.matches(key) && value == "true" }) ||
            (screen == strainBatch && values.none { (key, value) -> !strainKey.matches(key) && value.isNotBlank() }))
    ) return RecordResult(422, error = "invalidWorkspace")

    if (photo != null) {
        if (!photo.isTransferableImage()) {
            return RecordResult(422, error = "invalidMedia")
        }
        val receipt = sendFile<ServerPage>("record-photos", photo, "photo-" + Uuid.random()) {
            append("id", id)
        }
        if (!receipt.saved) throw SyncFailure(502)
        return RecordResult(200)
    }
    val call = client.preparePost("$mobileUrl/workspace") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(json.encodeToString(ServerQuery(screen, id, if (save) 1 else page, if (save) "" else search, save, values, operationId, occurredAt)))
    }
    val result = try {
        mobile<ServerPage>(call)
    } catch (failure: SyncFailure) {
        if (save && screen == "serverCheckConnection" && failure.status == 503) {
            return RecordResult(503, error = "serverCheckFailed")
        }
        throw failure
    }
    if (save != result.saved) throw SyncFailure(502)
    if (save) return RecordResult(200)
    if (upload && result.values != mapOf("photo" to "")) throw SyncFailure(502)
    if (screen in themeEditors && result.values.isEmpty()) throw SyncFailure(502)
    val maxSubjects = when (screen) {
        strainBatch -> 100
        in careScreens -> 120 // 50 documents, 50 templates and up to 20 stock entries.
        else -> 20
    }
    if (result.values.size > maxFields || result.subjects.size > maxSubjects) throw SyncFailure(502)
    if (screen == strainBatch && result.values.isNotEmpty()) {
        val selected = result.values.keys.filter(strainKey::matches).toSet()
        if (selected.isEmpty() || selected != result.subjects.keys ||
            result.values.any { (key, value) -> key !in selected && value.isNotEmpty() }
        ) throw SyncFailure(502)
    }
    if (screen in careScreens) {
        // A server must not silently attach a template the user did not choose.
        val expected = if (screen == "serverMaintainPlant") 3 else 5
        val chosen = id.split(':').getOrNull(expected)
        val selected = result.values["template"].orEmpty()
        if (chosen == null && selected.isNotEmpty() || chosen != null && !selected.startsWith("tpl:$chosen:")) {
            throw SyncFailure(502)
        }
    }
    val editor = editorFor(screen, result.values, result.subjects)
    if (editor.any { field ->
            (amountKey.matches(field.key) || potKey.matches(field.key)) &&
                (field.subject.isBlank() || field.subject.length > 512 || (field.kind == "toggle" && result.values[field.key] != "false"))
        } || result.values["confirm"]?.let { it != "false" } == true
    ) throw SyncFailure(502)
    if (result.rows.size > 50 || result.subject.length > 1024 ||
        (selection != null && editor.any { selection.matches(it.key) && (it.subject.isBlank() || it.subject.length > 512 || result.values[it.key] != "false") }) ||
        (result.values.isNotEmpty() && !editor.accepts(screen, result.values, saving = false))
    ) throw SyncFailure(502)
    if (comparison) {
        val series = result.rows.mapNotNull { it.readingTrend }
        if (series.size > (if (screen in previousPeriods) 2 else id.count { it == ':' } + 1) ||
            series.any { it.size != series.first().size } || result.values.isNotEmpty()
        ) throw SyncFailure(502)
    }
    val fields = if (result.values.isEmpty()) emptyList() else editor.map { it.copy(value = result.values.getValue(it.key)) }
    if (result.fileRevision.isNotEmpty() &&
        (screen != "serverFile" || !fileRevision.matches(result.fileRevision) || result.values.isNotEmpty())
    ) throw SyncFailure(502)
    if (result.reportAsOf.isNotEmpty() &&
        (!report || !isReportTime(result.reportAsOf) || result.rows.count { it.readingTrend != null } != 1)
    ) throw SyncFailure(502)
    val action = when {
        fields.isEmpty() -> ""
        upload -> "serverUploadPhoto"
        screen == "serverChangePot" -> "serverSave"
        fields.singleOrNull()?.key == "confirm" || selection != null || screen == "serverPlantBatch" -> screen
        else -> "serverSave"
    }
    val rows = result.rows.mapTo(mutableListOf()) { it.display(report || comparison) }
    if (result.potPicker.isNotEmpty()) {
        if (screen != "serverPlant" || !plantRevision.matches(result.potPicker) ||
            result.potPicker.substringBefore(':') != id || rows.size >= 50
        ) throw SyncFailure(502)
        val current = rows.indexOfFirst { it.label == "serverTypeContainer" && it.screen.isEmpty() }
        if (current < 0) rows += link("serverAssignPot", "serverPlantPots", result.potPicker)
        else rows[current] = rows[current].copy(label = "serverPlantPots", screen = "serverPlantPots", id = result.potPicker)
    }
    return RecordResult(200, hasNext = result.hasNext, panel = WorkspacePanel(
        screen, result.subject, rows, fields, action, result.searchable,
        canExport = result.reportAsOf.isNotEmpty() || result.fileRevision.isNotEmpty(),
        reportAsOf = result.reportAsOf.ifEmpty { result.fileRevision },
        webPath = webDestination(screen, id),
    ))
}
