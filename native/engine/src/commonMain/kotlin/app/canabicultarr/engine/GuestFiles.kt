package app.canabicultarr.engine

import app.canabicultarr.db.ProfileDatabase
import app.canabicultarr.engine.RecordRequest.SaveFolder
import app.canabicultarr.engine.RecordRequest.SetDocumentsArchived
import app.canabicultarr.engine.RecordRequest.UpdateDocumentInfo
import app.canabicultarr.engine.RecordRequest.Workspace
import io.ktor.util.sha256

private val imageTargets = mapOf(
    "guestSitePhoto" to "site", "guestRoomPhoto" to "room", "guestZonePhoto" to "zone", "guestPlantPhoto" to "plant",
)
private val entryForms = setOf("guestWater", "guestFertilize", "guestMaintain", "guestUseTemplate")
private val library = setOf("guestFiles", "guestFileInfo", "guestFileArchive", "guestMoveFile", "guestNewFolder")

private fun ProfileDatabase.checkGuestFileLimit(device: String) {
    if (guestPermissionsQueries.copyCount(device).executeAsOne() >= 100) invalid("guestFileLimit")
}

internal class GuestFileCopy(val source: String, val hash: String, val pending: PendingDocument)

/** Never turn a shared source into a private attachment. Other readers must keep their original grants. */
internal fun ProfileDatabase.prepareGuestCopy(
    site: String, device: String, media: MediaStore, source: String, now: Long,
): GuestFileCopy {
    if (GuestPrivilege.FILES !in guestPrivileges(site, device, now)) missing()
    val file = sharingQueries.grantedFiles(device).executeAsList().singleOrNull { it.id == source } ?: missing()
    if (foldersQueries.isArchived(source).executeAsOne()) missing()
    checkGuestFileLimit(device)
    val original = media.open(source)
    val bytes = media.bytes(original)
    if (sha256(bytes).toHexString() != file.sha256) throw LocalFailure(409, "fileChanged")
    val doc = Document(idForRecord(), file.name, file.mime_type, file.byte_count, now)
    return GuestFileCopy(source, file.sha256, PendingDocument(doc, bytes))
}

