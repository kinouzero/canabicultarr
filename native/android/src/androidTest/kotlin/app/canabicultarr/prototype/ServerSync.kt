package app.canabicultarr.prototype

import android.app.Activity
import android.app.Instrumentation
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import app.canabicultarr.engine.AndroidConnection
import app.canabicultarr.engine.AndroidSites
import app.canabicultarr.engine.ConnectedMedia
import app.canabicultarr.engine.DirectoryEntry
import app.canabicultarr.engine.Document
import app.canabicultarr.engine.ExportedDocument
import app.canabicultarr.engine.Folder
import app.canabicultarr.engine.JournalAction
import app.canabicultarr.engine.JournalEntry
import app.canabicultarr.engine.MediaAction
import app.canabicultarr.engine.PhotoTarget
import app.canabicultarr.engine.Plant
import app.canabicultarr.engine.PlantLocation
import app.canabicultarr.engine.ProfileKey
import app.canabicultarr.engine.RecordRequest
import app.canabicultarr.engine.Reminder
import app.canabicultarr.engine.SiteRequest
import app.canabicultarr.engine.StockAction
import app.canabicultarr.engine.StockItem
import app.canabicultarr.engine.WorkspaceField
import app.canabicultarr.engine.WorkspacePanel
import app.canabicultarr.engine.WorkspaceRow
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.UUID
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking

internal fun checkDirectoryLinks() {
    val shelf = DirectoryEntry("east", "Shelf A", emptyList())
    val location = PlantDirectoryLink(shelf, location = true)
    val strain = PlantDirectoryLink(DirectoryEntry("alba", "Alba", emptyList()), location = false)
    val plant = PhotoTarget("plant", 1, "Alba · Shelf A", strainId = "alba", locationId = "east")
    val west = plant.copy(id = "other", locationId = "west")
    check(location.hasPlants(listOf(plant)) && !location.hasPlants(listOf(west)))
    check(strain.hasPlants(listOf(west)) && !strain.hasPlants(listOf(plant.copy(strainId = null))))
    val renamed = DirectoryEntry("east", "Shelf B", emptyList())
    val media = ConnectedMedia(listOf(plant), false, emptyList(), emptyList(), emptyList(), false, null, null,
        locations = listOf(renamed))
    check(location.refreshed(media)?.entry == renamed)
    check(location.refreshed(media.copy(plants = listOf(west))) == null)
    check(location.refreshed(media.copy(locations = emptyList())) == null)
    val directory = media.copy(strains = listOf(strain.entry), locations = listOf(shelf))
    check(!location.hasPlants(listOf(plant, west), excluding = plant.id))
    check(!strain.hasPlants(listOf(plant, plant), excluding = plant.id))
    check(strain.hasPlants(listOf(plant, west), excluding = plant.id))
    check(plant.directoryLinks(directory) == listOf(strain, location))
    check(west.directoryLinks(directory) == listOf(strain))
    check(plant.directoryLinks(media).single().entry == renamed)
    check(plant.copy(strainId = null, locationId = null).directoryLinks(directory).isEmpty())
}

private fun checkConnectedReports() {
    val sensor = UUID.randomUUID().toString()
    val stamp = "2026-03-19T13:42:21.123456Z"
    for (screen in listOf("serverTrendDay", "serverTrendWeek", "serverTrendMonth")) {
        val panel = WorkspacePanel(screen, canExport = true, reportAsOf = stamp)
        val query = RecordRequest.Workspace(screen, sensor, page = 2, search = "test")
        val expected = RecordRequest.Workspace(screen, sensor, exportFormat = "csv", reportAsOf = stamp, reportLocale = "fr")
        check(panel.connectedReport(query, "fr") == expected)
        check(panel.connectedReport(query, "de") == expected.copy(reportLocale = "en"))
        check(panel.copy(reportAsOf = "").connectedReport(query, "fr") == null)
        check(panel.copy(canExport = false).connectedReport(query, "fr") == null)
        check(panel.connectedReport(query.copy(screen = "serverHome"), "fr") == null)
    }
}

private fun WorkspacePanel.link(screen: String) = rows.single { it.screen == screen }

private suspend fun AndroidConnection.open(row: WorkspaceRow) =
    checkNotNull(workspace(RecordRequest.Workspace(row.screen, row.id)).panel)
        .also { check(it.title == row.screen) }

private suspend fun AndroidConnection.checkGuestWorkspace() {
    suspend fun guest(screen: String, id: String = "") =
        checkNotNull(workspace(RecordRequest.Workspace(screen, id)).panel).also { page ->
            check(page.guestPage(screen) && page.webPath.isEmpty() && !page.canExport)
            check(page.rows.all { it.screen.isEmpty() || it.screen.startsWith("guest") })
        }

    val home = guest("serverHome")
    val overview = home.link("guestOverview")
    val query = RecordRequest.Workspace(overview.screen, overview.id)
    val panel = checkNotNull(workspace(query).panel)
    val export = checkNotNull(panel.connectedReport(query, "fr"))
    check(panel.webPath.isEmpty() && export.reportAsOf == "refresh")
    val csv = workspace(export).data.single() as ExportedDocument
    check(java.util.Base64.getDecoder().decode(csv.file.content).decodeToString().contains("locationReport"))
    check(workspace(export.copy(exportFormat = "pdf")).overviewPdf!!.pages.isNotEmpty())
    val reminders = guest(home.link("guestReminders").screen)
    val week = guest(reminders.link("guestPlanningWeek").screen)
    check(week.rows.count { it.screen == "guestPlanningDay" } == 7)
    val plants = home.link("guestPlants")
    val list = guest(plants.screen, plants.id)
    check(list.rows.any { it.screen == "guestNewPlant" })
    val plant = list.link("guestPlant")
    val strain = guest(plant.screen, plant.id).link("guestStrain")
    check(guest(strain.screen, strain.id).subject.isNotBlank())
    val batch = list.link("guestBatch")
    val move = guest(batch.screen, batch.id).link("guestMove")
    val selection = checkNotNull(ServerBatch.forScreen(move.screen, move.id))
    val form = guest(move.screen, move.id)
    check(form.searchable && !selection.ready(form.fields, emptySet(), emptyMap()))
    check(selection.ready(form.fields, setOf("plant_" + plant.id), emptyMap()))
    check(ServerBatch.forScreen("guestTransition", plant.id) == null)
    // Reopen the parent to obtain the current revision, then restore the shared sample.
    for ((before, after) in listOf("Flora" to "Flora 2", "Flora 2" to "Flora")) {
        val edit = guest(plant.screen, plant.id).link("guestEditPlant")
        val fields = guest(edit.screen, edit.id).fields
        check(fields.single { it.key == "name" }.value == before)
        val values = fields.associate { it.key to it.value } + ("name" to after)
        val saved = workspace(RecordRequest.Workspace(edit.screen, edit.id, save = true, values = values))
        check(saved.status == 200 && saved.panel == null)
    }
}

