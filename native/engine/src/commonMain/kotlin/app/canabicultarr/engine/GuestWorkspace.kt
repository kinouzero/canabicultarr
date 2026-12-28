package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.Workspace
import io.ktor.client.request.accept
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement

@Serializable
internal class GuestRequest(
    val version: String, val request: Workspace, val operationId: String? = null, val original: String? = null,
    val occurredAt: Long? = null,
)

// Do not allow a network peer to return local records, file handles or executable links.
@Serializable
private class GuestPage(val panel: Panel? = null, val hasNext: Boolean = false)

private val guestScreen = Regex("guest(?!Offline)[A-Z][A-Za-z0-9]{0,63}")
private val target = Regex("[A-Za-z0-9._:-]{0,120}")
private val fieldKey = Regex("[A-Za-z0-9._:-]{1,120}")
private val kinds = setOf("text", "choice", "toggle", "number", "notes")

private fun Workspace.allowed() =
    (screen == "serverHome" || guestScreen.matches(screen)) && target.matches(id) &&
        page in 1..10000 && search.length <= 120 && '\u0000' !in search &&
        values.size <= 32 && values.all { (key, value) -> fieldKey.matches(key) && value.length <= 8000 && '\u0000' !in value } &&
        (save || values.isEmpty()) && plantIds.isEmpty() && firstDay.isEmpty() && dayStarts.isEmpty() &&
        exportFormat.isEmpty() && reportAsOf.isEmpty() && reportLocale.isEmpty()

private fun GuestPage.validFor(request: Workspace): Boolean {
    val page = panel ?: return request.save && !hasNext
    return !request.save && page.webPath.isEmpty() && !page.canExport && page.reportAsOf.isEmpty() &&
        (request.screen != "serverHome" || page.title == "guestHome") &&
        page.rows.size <= 150 && page.rows.all {
            (it.screen.isEmpty() || guestScreen.matches(it.screen)) && target.matches(it.id) &&
                it.thumbnail == null && (it.readingTrend?.size ?: 0) <= 1000
        } && page.fields.size <= 32 && page.fields.distinctBy { it.key }.size == page.fields.size &&
        page.fields.all { field ->
            fieldKey.matches(field.key) && field.kind in kinds && field.options.size <= 150 &&
                field.options.all { it.value.length <= 256 && it.icon.length <= 100 }
        }
}

internal suspend fun ServerSites.guestWorkspace(
    request: Workspace, version: String, photo: ByteArray?, operationId: String? = null, original: String? = null,
    occurredAt: Long? = null,
): RecordResult {
    if (session == null || photo != null || !request.allowed()) return RecordResult(422, error = "invalidWorkspace")
    val page = mobile<GuestPage>(client.preparePost("$mobileUrl/guest-workspace") {
        accept(ContentType.Application.Json)
        contentType(ContentType.Application.Json)
        setBody(json.encodeToString(GuestRequest(version, request, operationId, original, occurredAt)))
    })
    if (!page.validFor(request)) throw SyncFailure(502)
    return RecordResult(200, hasNext = page.hasNext, panel = page.panel)
}

// Compare the values as shown by the host. A device may have been offline while
// another person edited this record. Never replay a form against a different baseline.
internal fun Panel.guestRevision() = digest(Json.encodeToString(this))