internal class GuestFiles(
    private val db: ProfileDatabase, private val site: String, private val device: String,
    private val media: MediaStore?, private val privileges: Set<GuestPrivilege>,
) {
    private val files by lazy {
        if (media == null || GuestPrivilege.FILES !in privileges) emptyList()
        else db.sharingQueries.grantedFiles(device).executeAsList()
    }
    private val metadata by lazy {
        if (files.isEmpty()) emptyList() else db.guestPermissionsQueries.sharedMetadata(device, files.map { it.id }).executeAsList()
    }
    private val active by lazy { metadata.filter { it.archive_id == null } }

    private fun choices(images: Boolean) = active.filter { !images || it.mime_type.startsWith("image/") }
        .map { Option(it.id, name = (it.title ?: it.name) + " · #" + it.id.take(8)) }

    fun validate(request: Workspace, copy: GuestFileCopy?): String? {
        val key = request.values["guestFile"].orEmpty()
        if (key.isEmpty() && copy == null) return null
        if (!request.save || copy == null || key != copy.source) invalid()
        val file = active.singleOrNull { it.id == key } ?: missing()
        if (files.none { it.id == key && it.sha256 == copy.hash }) missing()
        when (request.screen) {
            in entryForms -> {
                if (request.id.isEmpty()) invalid()
                val plant = db.sharingQueries.sharedPlants(device, site, request.id, 1, 1, 0).executeAsOneOrNull()
                if (plant == null || plant.revision <= 0) missing()
            }
            "guestEntryAttach" -> if (GuestPrivilege.CORRECTIONS !in privileges) missing()
            in imageTargets -> if (!file.mime_type.startsWith("image/")) invalid("invalidMedia")
            else -> invalid()
        }
        db.checkGuestFileLimit(device)
        db.guestPermissionsQueries.trackCopy(device, copy.pending.document.id)
        return copy.pending.document.id
    }

    fun decorate(controller: WorkspaceController, panel: Panel): Panel {
        val screen = controller.request.screen
        val id = controller.id
        if (screen in entryForms && id.isNotEmpty() && panel.fields.isNotEmpty() && active.isNotEmpty()
            && controller.canReadHistory(device, id)) {
            return panel.copy(fields = panel.fields + choice("guestFile", "guestAttachCopy", choices(false)))
        }
        val link = when {
            screen in setOf("guestHome", "serverHome") && metadata.isNotEmpty() -> link("sharingFiles", "guestFiles")
            screen == "guestEntryReview" && active.isNotEmpty() -> link("guestAttachCopy", "guestEntryAttach", id)
            screen == "guestPlant" && choices(true).isNotEmpty() && controller.canReadHistory(device, id) ->
                link("choosePhoto", "guestPlantPhoto", id)
            screen in setOf("guestLocations", "guestRoom", "guestZone") &&
                GuestPrivilege.PLACES in privileges && choices(true).isNotEmpty() ->
                link("choosePhoto", if (screen == "guestLocations") "guestSitePhoto" else screen + "Photo", id)
            else -> return panel
        }
        return panel.copy(rows = panel.rows + link)
    }

    fun panel(controller: WorkspaceController, attachment: String?): RecordResult? = with(controller) {
        val screen = request.screen
        if (screen !in library && screen !in imageTargets && screen != "guestEntryAttach") return null
        if (files.isEmpty()) missing()
        if (screen != "guestFiles" && (request.page != 1 || request.search.isNotEmpty())) invalid()
        if (screen == "guestFiles") {
            if (id.isNotEmpty()) invalid()
            val found = metadata.filter { file ->
                term.removePrefix("#") in file.id || listOfNotNull(file.name, file.title, file.description, file.folder)
                    .any { term in it.lowercase() }
            }.drop(offset.coerceAtMost(30).toInt()).take(limit.toInt())
            return result(paged("sharingFiles", siteName(site), found.map {
                Row(name = it.title ?: it.name, detail = listOfNotNull(it.folder, it.mime_type).joinToString(" · "),
                    screen = "guestFileInfo", id = it.id, badge = if (it.archive_id == null) "activeFiles" else "archivedFiles")
            }))
        }
        if (screen in library) return fileEditor(controller)
        val image = imageTargets[screen]
        val entry = if (image == null) {
            if (GuestPrivilege.CORRECTIONS !in privileges) missing()
            db.journalReviewQueries.entry(id).executeAsOneOrNull()?.takeIf {
                it.server_action == null && canReadHistory(device, it.plant_id)
            } ?: missing()
        } else null
        if (image != null && image != "plant" && GuestPrivilege.PLACES !in privileges) missing()
        val subject = when (image) {
            "site" -> siteName(site).also { if (id.isNotEmpty()) invalid() }
            "room" -> q.room(id).executeAsOneOrNull()?.takeIf { it.site_id == site }?.name ?: missing()
            "zone" -> {
                checkGuestTarget(site, "z$id")
                q.zone(id).executeAsOne().name
            }
            "plant" -> if (canReadHistory(device, id)) plants.get(id).title() else missing()
            else -> checkNotNull(entry).subject
        }
        val options = choices(image != null)
        if (options.isEmpty()) missing()
        val location = image?.takeIf { it != "plant" }
        val place = id.ifEmpty { site }
        val covers = db.locationEditQueries
        val cover = location?.let { covers.locationCoverLinks(it, place, null).executeAsList().firstOrNull() }
        val fields = buildList {
            if (cover != null) add(Field("cover", "serverSetCover", "toggle", "false"))
            add(Field("confirm", "guestConfirm", "toggle", "false"))
        }
        return result(form("guestAttachCopy", fields, subject, listOf(Row("entryFileHint")), action = "guestAttachCopy") { values ->
            if (values["confirm"] != "true" || attachment == null) invalid()
            when (image) {
                "plant" -> records.linkPlantFile(id, attachment, null)
                "site" -> records.linkLocationPhoto(site, null, null, attachment)
                "room" -> records.linkLocationPhoto(null, id, null, attachment)
                "zone" -> records.linkLocationPhoto(null, null, id, attachment)
                else -> records.linkPlantFile(checkNotNull(entry).plant_id, attachment, id)
            }
            if (values["cover"] == "true" && cover != null) {
                val selected = covers.locationCoverLinks(checkNotNull(location), place, attachment).executeAsOne()
                covers.movePhotoToEnd(cover.sequence)
                covers.setPhotoPosition(cover.sequence, selected.sequence)
            }
        }.let { it.copy(fields = listOf(choice("guestFile", "guestAttachCopy", options, required = true)) + it.fields) })
    }

    private fun fileEditor(controller: WorkspaceController): RecordResult = with(controller) {
        val key = id.substringBefore(':')
        if (files.none { it.id == key }) missing()
        val current = db.fileVersionsQueries.currentFile(key).executeAsOneOrNull() ?: missing()
        val archived = current.archive_id != null
        val revision = current.metadata_version ?: 0L
        val version = "$key:" + digest("$revision:$archived:${current.folder_id}").take(24)
        val storage = media ?: missing()
        if (request.screen == "guestMoveFile" || request.screen == "guestNewFolder") {
            if (id != version) throw LocalFailure(409, "fileChanged")
            val access = db.guestPermissionsQueries
            val folders = access.folders(device).executeAsList()
            val explorer = FileExplorer(db.foldersQueries, storage)
            val create = request.screen == "guestNewFolder"
            val choices = listOf(Option("root", "serverRootFolder")) + folders.map { Option(it.id, name = it.name) }
            val field = if (create) nameField()
                else choice("destination", "chooseFolder", choices, required = true)
            val links = listOfNotNull(Row("guestFolderHint"),
                if (!create) link("newFolder", "guestNewFolder", version) else null)
            return result(form(if (create) "newFolder" else "moveFile", listOf(field),
                metadata.single { it.id == key }.let { it.title ?: it.name }, links, action = "moveFile") {
                val target = if (create) {
                    if (access.folderCount(device).executeAsOne() >= 30) invalid("guestFolderLimit")
                    val folder = explorer.save(SaveFolder(it.getValue("name")), now).data.single()
                    access.ownFolder(folder.id, device)
                    folder.id
                } else it.getValue("destination").takeUnless { destination -> destination == "root" }
                explorer.move(listOf(key), current.folder_id, target, archived)
            })
        }
        if (request.screen == "guestFileArchive") {
            if (id != version) throw LocalFailure(409, "fileChanged")
            val title = if (archived) "restoreFiles" else "archiveFiles"
            return result(form(title, listOf(Field("confirm", "guestConfirm", "toggle", "false")),
                files.single { it.id == key }.name, action = title) {
                if (it["confirm"] != "true") invalid()
                FileExplorer(db.foldersQueries, storage).setArchived(SetDocumentsArchived(listOf(key), current.folder_id, !archived))
            })
        }
        if (id != key) invalid()
        if (request.save && "title:$revision" !in request.values) throw LocalFailure(409, "fileChanged")
        val doc = records.localDocument(key).executeAsOne()
        result(form("filesTab", listOf(
            Field("title:$revision", "fileTitle", value = doc.title ?: doc.name, required = true),
            Field("description", "fileDescription", "notes", doc.description.orEmpty()),
        ), doc.name, listOf(
            link("moveFile", "guestMoveFile", version),
            link(if (archived) "restoreFiles" else "archiveFiles", "guestFileArchive", version),
        )) {
            FileVersions(db, storage).updateInfo(UpdateDocumentInfo(key, it.getValue("title:$revision"),
                it["description"], revision, current.folder_id, archived))
        })
    }
}