private suspend fun AndroidConnection.checkPairedAssignments(
    home: WorkspacePanel, firstClient: Boolean, defaultOrder: List<String>,
) {
    suspend fun submit(row: WorkspaceRow, change: Pair<String, String>) {
        val fields = open(row).fields
        val values = fields.associate { it.key to it.value }
        check(change.first in values)
        if (change.first == "confirm") check(values == mapOf("confirm" to "false"))
        if (change.first == "position") check(values == mapOf("visible" to "true", "position" to "2"))
        val request = RecordRequest.Workspace(row.screen, row.id, save = true, values = values + change)
        check(workspace(request).status == 200)
    }

    fun WorkspacePanel.channelIds() = rows.filter { it.screen == "serverChannel" }.map { it.id }
    val plants = open(home.link("serverPlants"))
    if (firstClient) {
        // The isolated monitoring fixture has one device and no plants or strains.
        submit(open(home.link("serverStrains")).link("serverAddStrain"), "name" to "Sample")
        val places = open(open(plants.link("serverChooseStrain")).link("serverChoosePlace"))
        submit(places.link("serverPlantBatch"), "prefix" to "Test plant")
    }
    val plant = open(plants.link("serverPlantList")).link("serverPlant")
    val details = open(plant)
    val devices = details.link("serverPlantDevices")
    val confirmed = "confirm" to "true"
    if (firstClient) {
        val choices = open(open(devices).link("serverChoosePlantDevice"))
        submit(choices.link("serverAttachPlantDevice"), confirmed)
        val overview = open(open(devices).link("serverPlantChannels"))
        check(overview.channelIds() == defaultOrder)
        val channels = open(overview.link("serverChoosePlantChannel"))
        val last = channels.rows.single { it.screen == "serverEditPlantChannel" && it.id.endsWith(":" + defaultOrder.last()) }
        submit(last, "position" to "1")
    } else {
        // Read the first client's new order, then restore the default before detaching.
        val summary = details.link("serverPlantChannels")
        val reordered = open(summary)
        check(reordered.channelIds() == defaultOrder.reversed())
        submit(reordered.link("serverHidePlantChannels"), confirmed)
        val hidden = open(summary)
        check(hidden.channelIds().isEmpty())
        submit(hidden.link("serverResetPlantChannels"), confirmed)
        check(open(summary).channelIds() == defaultOrder)
        val linked = open(devices)
        val reverse = open(linked.link("serverDevice")).link("serverDevicePlants")
        check(open(reverse).link("serverPlant").id == plant.id)
        submit(linked.link("serverDetachPlantDevice"), confirmed)
        check(open(reverse).rows.none { it.screen == "serverPlant" })
    }
}

private suspend fun AndroidConnection.checkPairedMonitoring(home: WorkspacePanel) {
    val monitoring = open(home.link("serverMonitoring"))
    val channels = open(monitoring.link("serverChannels")).rows.filter { it.screen == "serverChannel" }
    val example = channels.single { it.name.startsWith("Example channel") }
    val reference = channels.single { it.name.startsWith("Reference channel") }
    val channel = open(example)

    // The second paired device sees the first device's favorite and removes it.
    suspend fun favorites() = open(monitoring.link("serverFavorites")).rows
        .filter { it.screen == "serverChannel" }.map { it.id }
    val pinned = example.id in favorites()
    val action = channel.link(if (pinned) "serverUnpinChannel" else "serverPinChannel")
    check(action.id == example.id)
    val fields = open(action).fields
    val values = mapOf("confirm" to "true")
    check(!fields.confirmationReady(emptyMap()) && fields.confirmationReady(values))
    check(workspace(RecordRequest.Workspace(action.screen, action.id, save = true, values = values)).status == 200)
    check(favorites() == if (pinned) emptyList() else listOf(example.id))
    check(open(example).link(if (pinned) "serverPinChannel" else "serverUnpinChannel").id == example.id)

    fun WorkspacePanel.curves(): List<WorkspaceRow> {
        check(!canExport && reportAsOf.isEmpty())
        val plots = rows.filter { it.readingTrend != null }
        check(plots.map { checkNotNull(it.readingTrend).filterNotNull().single() } == listOf(1.0, 0.0))
        return plots
    }
    val compare = open(channel.link("serverCompareChannels")).link("serverCompareDay")
    check(compare.id == "${example.id}:${reference.id}")
    check(open(compare).curves().map { it.name } == listOf("Example channel", "Reference channel"))

    val trend = open(channel.link("serverTrendDay"))
    val previous = trend.link("serverPreviousDay")
    check(trend.canExport && previous.id == "${example.id}:${trend.reportAsOf}")
    check(open(previous).curves().map { it.label } == listOf("serverCurrentPeriod", "serverPreviousPeriod"))
    checkPairedAssignments(home, firstClient = !pinned, defaultOrder = listOf(example.id, reference.id))
}

/** Each invocation runs inside a fresh app process on a disposable emulator. */
class ServerSync : Instrumentation() {
    private lateinit var step: String

    override fun onCreate(arguments: Bundle?) {
        step = requireNotNull(arguments?.getString("step"))
        start()
    }

    override fun onStart() {
        val original = HttpsURLConnection.getDefaultSSLSocketFactory()
        val result = try {
            runBlocking { exercise() }
            "ok"
        } catch (failure: Exception) {
            val frame = failure.stackTrace.firstOrNull { it.fileName in setOf("ServerSync.kt", "ReminderCheck.kt", "BackupCheck.kt", "ToolImageCheck.kt") }
            "${failure.javaClass.simpleName} at ${frame?.fileName}:${frame?.lineNumber}"
        } finally {
            HttpsURLConnection.setDefaultSSLSocketFactory(original)
        }
        finish(if (result == "ok") Activity.RESULT_OK else Activity.RESULT_CANCELED, Bundle().apply {
            putString("sync", result)
        })
    }