internal fun ProfileDatabase.submitGuestForm(
    site: RemoteSite, device: String, envelope: GuestRequest, now: Long, media: MediaStore?, copy: GuestFileCopy?,
): SharingReply {
    val request = envelope.request
    val operation = envelope.operationId
    if (operation == null && envelope.original == null && envelope.occurredAt == null) {
        return guestWorkspace(site, device, request, now, media, copy)
    }
    val captured = envelope.occurredAt ?: invalid()
    if (!request.save || operation == null || Uuid.parseOrNull(operation)?.toString() != operation ||
        !digestPattern.matches(envelope.original.orEmpty()) || !request.allowed()
    ) invalid()
    val receipts = offlineWorkspaceQueries
    val fingerprint = digest(Json.encodeToString(envelope))
    receipts.receipt(device, operation).executeAsOneOrNull()?.let {
        // A concurrent retry may have reserved a second private copy. Roll it back.
        return if (copy == null && it == fingerprint) reply(GuestPage()) else SharingReply(409)
    }
    if (captured !in 946684800000L..(now + 60_000L)) invalid()
    val read = request.copy(save = false, values = emptyMap())
    val current = guestWorkspace(site, device, read, now, media)
    if (current.status != 200) return current
    val form = Json.decodeFromJsonElement<GuestPage>(checkNotNull(current.data)).panel
    if (form == null || form.fields.isEmpty() || form.guestRevision() != envelope.original) return SharingReply(409)
    // Site and device grants have been checked at the current time. Preserve
    // the time of care, never backdate access checks or administrative changes.
    val occurred = if (request.screen in setOf("guestWater", "guestFertilize", "guestMaintain", "guestUseTemplate",
            "guestApplyPath", "guestTransition", "guestRepot", "guestCutting", "guestNewPlant")) minOf(now, captured) else now
    if (occurred < now && request.screen != "guestNewPlant") {
        // Do not reorder a delayed action across a stage change made by the host.
        val targets = if (request.id.isNotEmpty()) listOf(request.id.substringBefore(':')) else form.fields
            .filter { it.key.startsWith("plant_") && request.values[it.key] == "true" }
            .map { it.key.removePrefix("plant_") }
        if (targets.isNotEmpty() && wateringQueries.timings(targets).executeAsList().any { it.started_at > occurred }) {
            return SharingReply(409)
        }
    }
    val result = guestWorkspace(site, device, request, now, media, copy, occurred = occurred)
    if (result.status == 200) receipts.acknowledge(device, operation, fingerprint)
    return result
}

// Called inside the host transaction, after checking the bearer, grant and directory revision.
internal fun ProfileDatabase.guestWorkspace(
    site: RemoteSite, device: String, request: Workspace, now: Long,
    media: MediaStore? = null, copy: GuestFileCopy? = null, occurred: Long = now,
): SharingReply {
    if (!request.allowed()) invalid()
    val managed = sharingQueries.managedItems(device).executeAsList().toSet()
    val store = RecordStore(this, null, occurred, managed) {}
    val privileges = guestPrivileges(site.id, device, now)
    val context = GuestFiles(this, site.id, device, media, privileges)
    val attachment = context.validate(request, copy)
    val scoped = if ("guestFile" in request.values) request.copy(values = request.values - "guestFile") else request
    val controller = WorkspaceController(this, scoped, occurred, PlantBrowser(this) {}, store, {})
    val result = with(controller) {
        context.panel(this, attachment) ?: guestContributions(site.id, device, privileges) ?: guestEditors(site.id, device, managed, privileges) ?:
            guestMonitoring(site.id, sharePlants = true) ?:
            guestCatalog(site.id, device.takeIf { GuestPrivilege.PRESETS in privileges }) ?:
            guestStock(device, GuestPrivilege.STOCK in privileges) ?:
            guestOverview(site.id, device, privileges) ?: guestStockReport(device) ?:
            guestHistory(site.id, device, privileges, attachment) ?:
            guestPlants(site.id, device, managed, attachment, privileges) ?: guestReminders(site.id, device) ?: when (request.screen) {
                "serverHome", "guestHome" -> {
                    if (id.isNotEmpty() || request.page != 1 || request.search.isNotEmpty() || request.save) invalid()
                    result(Panel("guestHome", site.name, buildList {
                        add(link("dashboard", "guestDashboard"))
                        add(link("siteOverview", "guestOverview"))
                        add(link("plants", "guestPlants"))
                        add(link("guestReminders", "guestReminders"))
                        add(link("serverJournal", "guestJournalPeriods"))
                        add(link("serverMonitoring", "guestMonitoring"))
                        if (managed.isNotEmpty()) {
                            add(link("storagePlaces", "guestStock"))
                            add(link("stockReport", "guestStockPeriods"))
                        }
                        add(link("locations", "guestLocations"))
                        if (GuestPrivilege.PLACES in privileges) add(link("stageMoves", "guestStageMoves"))
                        add(link("strains", "guestStrains"))
                        add(link("guestCatalog", "guestCatalog"))
                        add(link("guestPoints", "guestPoints"))
                    }))
                }
                else -> invalid()
            }
    }
    val page = GuestPage(result.panel?.let { panel ->
        val stages = buildSet {
            for (row in panel.rows) {
                add(row.label)
                add(row.badge)
                row.stageDistribution?.forEach { add(it.stage) }
            }
        }
        context.decorate(controller, panel).copy(canExport = false, stageNames = panel.stageNames.filterKeys { it in stages },
            stageIcons = panel.stageIcons.filterKeys { it in stages })
    }, result.hasNext)
    if (!page.validFor(request)) invalid()
    return reply(page)
}