    private fun trustLoopback() {
        // Trust only this run's loopback certificate in the instrumented process.
        val certificate = targetContext.openFileInput("loopback.pem").use {
            CertificateFactory.getInstance("X.509").generateCertificate(it)
        }
        val roots = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("loopback", certificate)
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(roots) }
        val tls = SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }
        HttpsURLConnection.setDefaultSSLSocketFactory(tls.socketFactory)
    }

    private fun checkWorkspaceMenu() {
        val account = WorkspaceRow(screen = "serverAccount")
        val dashboard = WorkspaceRow(screen = "serverDashboard")
        val guest = WorkspaceRow(screen = "guestDashboard")
        val limited = WorkspacePanel("serverHome", rows = listOf(account, guest, WorkspaceRow(label = "offlineWorkspace")))
        check(limited.menuLinks() == listOf(account) && limited.dashboardLink() == null)
        val full = limited.copy(rows = limited.rows + dashboard)
        check(full.dashboardLink() == dashboard)
        val shared = full.copy(title = "guestHome")
        check(shared.dashboardLink() == guest && shared.menuLinks() == listOf(guest))
    }

    private fun checkPlantSelection() {
        val due = java.time.ZonedDateTime.parse("2026-03-28T22:30:00+01:00[Europe/Paris]")
        val timestamp = due.toInstant().toEpochMilli()
        check(!isUrgent(timestamp, due.plusDays(3))) // Spring forward leaves only 71 elapsed hours.
        check(isUrgent(timestamp, due.plusHours(72)))

        val plants = List(51) { Plant(it.toString(), "site", "strain", "Rose", null, 1, "growth") }
        val first = plants.take(20)
        val next = plants.subList(20, 40)
        val chosen = PlantBatchSelection().set(first, true).set(next, true).set(first, true)
        check(chosen.plants.size == 40)
        check(chosen.set(first, false).plants.keys == next.map { it.id }.toSet())
        val excessive = chosen.set(plants.drop(40), true)
        check(excessive.overLimit && excessive.plants == chosen.plants)
        val full = excessive.set(plants.subList(40, 50), true)
        check(!full.overLimit && full.plants.size == 50)
        val updated = full.refresh(listOf(first.first().copy(stage = "archived")))
        check(updated.plants.size == 50 && updated.plants["0"]?.stage == "archived")

        val preview = plants.take(10).map { it.copy(room = "East", zone = "Top", locationTotal = 19L) }
        val visible = preview + plants[10].copy(room = "West", zone = "Top") + plants[11].copy(room = "East") + plants[12]
        val gallery = visible.galleryByPlace()
        check(gallery.keys.map { it.location } == listOf(
            PlantLocation("East", "Top"), PlantLocation("West", "Top"), PlantLocation("East"), PlantLocation(),
        ))
        check(gallery.values.first() == preview)
        val marked = PlantBatchSelection().set(visible, true)
        check(marked.plants.size == 13 && marked.plants["13"] == null)
        check(marked.set(next, true).set(visible, false).plants.keys == next.map { it.id }.toSet())
    }

    private fun checkEquipmentSelection() {
        fun device(key: String) = WorkspaceField(key, "pump", "toggle", "false")
        val confirm = WorkspaceField("confirm", "serverConfirm", "toggle", "false")
        val first = listOf(device("pump:room"), device("fan:site"), confirm)
        val second = listOf(device("light:zone"), confirm)
        val empty = EquipmentSelection()
        check(!empty.change("confirm", true).ready(first))
        val checked = empty.page(first, true)
        check(checked.keys == setOf("pump:room", "fan:site") && !checked.ready(first))
        val confirmed = checked.change("confirm", true)
        check(confirmed.ready(first) && !confirmed.resetConfirmation().ready(second))
        check(!confirmed.ready(emptyList()) && !confirmed.ready(listOf(confirm)))
        check(confirmed.values(second) == mapOf(
            "pump:room" to "true", "fan:site" to "true", "light:zone" to "false", "confirm" to "true",
        ))
        val both = confirmed.page(second, true)
        check(!both.confirmed && both.keys.size == 3)
        check(both.page(first, false).keys == setOf("light:zone"))
        check(!confirmed.change("pump:room", false).confirmed)
        val moved = listOf(device("pump:zone"))
        check(!checked.checked("pump:zone") && checked.ready(moved))
        check(checked.values(moved) == mapOf("pump:room" to "true", "fan:site" to "true", "pump:zone" to "false"))
        check(checked.change("pump:zone", true).keys == setOf("pump:zone", "fan:site"))

        val full = (1..50).map { device("device-$it") }.chunked(20)
            .fold(empty) { selection, page -> selection.page(page, true) }
        check(full.keys.size == 50 && full.ready(moved))
        check(!full.canToggle("pump:zone") && full.canToggle("confirm") && full.canToggle("device-1"))
        check(full.canToggle("device-1:new") && full.change("device-1:new", true).keys.size == 50)
        val overflow = full.page(moved, true)
        check(overflow.overLimit && overflow.keys == full.keys && !overflow.ready(moved))
        check(overflow.change("device-1", false).change("pump:zone", true).ready(moved))
    }

    private fun checkStrainBatch() {
        val batch = checkNotNull(ServerBatch.forScreen("serverStrainBatch"))
        val key = "strain_${UUID.randomUUID()}_1"
        val fields = listOf(
            WorkspaceField(key, "serverSelected", "toggle", "false"),
            WorkspaceField("is_f1", "trait_f1", "choice"),
            WorkspaceField("seed_type", "seedType", "choice"),
            WorkspaceField("aroma", "aroma", "notes"),
        )
        val selected = setOf(key)
        val disable = mapOf("is_f1" to "false")
        check(!batch.ready(fields, emptySet(), disable))
        check(!batch.ready(fields, selected, emptyMap()))
        check(!batch.ready(fields, selected, mapOf("is_f1" to "", "aroma" to "  ")))
        check(batch.ready(fields, selected, disable))
        check(batch.ready(fields, selected, mapOf("seed_type" to "clear")))
        check(batch.ready(fields, selected, mapOf("aroma" to "Citrus")))
        check(!batch.ready(fields.drop(1), selected, disable))
        val many = (1..101).map { fields.first().copy(key = "strain_${UUID.randomUUID()}_1") }
        val keys = many.map { it.key }
        check(batch.ready(many.take(100) + fields.drop(1), keys.take(100).toSet(), disable))
        check(!batch.ready(many + fields.drop(1), keys.toSet(), disable))
        val move = checkNotNull(ServerBatch.forScreen("serverMoveBatch"))
        val plant = fields.first().copy(key = key.replaceFirst("strain_", "plant_"))
        check(move.ready(listOf(plant), setOf(plant.key), emptyMap()))
    }

    private suspend fun exercise() {
        if (step == "plant-selection") {
            checkWorkspaceMenu()
            checkPlantSelection()
            return checkEquipmentSelection()
        }
        if (step == "tools") {
            checkNativePreferences(targetContext)
            return checkToolImage(targetContext.cacheDir)
        }
        val account = AndroidConnection(targetContext)
        val local = AndroidSites(targetContext)
        if (step == "backup" || step == "restore" || step == "restore-ios") {
            check(!local.exists() && !account.saved())
            return checkBackup(local)
        }
        if (step == "upgrade" || step == "restored" || step == "restored-ios") {
            check(local.exists() && !account.saved())
            if (step == "upgrade") verifyMigration()
            return verifyProfile(local)
        }
        if (step in setOf("alerts-denied", "alerts-allowed", "alerts-background")) {
            return checkReminders(targetContext, local, step)
        }
        trustLoopback()
        if (step == "pair" || step == "journal-pair") {
            if (step == "journal-pair") {
                check(!local.exists() && !account.saved())
                local.execute(SiteRequest.Create("Standalone"))
            }
            check(local.execute(SiteRequest.ListPage()).data.single().name == "Standalone")
            val link = consume("pairing")
            val state = account.connect(link, true, "", "", "Android", null)
            check(account.saved() && state.sites == listOf("Remote"))
            val origin = state.origin.trimEnd('/')
            check(serverPageAddress("$origin/", "/settings/connections/home-assistant") ==
                "$origin/settings/connections/home-assistant")
            listOf("", "settings", "//other", "/settings//data", "/../admin", "/%2fother", "/path?x", "/path#x",
                "/settings/", "/data_1", "/Settings").forEach { check(serverPageAddress(origin, it) == null) }
            check(serverPageAddress(link, "/account") == null)
            if (step == "journal-pair") {
                check(state.journal?.targets?.single()?.name == "Remote")
            } else {
                check(account.refresh(stock = StockAction("load")).stock?.balances?.size == 1)
            }
            return
        }

        val state = account.restore(account.unlockCipher())
        check(step == "revoked" || state.error == null)
        when (step) {
            "workspace" -> {
                check(state.workspaceEnabled)
                checkStrainBatch()
                checkConnectedReports()
                val confirm = WorkspaceField("confirm", "serverConfirm", "toggle", "false")
                val optional = WorkspaceField("reset", "serverResetDuration", "toggle", "false")
                val fields = listOf(confirm, optional)
                check(!fields.confirmationReady(emptyMap()))
                check(!fields.confirmationReady(mapOf("reset" to "true")))
                check(fields.confirmationReady(mapOf("confirm" to "true")))
                check(!fields.confirmationReady(mapOf("confirm" to "false")))
                check(listOf(optional).confirmationReady(emptyMap()))
                val review = listOf(WorkspaceField("review_current", "serverConfirm", "toggle", "false"))
                check(!review.confirmationReady(mapOf("review_previous" to "true")))
                check(review.confirmationReady(mapOf("review_current" to "true")))

                fun destination(vararg screens: String, archived: Boolean = false): String {
                    val path = screens.map { WorkspaceRoute(it, "") }
                    return path.dropLast(path.completedSelectionLevels(archived)).last().screen
                }
                check(destination("guestPoints", "guestRestore", "guestRemovePoint") == "guestPoints")
                check(destination("guestPlants", "guestPlant", "guestRemovePlant") == "guestPlants")
                check(destination("guestContributions", "guestEditStrain", "guestArchiveStrain") == "guestContributions")
                check(destination("plant", "plantPots", "changePot") == "plant")
                check(destination("serverPlant", "serverPlantPots", "serverChangePot") == "serverPlant")
                check(destination("serverPlant", "serverTemplatePicker", "serverPlantActions", "serverMaintainPlant") == "serverPlant")
                check(destination("serverFolders", "serverFolders", "serverDeleteFolder") == "serverFolders")
                check(destination("serverFolders", "serverFolderPicker", "serverFolderPicker", "serverMoveFolder") == "serverFolders")
                check(destination("serverPlantReminders", "serverReminder", "serverEditReminder") == "serverPlantReminders")
                for (prefix in listOf("serverOffline", "guestOffline")) {
                    for (action in listOf("Merge", "Retry", "Discard")) {
                        val queue = prefix + "Queue"
                        check(destination(queue, prefix + "Change", prefix + action) == queue)
                    }
                }
                val stage = RecordRequest.Workspace("guestTransition", "plant", save = true, values = mapOf("stage" to "archived"))
                check(stage.archivesGuestPlant(null) && !stage.copy(id = "").archivesGuestPlant(null))
                check(destination("guestPlants", "guestPlant", "guestTransition", archived = true) == "guestPlants")
                val change = stage.copy(screen = "guestApplyPath", values = emptyMap())
                val target = WorkspacePanel("stageActions", rows = listOf(WorkspaceRow("nextStageTarget", badge = "archived")))
                check(change.archivesGuestPlant(target))
                check(destination("guestPlants", "guestPlant", "guestTransition", "guestApplyPath", archived = true) == "guestPlants")
                check(destination("guestPlant", "guestTransition", "guestApplyPath") == "guestPlant")
                check(destination("serverFile", "serverFileDestinations", "serverFileDestinations", "serverMoveFile") == "serverFile")
                check(destination("serverFile", "serverFileDestinations", "serverAddFolder") == "serverFileDestinations")
                check(!WorkspacePanel("serverHome").guestPage("serverHome"))
                check(destination("serverHome", "guestPlants", "guestNewPlant") == "guestPlants")
                check(destination("serverPlant", "serverPlantStrains", "serverChangeStrain") == "serverPlant")
                check(destination("serverPlant", "serverPlantPlaces", "serverMovePlant") == "serverPlant")
                check(destination("serverDeviceLocations", "serverChooseDeviceLocation", "serverAttachLocation") == "serverDeviceLocations")
                check(destination("serverPlantDevices", "serverChoosePlantDevice", "serverAttachPlantDevice") == "serverPlantDevices")
                check(destination("serverPlantChannels", "serverChoosePlantChannel", "serverEditPlantChannel") == "serverPlantChannels")
                check(destination("serverDevice", "serverDeviceLocations", "serverDetachLocation") == "serverDeviceLocations")
                check(destination("serverPlant", "serverPlantDevices", "serverDetachPlantDevice") == "serverPlantDevices")
                check(destination("serverPlant", "serverPlantChannels", "serverResetPlantChannels") == "serverPlantChannels")
                check(destination("serverPlant", "serverPlantChannels", "serverHidePlantChannels") == "serverPlantChannels")
                check(destination("serverStrain", "serverSeedStocks", "serverLinkSeedStock") == "serverStrain")
                check(destination("serverStrains", "serverStrain", "serverUnlinkSeedStock") == "serverStrain")
                check(destination("serverStrain", "serverStrainPhotos", "serverStrainImages",
                    "serverLinkStrainImage") == "serverStrainPhotos")
                check(destination("serverStrainPhotos", "serverStrainImages", "serverUploadImage") == "serverStrainPhotos")
                check(destination("serverStrainPhotos", "serverUploadImage") == "serverStrainPhotos")
                for (gallery in listOf("serverPlantPhotos", "serverLocationPhotos")) {
                    check(destination(gallery, "serverRecordImages", "serverLinkRecordImage") == gallery)
                    check(destination(gallery, "serverRecordImages", "serverUploadImage") == gallery)
                    check(destination(gallery, "serverUploadImage") == gallery)
                }

                for (action in listOf("serverAddThreshold", "serverAddMissing")) {
                    check(destination("serverRules", "serverNewRule", action) == "serverRules")
                    check(destination("serverRules", "serverChooseRuleChannel", "serverNewRule", action) == "serverRules")
                    check(destination("serverChooseRuleChannel", "serverNewRule", action) == "serverNewRule")
                }

                val home = checkNotNull(account.workspace(RecordRequest.Workspace("serverHome")).panel)
                check(home.rows.any { it.screen == "serverAccount" })
                account.checkPairedMonitoring(home)
                val mail = checkNotNull(account.workspace(RecordRequest.Workspace("serverConnection", "mail")).panel)
                check(mail.webPath == "/settings/connections/email")

                suspend fun open(screen: String, id: String = "", search: String = "") =
                    checkNotNull(account.workspace(RecordRequest.Workspace(screen, id, search = search)).panel)

                check(home.rows.any { it.screen == "serverLocations" })
                val site = open("serverLocations").rows.single { it.screen == "serverLocation" }
                val rooms = open(site.screen, site.id).rows.single { it.screen == "serverRooms" }
                val create = open(rooms.screen, rooms.id).rows.single { it.screen == "serverAddRoom" }
                val form = open(create.screen, create.id)
                val name = "Room " + java.util.UUID.randomUUID()
                val values = form.fields.associate { it.key to it.value } + ("name" to name)
                check(account.workspace(RecordRequest.Workspace(create.screen, create.id, save = true, values = values)).status == 200)
                check(open(rooms.screen, rooms.id, search = name).rows.any { it.name == name && it.detail.startsWith("R-") })
            }
            "resources" -> {
                val result = account.refresh(media = MediaAction("findFiles", search = "report"))
                val stock = checkNotNull(result.stock)
                check(!stock.enabled && stock.sharedStock.single().name.contains("3.75 kg"))
                val file = checkNotNull(result.media?.results).single()
                val copy = checkNotNull(account.refresh(media = MediaAction("download", ids = listOf(file.id))).media)
                check(!copy.partial && copy.files.single().id == file.id)
            }
            "resources-offline", "resources-files-only" -> {
                if (step == "resources-files-only") {
                    check(state.stock == null && state.journal?.offline == false)
                } else check(state.stock?.sharedStock?.size == 1)
                val file = checkNotNull(state.media).files.single()
                val copy = account.refresh(media = MediaAction("export", id = file.id))
                check(copy.media?.export?.name?.endsWith(".pdf") == true)
            }
            "resources-private" -> {
                val result = account.refresh(media = MediaAction("findFiles"))
                check(result.stock == null && result.media?.files?.isEmpty() == true && result.media?.results?.isEmpty() == true)
            }
            "guest-workspace" -> {
                check(state.workspaceEnabled)
                account.checkGuestWorkspace()
                check(local.execute(SiteRequest.ListPage()).data.single().name == "Standalone")
            }
            "plants-private", "plants-read" -> {
                check(!state.workspaceEnabled)
                val plants = checkNotNull(account.refresh(media = MediaAction("gallery")).media?.plants)
                if (step == "plants-private") {
                    check(plants.isEmpty())
                } else {
                    checkDirectoryLinks()
                    val plant = plants.single()
                    check(plant.label == "Flora · Remote")
                    check(!plant.canMaintain && !plant.canWater && !plant.canAttach && !plant.canCopy)
                    check(plant.facts.any { it.label == "strain" && it.value == "Rose" })
                }
            }
            "journal-queue" -> {
                val journal = checkNotNull(state.journal)
                check(journal.offline && state.pending == 0)
                val note = account.refresh(JournalAction("add", journal.targets.single().id, "Android", "Offline"))
                check(note.accepted && note.pending == 1)
            }
            "journal-reopen" -> {
                val journal = checkNotNull(state.journal)
                check(journal.offline && state.pending == 1 && journal.drafts.single().title == "Android")
            }
            "journal-resume" -> {
                val journal = checkNotNull(state.journal)
                check(!journal.offline && state.pending == 0)
                check(journal.entries.any { it.title == "Computer" && it.body == "Café" })
            }
            "journal-read", "journal-disconnect" -> {
                check(state.pending == 0)
                check(state.journal?.entries?.map { it.title }?.sorted() == listOf("Android", "Computer", "iPhone"))
            }
            "queue" -> {
                val journal = checkNotNull(state.journal)
                check(journal.offline)
                val balance = checkNotNull(state.stock?.balances).single()
                val issue = account.refresh(stock = StockAction("issue", balance.id, balance.version, "2.5"))
                check(issue.accepted && issue.pending == 1)
                val note = account.refresh(JournalAction("add", journal.targets.single().id, "Offline note", "Observation"))
                check(note.accepted && note.pending == 2)
            }
            "reopen" -> {
                check(state.pending == 2 && state.journal?.offline == true)
                check(state.stock?.drafts?.single()?.quantity == "2.5")
                check(state.journal?.drafts?.single()?.title == "Offline note")
            }
            "receipt" -> {
                val balance = checkNotNull(state.stock?.balances).single()
                val posted = account.refresh(stock = StockAction("receipt", balance.id, balance.version, "7.5"))
                check(posted.accepted)
                check(posted.pending == 0)
            }
            "conflict", "confirm" -> {
                val draft = checkNotNull(state.stock).drafts.single()
                check(state.pending == 1 && draft.paused && draft.error == "stockChanged")
                check(draft.quantity == "2.5" && draft.previous == "100")
                if (step == "confirm") {
                    val retry = StockAction("retry", draft.id, checkNotNull(draft.version), attempts = draft.attempts)
                    check(account.refresh(stock = retry).pending == 1)
                }
            }
            "synced", "disconnect" -> {
                check(state.pending == 0 && state.stock?.balances?.size == 1)
                check(state.journal?.entries?.count { it.title == "Offline note" } == 1)
            }
            "revoked" -> {
                check(state.error == "sessionExpired" && state.sites.isEmpty())
                check(state.pending == 2 && state.stock == null && state.journal == null && state.media == null)
                val failure = runCatching { account.disconnect(localOnly = true, confirmPending = false) }.exceptionOrNull()
                check(failure is Exception && AndroidConnection.error(failure) == "deviceConflict")
                check(account.saved())
            }
            else -> error("Unknown step")
        }
        if (step == "revoked" || step == "disconnect" || step == "journal-disconnect") {
            account.disconnect(localOnly = step == "revoked", confirmPending = state.pending > 0)
            check(!account.saved())
            check(local.execute(SiteRequest.ListPage()).data.single().name == "Standalone")
        }
    }

    private fun consume(name: String): String {
        val file = targetContext.getFileStreamPath(name)
        return file.readText().also { check(file.delete()) }
    }

    private val photo = java.util.Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="
    )

    private fun verifyMigration() {
        val id = Uuid.random()
        val path = targetContext.getDatabasePath("native-local-$id.sqlite")
        check(targetContext.getFileStreamPath("profile-v15.sqlite").renameTo(path))
        val legacy = AndroidSites(targetContext, ProfileKey.local(id))
        check(legacy.execute(SiteRequest.ListPage()).data.single().name == "Legacy")
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            check(db.version >= 16 && db.isDatabaseIntegrityOk)
            db.rawQuery("SELECT document_id, payload FROM care_upload WHERE sent_at IS NULL", null).use { rows ->
                check(rows.count == 1 && rows.moveToFirst())
                check(rows.getString(0) == "receipt" && rows.getBlob(1).contentEquals(byteArrayOf(0x01, 0x23)))
            }
        }
    }

    private fun verifyProfile(local: AndroidSites) {
        val site = local.execute(SiteRequest.ListPage()).data.single()
        check(site.name == "Standalone")
        val plant = local.execute(RecordRequest.Plants(site.id)).data.single() as Plant
        check(plant.name == "Flora" && plant.strain == "Rose")
        val returnedFromIos = step == "restore-ios" || step == "restored-ios"
        if (returnedFromIos) check(plant.stage == "growth")
        val archived = local.execute(RecordRequest.Workspace("archivedStrains")).panel!!
        if (returnedFromIos) {
            check(archived.rows.isEmpty())
            check(local.execute(RecordRequest.Strains()).data.single().id == plant.strainId)
        } else {
            check(archived.rows.single().name == plant.strain)
            check(local.execute(RecordRequest.Strains()).data.isEmpty())
        }
        val entry = local.execute(RecordRequest.Entries(plant.id)).data.single() as JournalEntry
        check(entry.note == "Café")
        val document = local.execute(RecordRequest.OpenDocument(checkNotNull(entry.documentId))).data.single() as Document
        check(File(checkNotNull(document.path)).readBytes().contentEquals(photo))
        check(document.title == "Été 🌿")
        val expectedVersion = if (returnedFromIos) 2L else 1L
        val expectedDescription = if (returnedFromIos) "Juillet\nRevue" else "Juillet"
        check(document.metadataVersion == expectedVersion)
        check(document.description == expectedDescription)
        val gallery = local.execute(RecordRequest.Documents(plantId = plant.id, photosOnly = true))
        check(gallery.data.single() == document)
        if (step != "upgrade") {
            check(local.execute(RecordRequest.BrowseFolder(archived = true)).data.single() == document)
            check(local.execute(RecordRequest.PhotoLibrary()).data.isEmpty())
        }
        val activity = RecordRequest.Workspace("siteActivity", "${site.id}:all")
        check(local.execute(activity).panel?.canExport == true)
        val report = local.execute(RecordRequest.ExportReport(activity.screen, activity.id)).data.single() as ExportedDocument
        check(java.util.Base64.getDecoder().decode(report.file.content).decodeToString().contains(entry.note))
        val reminder = local.execute(RecordRequest.Reminders(plant.id)).data.single() as Reminder
        check(reminder.label == "Review" && reminder.dueAt == 1900000000000L)
        val item = local.execute(RecordRequest.Items()).data.single() as StockItem
        check(item.decimals == 3L && item.balance == 2375L)
        val movement = local.execute(RecordRequest.Movements(item.id)).data.single()
        val ids = listOf(site.id, plant.id, entry.id, document.id, reminder.id, item.id, movement.id)
        check(ids == targetContext.getFileStreamPath("profile-ids").readLines())
        if (step == "upgrade") {
            checkOverviewPdf(targetContext, local, site.id)
            checkMobileEquipment(local, site.id, plant.id)
            checkPhotoLibrary(local, plant, document)
            checkFileExplorer(local, plant, document)
            // Exercise the post-upgrade catalog with more linked plants than fit on one page.
            val batch = RecordRequest.CreatePlant(site.id, "Aster", "Leaf", room = "East", zone = "Top", quantity = 21)
            check(local.execute(batch).data.size == batch.quantity)
        }
    }

    private fun checkPhotoLibrary(local: AndroidSites, plant: Plant, existing: Document) {
        val available = RecordRequest.PhotoLibrary(plantId = plant.id)
        val library = RecordRequest.PhotoLibrary(search = plant.strain)
        check(local.execute(library).data.single() == existing)
        val imported = local.execute(RecordRequest.AddPhoto("Portrait.png"), photo).data.single()
        val found = local.execute(available.copy(search = "portrait")).data.single() as Document
        check(found.id == imported.id)
        val preview = decodeFilePreview(checkNotNull(found.path), 384)
        check(preview.width == 1 && preview.height == 1)
        check(local.execute(RecordRequest.AttachPhoto(plant.id, found.id)).status == 200)
        val direct = local.execute(RecordRequest.AddPhoto("Detail.png", plant.id), photo).data.single()
        check(local.execute(available).let { it.status == 200 && it.data.isEmpty() })
        val ids = listOf(existing.id, found.id, direct.id).sorted()
        check(local.execute(library).data.map { it.id }.sorted() == ids)
        val files = local.execute(RecordRequest.Documents(plantId = plant.id, photosOnly = true))
        check(files.data.map { it.id }.sorted() == ids)

        val strainId = plant.strainId
        val strainPhoto = local.execute(RecordRequest.AddPhoto("Rose.png", strainId = strainId), photo).data.single()
        val spare = local.execute(RecordRequest.AddPhoto("Bloom.png"), photo).data.single()
        val choices = RecordRequest.PhotoLibrary(search = "Bloom", strainId = strainId)
        check(local.execute(choices).data.single().id == spare.id)
        check(local.execute(RecordRequest.AttachPhoto(documentId = spare.id, strainId = strainId)).status == 200)
        check(local.execute(choices).let { it.status == 200 && it.data.isEmpty() })
        val linked = local.execute(RecordRequest.Documents(photosOnly = true, strainId = strainId))
        val sharedIds = listOf(strainPhoto.id, spare.id)
        check(linked.data.map { it.id }.sorted() == sharedIds.sorted())
        val exported = local.execute(RecordRequest.ExportDocument(spare.id)).data.single() as ExportedDocument
        check(java.util.Base64.getDecoder().decode(exported.file.content).contentEquals(photo))
        val inherited = local.execute(RecordRequest.Documents(plantId = plant.id, photosOnly = true))
        check(inherited.data.map { it.id }.sorted() == (ids + sharedIds).sorted())
        check(local.execute(available).let { it.status == 200 && it.data.isEmpty() })
        check(local.execute(RecordRequest.Entries(plant.id)).data.size == 1)
    }

    private fun checkFileExplorer(local: AndroidSites, plant: Plant, existing: Document) {
        fun save(request: RecordRequest.SaveFolder) = local.execute(request).data.single() as Folder
        val parent = save(RecordRequest.SaveFolder("Garden"))
        val child = save(RecordRequest.SaveFolder("Garden", parent.id))
        val root = local.execute(RecordRequest.BrowseFolder(foldersOnly = true))
        check(root.folderPath.isEmpty() && root.data.single() == parent)
        val pdf = "%PDF-1.4\n%%EOF\n".encodeToByteArray()
        val file = local.execute(RecordRequest.AddDocument("Notes.pdf", child.id), pdf).data.single()
        check(local.execute(RecordRequest.MoveDocument(existing.id, child.id)).status == 200)
        val listing = local.execute(RecordRequest.BrowseFolder(child.id))
        check(listing.folderPath == listOf(parent, child))
        check(listing.data.filterIsInstance<Document>().single { it.id == existing.id } == existing)
        check(local.execute(RecordRequest.BrowseFolder(child.id, search = "notes")).data.single().id == file.id)
        check(local.execute(RecordRequest.DeleteFolder(child.id, child.version)).error == "folderNotEmpty")
        val moved = save(RecordRequest.SaveFolder("Archive", id = child.id, version = child.version))
        check(local.execute(RecordRequest.BrowseFolder(moved.id)).folderPath == listOf(moved))
        check(local.execute(RecordRequest.DeleteFolder(parent.id, parent.version)).status == 200)
        check(local.execute(RecordRequest.MoveDocument(existing.id, fromFolderId = moved.id)).status == 200)
        val gallery = local.execute(RecordRequest.Documents(plantId = plant.id, photosOnly = true))
        check(gallery.data.single { it.id == existing.id } == existing)
        val exported = local.execute(RecordRequest.ExportDocument(file.id)).data.single() as ExportedDocument
        check(java.util.Base64.getDecoder().decode(exported.file.content).contentEquals(pdf))
        val second = local.execute(RecordRequest.AddDocument("Records.pdf", moved.id), pdf).data.single()
        val ids = listOf(file.id, second.id)
        val archive = RecordRequest.SetDocumentsArchived(ids, folderId = moved.id, archived = true)
        check(local.execute(archive).status == 200)
        check(local.execute(RecordRequest.BrowseFolder(moved.id)).let { it.status == 200 && it.data.isEmpty() })
        val archived = RecordRequest.BrowseFolder(moved.id, archived = true)
        check(local.execute(archived).data.map { it.id }.sorted() == ids.sorted())
        val destination = save(RecordRequest.SaveFolder("Filed", moved.id))
        val move = RecordRequest.MoveDocuments(ids, fromFolderId = moved.id, folderId = destination.id)
        check(local.execute(move).error == "batchChanged")
        check(local.execute(move.copy(archived = true)).status == 200)
        check(local.execute(archived).data.single() == destination)
        check(local.execute(archive.copy(folderId = destination.id, archived = false)).status == 200)
        check(local.execute(RecordRequest.BrowseFolder(destination.id)).data.map { it.id }.sorted() == ids.sorted())
        checkDocumentVersions(local, destination.id, existing.id, pdf)
    }

    private fun checkDocumentVersions(local: AndroidSites, folder: String, linkedId: String, pdf: ByteArray) {
        val linkedReplacement = RecordRequest.ReplaceDocument(linkedId, "Linked.pdf")
        check(local.execute(linkedReplacement, pdf).error == "fileProtected")
        val first = local.execute(RecordRequest.AddDocument("Draft.png", folder), photo).data.single()
        val replacement = local.execute(RecordRequest.ReplaceDocument(first.id, "Final.pdf", folder), pdf)
        check(replacement.status == 201)
        val current = replacement.data.single()
        check(current.id != first.id)
        val history = local.execute(RecordRequest.DocumentVersions(current.id)).data.map { it as Document }
        check(history.map { it.id } == listOf(current.id, first.id))
        check(history.map { it.version } == listOf(2L, 1L))
        check(File(checkNotNull(history.last().path)).readBytes().contentEquals(photo))
        val original = local.execute(RecordRequest.ExportDocument(first.id)).data.single() as ExportedDocument
        check(java.util.Base64.getDecoder().decode(original.file.content).contentEquals(photo))
        val edit = RecordRequest.UpdateDocumentInfo(
            current.id, "Field report", "Check soil\nConfirm notes", history.first().metadataVersion, folder,
        )
        val updated = local.execute(edit)
        check(updated.status == 200)
        val info = updated.data.single() as Document
        check(info.title == edit.title && info.description == edit.description)
        check(info.name == "Final.pdf" && info.version == 2L)
        check(local.execute(edit.copy(title = "Stale edit")).error == "fileChanged")
        val byNote = RecordRequest.BrowseFolder(folder, search = "check soil")
        check(local.execute(byNote).data.single() == info)
        val copy = local.execute(RecordRequest.ExportDocument(info.id)).data.single() as ExportedDocument
        check(copy.file.name == "Canabicultarr-${info.id}.pdf")
        check(java.util.Base64.getDecoder().decode(copy.file.content).contentEquals(pdf))
        val delete = RecordRequest.DeleteDocument(current.id, folder)
        check(local.execute(delete).status !in 200..299)
        check(local.execute(RecordRequest.SetDocumentsArchived(listOf(current.id), folder, archived = true)).status == 200)
        val clearNote = edit.copy(metadataVersion = info.metadataVersion, description = null, archived = true)
        check(local.execute(clearNote).status == 200)
        check(local.execute(byNote.copy(archived = true)).let { it.status == 200 && it.data.isEmpty() })
        val byTitle = byNote.copy(search = "field report", archived = true)
        check((local.execute(byTitle).data.single() as Document).description == null)
        check(local.execute(delete).status == 200)
        for (version in history) check(local.execute(RecordRequest.ExportDocument(version.id)).status !in 200..299)
    }

    private fun checkMobileEquipment(local: AndroidSites, site: String, plant: String) {
        // Follow the app's public routes after reopening the upgraded profile, without overriding engine capabilities.
        fun panel(request: RecordRequest.Workspace) = checkNotNull(local.execute(request).panel)
        val links = panel(RecordRequest.Workspace("site", site)).rows
        check(links.none { it.screen == "schedules" })
        val equipment = links.single { it.screen == "devices" }
        val list = RecordRequest.Workspace(equipment.screen, equipment.id)
        val add = panel(list).rows.single { it.screen == "newDevice" }
        val create = RecordRequest.Workspace(add.screen, add.id)
        val defaults = panel(create).fields.associate { it.key to it.value }
        val lamp = defaults + mapOf("name" to "Offline lamp", "kind" to "light")
        check(local.execute(create.copy(save = true, values = lamp)).status == 200)
        val asset = panel(list).rows.single { it.screen == "device" && it.name == "Offline lamp" }
        val details = panel(RecordRequest.Workspace(asset.screen, asset.id))
        check(details.rows.any { it.screen == "newChannel" } && details.rows.none { it.screen == "window" })
        val devices = RecordRequest.Workspace("plantDevices", plant)
        val link = panel(devices).rows.single { it.screen == "assignPlant" }
        val assignment = RecordRequest.Workspace(link.screen, link.id, search = "Offline lamp")
        val key = panel(assignment).fields.single().key
        check(local.execute(assignment.copy(save = true, values = mapOf(key to "true"))).status == 200)
        check(panel(devices).rows.any { it.screen == "device" && it.id == asset.id })
        check(local.execute(RecordRequest.Workspace("schedules", site)).status == 404)
        val window = RecordRequest.Workspace("window", asset.id)
        check(local.execute(window).status == 404)
        check(local.execute(window.copy(save = true, values = mapOf("start" to "08:00", "end" to "12:00"))).status == 404)
    }

    private fun checkEmptyRetention(local: AndroidSites, siteId: String) {
        fun open(row: WorkspaceRow): WorkspacePanel {
            val result = local.execute(RecordRequest.Workspace(row.screen, row.id))
            check(result.status == 200 && result.error == null)
            return checkNotNull(result.panel)
        }
        val retention = open(WorkspaceRow(screen = "site", id = siteId)).link("localRetention")
        val previews = open(retention).rows.filter { it.screen == "purgeLocalReadings" }
        check(previews.size == 3 && previews.distinctBy { it.id }.size == 3)
        for (row in previews) {
            val preview = open(row)
            check(preview.action.isEmpty() && preview.fields.none { it.key == "confirm" })
        }
    }

    private suspend fun checkBackup(local: AndroidSites) {
        val archive = targetContext.getFileStreamPath("standalone.cana")
        val password = consume("passphrase")
        fun restore(secret: String) = local.backup(archive, restore = true, password = secret) { false }
        fun sites() = local.execute(SiteRequest.ListPage()).also { check(it.status == 200) }.data

        if (step == "backup") {
            val original = local.execute(SiteRequest.Create("Standalone")).data.single()
            val plant = local.execute(RecordRequest.CreatePlant(original.id, "Rose", "Flora")).data.single()
            val entry = local.execute(RecordRequest.AddEntry(plant.id, "Café"), photo).data.single() as JournalEntry
            val reminder = local.execute(RecordRequest.AddReminder(plant.id, "Review", 1900000000000L)).data.single()
            val item = local.execute(RecordRequest.CreateItem("Wire", "m", 3)).data.single()
            val movement = local.execute(RecordRequest.RecordMovement(item.id, "receipt", "2.375")).data.single()
            checkEmptyRetention(local, original.id)
            checkCopyCancellation()
            checkScheduledBackup(targetContext, local)
            val photoId = checkNotNull(entry.documentId)
            val details = RecordRequest.UpdateDocumentInfo(photoId, "Été 🌿", "Juillet", metadataVersion = 0)
            check(local.execute(details).status == 200)
            val photoArchive = RecordRequest.SetDocumentsArchived(listOf(photoId), archived = true)
            check(local.execute(photoArchive).status == 200)
            val catalog = local.execute(RecordRequest.Workspace("strainArchive")).panel!!
            val selection = catalog.rows.single { it.screen == "archiveStrain" }
            val confirm = RecordRequest.Workspace(selection.screen, selection.id, save = true, values = mapOf("confirm" to "true"))
            check(local.execute(confirm).status == 200)
            transferTestArchive(targetContext, local, archive, password, BackupAction.Export)
            check(local.execute(photoArchive.copy(archived = false)).status == 200)
            transferTestArchive(targetContext, local, archive, password, BackupAction.Verify)
            // The archive contains an archived photo, but the live profile no longer does.
            check(local.execute(RecordRequest.BrowseFolder()).data.single().id == photoId)
            val plain = File(targetContext.cacheDir, "${UUID.randomUUID()}.cana")
            try {
                transferTestArchive(targetContext, local, plain, "", BackupAction.Export)
                transferTestArchive(targetContext, local, plain, "", BackupAction.Verify)
            } finally {
                plain.delete()
            }
            check(restore(password).error == "backupNotEmpty")
            check(sites().single() == original)
            val ids = listOf(original.id, plant.id, entry.id, checkNotNull(entry.documentId), reminder.id, item.id, movement.id)
            targetContext.getFileStreamPath("profile-ids").writeText(ids.joinToString("\n"))
        } else {
            transferTestArchive(targetContext, local, archive, password, BackupAction.Verify)
            check(!local.exists())
            check(restore(UUID.randomUUID().toString()).error == "backupInvalid")
            check(sites().isEmpty())
            transferTestArchive(targetContext, local, archive, password, BackupAction.Restore)
            verifyProfile(local)
            check(archive.delete())
        }
    }
}
